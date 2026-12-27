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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Covers what the secret store promises: secrets go to the OS credential store and nowhere else,
 * they round-trip and are forgotten, and a store that cannot hold one says so.
 */
class SecretStoreTest {

	private static final String SECRET =
			"Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";

	private final InMemoryCredentialStore keychain = new InMemoryCredentialStore();

	@AfterEach
	void uninstall() {
		SecretStore.useCredentialStore(null);
	}

	@Test
	@DisplayName("A saved secret comes back on the next run, from the credential store")
	void roundTripsASecret() throws Exception {

		new SecretStore(keychain).put("profile-1", SECRET);

		// A second instance over the same credential store stands in for the next launch.
		assertEquals(SECRET, new SecretStore(keychain).get("profile-1"));
		assertEquals(SECRET, keychain.entries.get("profile-1"));
		assertEquals(1, keychain.entries.size(), "one entry per profile");
	}

	@Test
	@DisplayName("A SAS token fits in one entry")
	void storesASasToken() throws Exception {

		String sas = "sv=2021-08-06&ss=b&srt=sco&sp=rwdlac&se=2027-01-01T00:00:00Z&st=2026-01-01T00:00:00Z"
				+ "&spr=https&sig=" + "a".repeat(44);

		new SecretStore(keychain).put("profile-1", sas);

		assertEquals(sas, new SecretStore(keychain).get("profile-1"));
	}

	@Test
	@DisplayName("Saving again replaces what was held")
	void replacesASecret() throws Exception {

		SecretStore store = new SecretStore(keychain);
		store.put("profile-1", SECRET);
		store.put("profile-1", "cm90YXRlZA==");

		assertEquals("cm90YXRlZA==", store.get("profile-1"));
	}

	@Test
	@DisplayName("Forgetting one profile leaves the others alone")
	void removesOneProfile() throws Exception {

		SecretStore store = new SecretStore(keychain);
		store.put("profile-1", SECRET);
		store.put("profile-2", "c2Vjb25k");

		store.remove("profile-1");

		assertNull(store.get("profile-1"));
		assertFalse(store.has("profile-1"));
		assertEquals("c2Vjb25k", store.get("profile-2"));
		assertTrue(store.has("profile-2"));
	}

	@Test
	@DisplayName("A blank secret removes the entry rather than storing nothing")
	void treatsABlankSecretAsRemoval() throws Exception {

		SecretStore store = new SecretStore(keychain);
		store.put("profile-1", SECRET);

		store.put("profile-1", "  ");

		assertNull(store.get("profile-1"));
		assertTrue(keychain.entries.isEmpty());
	}

	@Test
	@DisplayName("A secret too long for one entry is refused, and nothing is half-saved")
	void refusesAnOverlongSecret() {

		SecretStore store = new SecretStore(keychain);

		assertThrows(IOException.class, () -> store.put("profile-1", "x".repeat(SecretStore.MAX_SECRET_CHARS + 1)));
		assertTrue(keychain.entries.isEmpty());
	}

	@Test
	@DisplayName("A keychain that refuses the write reports its own reason")
	void reportsALockedKeychain() {

		keychain.failWrites = "";

		IOException failure = assertThrows(IOException.class, () -> new SecretStore(keychain).put("profile-1", SECRET));

		assertEquals("The keychain is locked.", failure.getMessage());
	}

	@Test
	@DisplayName("Without a credential store, saving fails and says why")
	void refusesToSaveWithoutACredentialStore() {

		SecretStore.useCredentialStore(null);
		SecretStore store = SecretStore.defaultStore();

		assertThrows(IOException.class, () -> store.put("profile-1", SECRET));
		assertNull(store.get("profile-1"));
	}

	@Test
	@DisplayName("The default store uses the credential store the host installed")
	void usesTheInstalledCredentialStore() throws Exception {

		SecretStore.useCredentialStore(keychain);

		SecretStore.defaultStore().put("profile-1", SECRET);

		assertEquals(SECRET, keychain.entries.get("profile-1"));
	}

	@Test
	@DisplayName("Reading an absent entry is empty, not an error")
	void readsAnAbsentEntry() {
		assertNull(new SecretStore(keychain).get("profile-1"));
		assertFalse(new SecretStore(keychain).has("profile-1"));
	}

	@Test
	@DisplayName("An id the credential store could not take is ignored")
	void ignoresUnusableIds() throws Exception {

		SecretStore store = new SecretStore(keychain);
		store.put("a|b", SECRET);
		store.put(" ", SECRET);
		store.put(null, SECRET);

		assertTrue(keychain.entries.isEmpty());
		assertNull(store.get("a|b"));
	}
}
