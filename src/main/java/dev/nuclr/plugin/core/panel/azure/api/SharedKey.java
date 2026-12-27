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

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Azure Storage Shared Key authorisation: the signature that proves a request was made by someone
 * holding the account key.
 *
 * <p>The service rebuilds a "string to sign" from the request it received and compares signatures,
 * so every field here has to be exactly what goes on the wire: the verb, eleven standard headers in
 * a fixed order, every {@code x-ms-} header sorted, and the resource - the account, the encoded
 * path, and the query parameters sorted with their values decoded. This is the Blob service format
 * for version 2015-02-21 and later, where a zero content length is signed as an empty string.
 */
public final class SharedKey {

	private static final String HMAC_SHA256 = "HmacSHA256";

	private SharedKey() {}

	/**
	 * The {@code Authorization} header value for a request.
	 *
	 * @param account       the storage account name
	 * @param accountKey    the base64 account key
	 * @param method        the HTTP method
	 * @param rawPath       the encoded path exactly as it appears in the request URL
	 * @param query         the request's own query parameters, unencoded
	 * @param headers       the headers the request carries, apart from {@code Content-Length}
	 * @param contentLength the body length in bytes; zero or less when there is no body
	 * @return {@code SharedKey account:signature}
	 */
	public static String authorization(String account, String accountKey, String method, String rawPath,
			Map<String, String> query, Map<String, String> headers, long contentLength) {
		String toSign = stringToSign(account, method, rawPath, query, headers, contentLength);
		return "SharedKey " + account + ':' + hmac(accountKey, toSign);
	}

	/** The canonical text the signature is computed over. */
	static String stringToSign(String account, String method, String rawPath,
			Map<String, String> query, Map<String, String> headers, long contentLength) {

		var byName = new TreeMap<String, String>();
		for (Map.Entry<String, String> header : headers.entrySet()) {
			byName.put(header.getKey().toLowerCase(Locale.ROOT), header.getValue() == null ? "" : header.getValue().trim());
		}

		var text = new StringBuilder(256);
		text.append(method.toUpperCase(Locale.ROOT)).append('\n');
		text.append(byName.getOrDefault("content-encoding", "")).append('\n');
		text.append(byName.getOrDefault("content-language", "")).append('\n');
		text.append(contentLength > 0 ? String.valueOf(contentLength) : "").append('\n');
		text.append(byName.getOrDefault("content-md5", "")).append('\n');
		text.append(byName.getOrDefault("content-type", "")).append('\n');
		// Date stays empty: the request is dated by x-ms-date, which is signed with the x-ms- headers.
		text.append('\n');
		text.append(byName.getOrDefault("if-modified-since", "")).append('\n');
		text.append(byName.getOrDefault("if-match", "")).append('\n');
		text.append(byName.getOrDefault("if-none-match", "")).append('\n');
		text.append(byName.getOrDefault("if-unmodified-since", "")).append('\n');
		text.append(byName.getOrDefault("range", "")).append('\n');

		for (Map.Entry<String, String> header : byName.entrySet()) {
			if (header.getKey().startsWith("x-ms-")) {
				text.append(header.getKey()).append(':').append(header.getValue()).append('\n');
			}
		}

		text.append('/').append(account).append(rawPath == null || rawPath.isEmpty() ? "/" : rawPath);
		var parameters = new TreeMap<String, String>();
		for (Map.Entry<String, String> parameter : query.entrySet()) {
			parameters.put(parameter.getKey().toLowerCase(Locale.ROOT), parameter.getValue() == null ? "" : parameter.getValue());
		}
		for (Map.Entry<String, String> parameter : parameters.entrySet()) {
			text.append('\n').append(parameter.getKey()).append(':').append(parameter.getValue());
		}

		return text.toString();
	}

	/**
	 * Base64 of the HMAC-SHA256 of {@code text}, keyed with a base64 key: the signature form shared
	 * by request signing and by SAS tokens.
	 *
	 * @param base64Key the account key, or a user delegation key's value
	 * @param text      the string to sign
	 * @return the base64 signature
	 * @throws IllegalArgumentException if the key is not base64
	 */
	public static String hmac(String base64Key, String text) {
		try {
			Mac mac = Mac.getInstance(HMAC_SHA256);
			mac.init(new SecretKeySpec(Base64.getDecoder().decode(base64Key.trim()), HMAC_SHA256));
			return Base64.getEncoder().encodeToString(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException | InvalidKeyException e) {
			throw new IllegalStateException("HMAC-SHA256 is required by the Java platform", e);
		}
	}
}
