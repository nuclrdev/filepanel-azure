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
package dev.nuclr.plugin.core.panel.azure.auth;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Reads an Azure Storage connection string: the {@code Key=Value;Key=Value} line the portal shows
 * under "Access keys" and "Shared access signature", and that most Azure tools accept in
 * {@code AZURE_STORAGE_CONNECTION_STRING}.
 *
 * <p>People paste these where a bare key or SAS token is asked for, because it is what the portal's
 * copy button gives them. Accepting one costs a few lines and saves a confusing "the credentials
 * were rejected".
 *
 * @param accountName    {@code AccountName}, or {@code null}
 * @param accountKey     {@code AccountKey}, or {@code null}
 * @param sasToken       {@code SharedAccessSignature} without a leading {@code ?}, or {@code null}
 * @param blobEndpoint   {@code BlobEndpoint}, or {@code null}
 * @param endpointSuffix {@code EndpointSuffix}, such as {@code core.windows.net}, or {@code null}
 * @param protocol       {@code DefaultEndpointsProtocol}, or {@code null}
 */
public record ConnectionString(String accountName, String accountKey, String sasToken, String blobEndpoint,
		String endpointSuffix, String protocol) {

	/** The emulator shortcut every Azure tool understands. */
	private static final String DEVELOPMENT = "usedevelopmentstorage=true";

	/** The account the Azurite emulator always has. Its key is public and published by Microsoft. */
	static final String DEVELOPMENT_ACCOUNT = "devstoreaccount1";

	static final String DEVELOPMENT_KEY =
			"Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";

	static final String DEVELOPMENT_ENDPOINT = "http://127.0.0.1:10000/" + DEVELOPMENT_ACCOUNT;

	/**
	 * Whether a value looks like a connection string rather than a bare key or SAS token.
	 *
	 * @param value what was typed or found
	 * @return {@code true} when it carries connection-string settings
	 */
	public static boolean looksLikeOne(String value) {
		if (value == null) {
			return false;
		}
		String lower = value.trim().toLowerCase(Locale.ROOT);
		return lower.startsWith(DEVELOPMENT) || lower.contains("accountkey=")
				|| lower.contains("sharedaccesssignature=") || lower.contains("accountname=")
				|| lower.contains("blobendpoint=");
	}

	/**
	 * Parse a connection string.
	 *
	 * @param value the connection string
	 * @return its settings, or {@code null} when the value is blank
	 */
	public static ConnectionString parse(String value) {

		if (value == null || value.isBlank()) {
			return null;
		}
		String trimmed = value.trim();
		if (trimmed.toLowerCase(Locale.ROOT).startsWith(DEVELOPMENT)) {
			return new ConnectionString(DEVELOPMENT_ACCOUNT, DEVELOPMENT_KEY, null, DEVELOPMENT_ENDPOINT, null, "http");
		}

		Map<String, String> settings = new LinkedHashMap<>();
		for (String part : trimmed.split(";")) {
			// Only the first '=' separates: account keys end in '=' padding and a SAS is full of them.
			int equals = part.indexOf('=');
			if (equals <= 0) {
				continue;
			}
			settings.put(part.substring(0, equals).trim().toLowerCase(Locale.ROOT), part.substring(equals + 1).trim());
		}

		return new ConnectionString(
				blankToNull(settings.get("accountname")),
				blankToNull(settings.get("accountkey")),
				AzureCredentials.stripQuestionMark(blankToNull(settings.get("sharedaccesssignature"))),
				blankToNull(settings.get("blobendpoint")),
				blankToNull(settings.get("endpointsuffix")),
				blankToNull(settings.get("defaultendpointsprotocol")));
	}

	/**
	 * The blob endpoint this connection string names, when it is not the public cloud's default.
	 *
	 * @return the endpoint URL, or {@code null} to use the default for the account
	 */
	public String customBlobEndpoint() {
		if (blobEndpoint != null) {
			return blobEndpoint;
		}
		if (accountName != null && endpointSuffix != null && !"core.windows.net".equalsIgnoreCase(endpointSuffix)) {
			return (protocol == null ? "https" : protocol) + "://" + accountName + ".blob." + endpointSuffix;
		}
		return null;
	}

	private static String blankToNull(String value) {
		return value == null || value.isBlank() ? null : value;
	}

	/** Never render the key or SAS, whatever logs this. */
	@Override
	public String toString() {
		return "ConnectionString[accountName=" + accountName + ", blobEndpoint=" + blobEndpoint + "]";
	}
}
