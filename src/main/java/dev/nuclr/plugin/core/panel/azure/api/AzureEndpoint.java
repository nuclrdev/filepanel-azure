/*

	Copyright 2026 Sergio, Nuclr (https://nuclr.dev)

	Licensed under the Apache License, Version 2.0 (the "License");
	you may not use this file except in compliance with the License.
	You may obtain a copy of the License at

	http://www.apache.org/licenses/LICENSE-2.0

	Unless required by applicable law or agreed to in writing, software
	distributed under the License is distributed on an "AS IS" BASIS,
	WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
	See the License for the specific language governing permissions and
	limitations under the License.

*/
package dev.nuclr.plugin.core.panel.azure.api;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import dev.nuclr.plugin.core.panel.azure.auth.AzureCredentials;
import dev.nuclr.plugin.core.panel.azure.auth.AzureProfile;

/**
 * Works out the URL for a request: which host to talk to and how the container and blob name are
 * encoded into the path.
 *
 * <p>In the public cloud the account is the host name ({@code account.blob.core.windows.net}) and
 * the path is {@code /container/blob}. A profile may name another endpoint instead - a sovereign
 * cloud, a custom domain, or the Azurite emulator, whose endpoint carries the account as its first
 * path segment ({@code http://127.0.0.1:10000/devstoreaccount1}). A credential source that names an
 * endpoint of its own (a connection string's {@code BlobEndpoint}) wins over both.
 */
public final class AzureEndpoint {

	private static final char[] HEX = "0123456789ABCDEF".toCharArray();

	private final AzureProfile profile;

	/**
	 * Create endpoint resolution for one profile.
	 *
	 * @param profile the connection profile, which supplies any custom endpoint
	 */
	public AzureEndpoint(AzureProfile profile) {
		this.profile = profile;
	}

	/**
	 * A fully-addressed request target.
	 *
	 * @param uri     the URL to send the request to, including any SAS
	 * @param rawPath the encoded path exactly as it appears in the URL, which a Shared Key signature covers
	 */
	public record Target(URI uri, String rawPath) {}

	/**
	 * Build the target for a request.
	 *
	 * @param credentials the credentials the request will carry; a SAS is appended to the query
	 * @param container   the container, or {@code null} for an account-level call
	 * @param key         the blob name, or {@code null} when addressing the container itself
	 * @param query       query parameters, unencoded; may be empty
	 * @return where to send the request
	 */
	public Target target(AzureCredentials credentials, String container, String key, Map<String, String> query) {

		String url = resourceUrl(credentials, container, key);

		var queryText = new StringBuilder();
		for (Map.Entry<String, String> parameter : new TreeMap<>(query).entrySet()) {
			if (queryText.length() > 0) {
				queryText.append('&');
			}
			queryText.append(encode(parameter.getKey())).append('=').append(encode(parameter.getValue()));
		}
		if (credentials.kind() == AzureCredentials.Kind.SAS) {
			// Already encoded by whoever issued it; re-encoding would break its signature.
			if (queryText.length() > 0) {
				queryText.append('&');
			}
			queryText.append(credentials.secret());
		}

		URI uri = URI.create(queryText.length() == 0 ? url : url + '?' + queryText);
		return new Target(uri, uri.getRawPath());
	}

	/**
	 * The URL of a container or blob, with no query.
	 *
	 * @param credentials the credentials in use, which name the account and may name an endpoint
	 * @param container   the container, or {@code null} for the account itself
	 * @param key         the blob name, or {@code null} for the container itself
	 * @return the encoded URL
	 */
	public String resourceUrl(AzureCredentials credentials, String container, String key) {
		var url = new StringBuilder(baseUrl(credentials)).append('/');
		if (container != null && !container.isBlank()) {
			url.append(encode(container));
			if (key != null && !key.isEmpty()) {
				url.append('/').append(encodePath(key));
			}
		}
		return url.toString();
	}

