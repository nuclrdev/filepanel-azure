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

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;

/**
 * Builds read-only shared access signatures for one blob: the query string that turns a blob URL
 * into a link anyone can open until it expires.
 *
 * <p>Two kinds, because there are two things to sign with. An account key signs a <b>service SAS</b>.
 * A Microsoft Entra identity has no key, so it first asks the service for a short-lived
 * {@link UserDelegationKey} and signs a <b>user delegation SAS</b> with that; such a link names the
 * identity that issued it and cannot outlive seven days.
 *
 * <p>Both follow the string-to-sign for signed version 2020-12-06 and later. Fields this panel never
 * sets (a stored access policy, an IP range, response header overrides) are still present, empty,
 * because the service signs the same fixed list.
 */
public final class Sas {

	/** The signed version the string-to-sign below belongs to. */
	static final String VERSION = "2021-08-06";

	/** A SAS signed with a user delegation key cannot last longer than this. */
	public static final long MAX_USER_DELEGATION_SECONDS = 7L * 24 * 60 * 60;

	private static final DateTimeFormatter TIMESTAMP =
			DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

	private Sas() {}

	/**
	 * The key Blob Storage hands a Microsoft Entra identity to sign SAS tokens with.
	 *
	 * @param signedOid     the object id of the identity the key was issued to
	 * @param signedTid     that identity's tenant
	 * @param signedStart   when the key becomes valid, as the service reported it
	 * @param signedExpiry  when the key expires, as the service reported it
	 * @param signedService the service the key is for; {@code b} for Blob
	 * @param signedVersion the service version that issued the key
	 * @param value         the base64 key
	 */
	public record UserDelegationKey(String signedOid, String signedTid, String signedStart, String signedExpiry,
			String signedService, String signedVersion, String value) {

		/** Never render the key, whatever logs this. */
		@Override
		public String toString() {
			return "UserDelegationKey[signedOid=" + signedOid + ", signedExpiry=" + signedExpiry + "]";
		}
	}

	/**
	 * A read-only service SAS for one blob, signed with the account key.
	 *
	 * @param account    the storage account name
	 * @param accountKey the base64 account key
	 * @param container  the container
	 * @param blob       the blob name, unencoded
	 * @param start      when the link starts working
	 * @param expiry     when the link stops working
	 * @param httpsOnly  whether to refuse the link over plain HTTP
	 * @return the SAS query string, without a leading {@code ?}
	 */
	public static String forBlob(String account, String accountKey, String container, String blob,
			Instant start, Instant expiry, boolean httpsOnly) {

		String st = format(start);
		String se = format(expiry);
		String protocol = httpsOnly ? "https" : "";

		String toSign = String.join("\n",
				"r",                                   // signedPermissions
				st,                                    // signedStart
				se,                                    // signedExpiry
				canonicalResource(account, container, blob),
				"",                                    // signedIdentifier
				"",                                    // signedIP
				protocol,                              // signedProtocol
				VERSION,                               // signedVersion
				"b",                                   // signedResource
				"",                                    // signedSnapshotTime
				"",                                    // signedEncryptionScope
				"", "", "", "", "");                   // rscc, rscd, rsce, rscl, rsct

		var query = new StringBuilder();
		append(query, "sv", VERSION);
		append(query, "st", st);
		append(query, "se", se);
		append(query, "sr", "b");
		append(query, "sp", "r");
		if (httpsOnly) {
			append(query, "spr", protocol);
		}
		append(query, "sig", SharedKey.hmac(accountKey, toSign));
		return query.toString();
	}

	/**
	 * A read-only user delegation SAS for one blob, signed with a key issued to a Microsoft Entra
	 * identity.
	 *
	 * @param account   the storage account name
	 * @param key       the user delegation key
	 * @param container the container
	 * @param blob      the blob name, unencoded
	 * @param start     when the link starts working
	 * @param expiry    when the link stops working; must fall inside the key's own lifetime
	 * @param httpsOnly whether to refuse the link over plain HTTP
	 * @return the SAS query string, without a leading {@code ?}
	 */
	public static String forBlob(String account, UserDelegationKey key, String container, String blob,
			Instant start, Instant expiry, boolean httpsOnly) {

		String st = format(start);
		String se = format(expiry);
		String protocol = httpsOnly ? "https" : "";

		String toSign = String.join("\n",
				"r",                                   // signedPermissions
				st,                                    // signedStart
				se,                                    // signedExpiry
				canonicalResource(account, container, blob),
				key.signedOid(),                       // signedKeyObjectId
				key.signedTid(),                       // signedKeyTenantId
				key.signedStart(),                     // signedKeyStart
				key.signedExpiry(),                    // signedKeyExpiry
				key.signedService(),                   // signedKeyService
				key.signedVersion(),                   // signedKeyVersion
				"",                                    // signedAuthorizedUserObjectId
				"",                                    // signedUnauthorizedUserObjectId
				"",                                    // signedCorrelationId
				"",                                    // signedIP
				protocol,                              // signedProtocol
				VERSION,                               // signedVersion
				"b",                                   // signedResource
				"",                                    // signedSnapshotTime
				"",                                    // signedEncryptionScope
				"", "", "", "", "");                   // rscc, rscd, rsce, rscl, rsct

		var query = new StringBuilder();
		append(query, "sv", VERSION);
		append(query, "st", st);
		append(query, "se", se);
		append(query, "sr", "b");
		append(query, "sp", "r");
		if (httpsOnly) {
			append(query, "spr", protocol);
		}
		append(query, "skoid", key.signedOid());
		append(query, "sktid", key.signedTid());
		append(query, "skt", key.signedStart());
		append(query, "ske", key.signedExpiry());
		append(query, "sks", key.signedService());
		append(query, "skv", key.signedVersion());
		append(query, "sig", SharedKey.hmac(key.value(), toSign));
		return query.toString();
	}

	/**
	 * A timestamp in the one ISO 8601 form every SAS field takes, to the second.
	 *
	 * @param instant the moment
	 * @return {@code yyyy-MM-ddTHH:mm:ssZ}
	 */
	public static String format(Instant instant) {
		return TIMESTAMP.format(instant.truncatedTo(ChronoUnit.SECONDS));
	}

	/** The signed resource: the service, account, container and blob name, not URL-encoded. */
	private static String canonicalResource(String account, String container, String blob) {
		return "/blob/" + account + '/' + container + '/' + blob;
	}

	private static void append(StringBuilder query, String name, String value) {
		if (query.length() > 0) {
			query.append('&');
		}
		query.append(name).append('=').append(AzureEndpoint.encode(value));
	}
}
