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

import java.time.Instant;

/**
 * One set of Azure Storage credentials ready to authorise a request with.
 *
 * <p>Covers the three shapes Blob Storage accepts: the account key, which signs each request; a
 * shared access signature, which is appended to each request's query; and a Microsoft Entra access
 * token, sent as a bearer token and good until {@link #expiresAt}. The resolver treats an expiring
 * set as stale a little before that instant so a request never goes out with a token that dies
 * mid-flight.
 *
 * <p>This record is deliberately never persisted: it exists in memory for the life of the session
 * and nothing writes it to disk.
 *
 * @param kind        which of the three shapes this is
 * @param accountName the storage account the credentials belong to
 * @param secret      the base64 account key, the SAS query string without its leading {@code ?}, or
 *                    the bearer token
 * @param endpoint    a blob endpoint the credential source named (a connection string's
 *                    {@code BlobEndpoint}), or {@code null} to use the profile's
 * @param expiresAt   when a bearer token stops working, or {@code null} if the secret does not expire
 */
public record AzureCredentials(Kind kind, String accountName, String secret, String endpoint, Instant expiresAt) {

	/** How a request is authorised. */
	public enum Kind {

		/** Sign each request with the account key. */
		SHARED_KEY,

		/** Append a shared access signature to each request. */
		SAS,

		/** Send a Microsoft Entra access token. */
		BEARER
	}

	/** Refresh this far ahead of the stated expiry, so an in-flight request cannot outlive its token. */
	private static final long EXPIRY_MARGIN_SECONDS = 120;

	/**
	 * Account key credentials.
	 *
	 * @param accountName the storage account
	 * @param accountKey  the base64 account key
	 * @return the credentials
	 */
	public static AzureCredentials sharedKey(String accountName, String accountKey) {
		return new AzureCredentials(Kind.SHARED_KEY, accountName, accountKey, null, null);
	}

	/**
	 * Shared access signature credentials.
	 *
	 * @param accountName the storage account
	 * @param sasToken    the SAS query string, with or without a leading {@code ?}
	 * @return the credentials
	 */
	public static AzureCredentials sas(String accountName, String sasToken) {
		return new AzureCredentials(Kind.SAS, accountName, stripQuestionMark(sasToken), null, null);
	}

	/**
	 * Microsoft Entra bearer-token credentials.
	 *
	 * @param accountName the storage account
	 * @param token       the access token
	 * @param expiresAt   when the token expires, or {@code null} when unknown
	 * @return the credentials
	 */
	public static AzureCredentials bearer(String accountName, String token, Instant expiresAt) {
		return new AzureCredentials(Kind.BEARER, accountName, token, null, expiresAt);
	}

	/**
	 * The same credentials for another account name or endpoint.
	 *
	 * @param account      the storage account
	 * @param blobEndpoint the blob endpoint the source named, or {@code null}
	 * @return the adjusted credentials
	 */
	public AzureCredentials at(String account, String blobEndpoint) {
		return new AzureCredentials(kind, account, secret, blobEndpoint, expiresAt);
	}

	/**
	 * Whether these credentials are usable: a secret present and, if it expires, not yet inside the
	 * refresh margin ahead of that.
	 *
	 * @return {@code true} when the credentials can still authorise a request
	 */
	public boolean isUsable() {
		if (secret == null || secret.isBlank()) {
			return false;
		}
		return expiresAt == null || Instant.now().plusSeconds(EXPIRY_MARGIN_SECONDS).isBefore(expiresAt);
	}

	static String stripQuestionMark(String sasToken) {
		if (sasToken == null) {
			return null;
		}
		String trimmed = sasToken.trim();
		return trimmed.startsWith("?") ? trimmed.substring(1) : trimmed;
	}

	/** Never render the secret, whatever logs this. */
	@Override
	public String toString() {
		return "AzureCredentials[kind=" + kind + ", accountName=" + accountName + ", expiresAt=" + expiresAt + "]";
	}
}