	/**
	 * The address of a container or blob as far as the profile alone says, for showing or copying
	 * without first resolving credentials.
	 *
	 * @param container the container
	 * @param key       the blob name or folder prefix, or {@code null} for the container itself
	 * @return the encoded URL, or {@code null} when the profile names neither an account nor an endpoint
	 */
	public String profileUrl(String container, String key) {
		String base;
		if (profile.hasCustomEndpoint()) {
			base = normaliseEndpoint(profile.getEndpoint());
		} else if (profile.getAccountName() != null && !profile.getAccountName().isBlank()) {
			base = "https://" + profile.getAccountName().trim().toLowerCase(Locale.ROOT) + '.'
					+ AzureProfile.DEFAULT_ENDPOINT_SUFFIX;
		} else {
			return null;
		}
		var url = new StringBuilder(base).append('/').append(encode(container));
		if (key != null && !key.isEmpty()) {
			url.append('/').append(encodePath(key));
		}
		return url.toString();
	}

	/**
	 * The scheme, authority and any base path requests go to, without a trailing slash.
	 *
	 * @param credentials the credentials in use
	 * @return the endpoint
	 */
	public String baseUrl(AzureCredentials credentials) {
		if (credentials.endpoint() != null && !credentials.endpoint().isBlank()) {
			return normaliseEndpoint(credentials.endpoint());
		}
		if (profile.hasCustomEndpoint()) {
			return normaliseEndpoint(profile.getEndpoint());
		}
		return "https://" + credentials.accountName().trim().toLowerCase(Locale.ROOT) + '.'
				+ AzureProfile.DEFAULT_ENDPOINT_SUFFIX;
	}

	/**
	 * Whether a token may be sent to this endpoint: over TLS, or to this machine. A bearer token
	 * sent in the clear can be replayed against the real account by anyone on the path.
	 *
	 * @param credentials the credentials in use
	 * @return {@code true} when the endpoint is HTTPS or a loopback address
	 */
	public boolean isSafeForTokens(AzureCredentials credentials) {
		URI base = URI.create(baseUrl(credentials));
		if ("https".equalsIgnoreCase(base.getScheme())) {
			return true;
		}
		String host = base.getHost() == null ? "" : base.getHost().toLowerCase(Locale.ROOT);
		return host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]") || host.equals("::1");
	}

	/** Accept an endpoint with or without a scheme or trailing slash, and normalise it. */
	static String normaliseEndpoint(String endpoint) {
		String trimmed = endpoint.trim();
		if (!trimmed.toLowerCase(Locale.ROOT).startsWith("http://")
				&& !trimmed.toLowerCase(Locale.ROOT).startsWith("https://")) {
			trimmed = "https://" + trimmed;
		}
		int query = trimmed.indexOf('?');
		if (query >= 0) {
			// Someone pasted a SAS URL as the endpoint; the token belongs in the secret prompt.
			trimmed = trimmed.substring(0, query);
		}
		while (trimmed.endsWith("/")) {
			trimmed = trimmed.substring(0, trimmed.length() - 1);
		}
		return trimmed;
	}

	/**
	 * Percent-encode a blob name for a URL path: every segment encoded, the separators kept.
	 *
	 * @param path the blob name
	 * @return the encoded path, without a leading slash
	 */
	public static String encodePath(String path) {
		var encoded = new StringBuilder(path.length() + 16);
		for (byte b : path.getBytes(StandardCharsets.UTF_8)) {
			if (b == '/') {
				encoded.append('/');
			} else {
				append(encoded, b);
			}
		}
		return encoded.toString();
	}

	/**
	 * Percent-encode one path segment or query component (RFC 3986: only unreserved characters stay).
	 *
	 * @param value the text to encode
	 * @return the encoded text
	 */
	public static String encode(String value) {
		var encoded = new StringBuilder(value.length() + 16);
		for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
			append(encoded, b);
		}
		return encoded.toString();
	}

	private static void append(StringBuilder encoded, byte b) {
		boolean unreserved = (b >= 'A' && b <= 'Z') || (b >= 'a' && b <= 'z') || (b >= '0' && b <= '9')
				|| b == '-' || b == '.' || b == '_' || b == '~';
		if (unreserved) {
			encoded.append((char) b);
		} else {
			encoded.append('%').append(HEX[(b >> 4) & 0xF]).append(HEX[b & 0xF]);
		}
	}
}
