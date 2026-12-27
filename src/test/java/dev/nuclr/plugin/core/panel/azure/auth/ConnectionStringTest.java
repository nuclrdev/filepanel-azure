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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Covers reading a storage connection string, the form the portal's "Access keys" page hands out. */
class ConnectionStringTest {

	private static final String KEY = ConnectionString.DEVELOPMENT_KEY;

	@Test
	@DisplayName("The portal's connection string is read whole, padding and all")
	void parsesThePortalForm() {

		ConnectionString parsed = ConnectionString.parse(
				"DefaultEndpointsProtocol=https;AccountName=acct;AccountKey=" + KEY + ";EndpointSuffix=core.windows.net");

		assertEquals("acct", parsed.accountName());
		assertEquals(KEY, parsed.accountKey(), "the key's own '=' padding is part of it");
		assertNull(parsed.sasToken());
		assertNull(parsed.customBlobEndpoint());
	}

	@Test
	@DisplayName("Setting names are matched in any case, and stray spaces and semicolons ignored")
	void isLenientAboutForm() {

		ConnectionString parsed = ConnectionString.parse(" accountname = acct ;; ACCOUNTKEY=" + KEY + "; ");

		assertEquals("acct", parsed.accountName());
		assertEquals(KEY, parsed.accountKey());
	}

	@Test
	@DisplayName("A SAS connection string keeps the token and the endpoint")
	void parsesASasForm() {

		ConnectionString parsed = ConnectionString.parse(
				"BlobEndpoint=https://acct.blob.core.windows.net;SharedAccessSignature=?sv=2021-08-06&sig=a%3D");

		assertEquals("sv=2021-08-06&sig=a%3D", parsed.sasToken());
		assertEquals("https://acct.blob.core.windows.net", parsed.customBlobEndpoint());
		assertNull(parsed.accountName());
	}

	@Test
	@DisplayName("Another cloud's suffix becomes an endpoint")
	void buildsAnEndpointFromTheSuffix() {
		ConnectionString parsed = ConnectionString.parse(
				"DefaultEndpointsProtocol=https;AccountName=acct;AccountKey=" + KEY
						+ ";EndpointSuffix=core.usgovcloudapi.net");
		assertEquals("https://acct.blob.core.usgovcloudapi.net", parsed.customBlobEndpoint());
	}

	@Test
	@DisplayName("The emulator shortcut expands to its well-known account")
	void expandsTheDevelopmentShortcut() {

		ConnectionString parsed = ConnectionString.parse("UseDevelopmentStorage=true");

		assertEquals("devstoreaccount1", parsed.accountName());
		assertEquals("http://127.0.0.1:10000/devstoreaccount1", parsed.customBlobEndpoint());
		assertEquals(KEY, parsed.accountKey());
	}

	@Test
	@DisplayName("A connection string is told from a key or a token")
	void recognisesAConnectionString() {
		assertTrue(ConnectionString.looksLikeOne("AccountName=a;AccountKey=b"));
		assertTrue(ConnectionString.looksLikeOne("UseDevelopmentStorage=true"));
		assertTrue(ConnectionString.looksLikeOne("BlobEndpoint=https://x;SharedAccessSignature=sv=1"));
		assertFalse(ConnectionString.looksLikeOne(KEY));
		assertFalse(ConnectionString.looksLikeOne("sv=2021-08-06&sr=c&sig=abc"));
		assertFalse(ConnectionString.looksLikeOne(null));
		assertNull(ConnectionString.parse("  "));
	}

	@Test
	@DisplayName("A connection string never prints its key")
	void doesNotLeakTheKey() {
		assertFalse(ConnectionString.parse("AccountName=acct;AccountKey=" + KEY).toString().contains(KEY));
	}
}
