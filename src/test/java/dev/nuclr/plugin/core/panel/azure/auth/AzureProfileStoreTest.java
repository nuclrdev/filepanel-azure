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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Covers the saved-profile file: that it round-trips, that it survives being broken, and - the point
 * of the whole design - that it never contains a secret.
 */
class AzureProfileStoreTest {

	private static AzureProfile accountKeyProfile() {
		var profile = new AzureProfile();
		profile.setName("Production");
		profile.setAuthMode(AzureProfile.AuthMode.ACCOUNT_KEY);
		profile.setAccountName("prodaccount");
		profile.setTenant("contoso.onmicrosoft.com");
		return profile;
	}

	@Test
	@DisplayName("A profile round-trips through the file")
	void roundTrips(@TempDir Path directory) throws IOException {

		var store = new AzureProfileStore(directory.resolve("profiles.json"));
		AzureProfile saved = accountKeyProfile();
		saved.setEndpoint("https://prodaccount.blob.core.usgovcloudapi.net");
		saved.setRememberSecret(true);
		saved.setContainer("data");
		saved.setPrefix("reports/");
		store.upsert(saved);

		AzureProfile loaded = store.byId(saved.getId());

		assertNotNull(loaded);
		assertEquals("Production", loaded.getName());
		assertEquals(AzureProfile.AuthMode.ACCOUNT_KEY, loaded.getAuthMode());
		assertEquals("prodaccount", loaded.getAccountName());
		assertEquals("contoso.onmicrosoft.com", loaded.getTenant());
		assertEquals("https://prodaccount.blob.core.usgovcloudapi.net", loaded.getEndpoint());
		assertTrue(loaded.isRememberSecret());
		assertEquals("data", loaded.getContainer());
		assertEquals("reports/", loaded.getPrefix());
	}

	@Test
	@DisplayName("The saved file contains no secret, whatever was entered")
	void secretsAreNeverWritten(@TempDir Path directory) throws IOException {

		// The whole reason the secret lives in SecretCache rather than on the profile: a synced or
		// backed-up profile file must not be a credential leak.
		Path file = directory.resolve("profiles.json");
		var store = new AzureProfileStore(file);
		AzureProfile profile = accountKeyProfile();
		store.upsert(profile);
		SecretCache.put(profile.getId(), "c3VwZXItc2VjcmV0LXZhbHVl");

		String contents = Files.readString(file, StandardCharsets.UTF_8);

		assertFalse(contents.contains("c3VwZXItc2VjcmV0LXZhbHVl"));
		assertTrue(contents.contains("prodaccount"), "the account name is not a secret and is saved");
		SecretCache.drop(profile.getId());
	}

	@Test
	@DisplayName("Profiles come back sorted by display name")
	void loadIsSorted(@TempDir Path directory) throws IOException {

		var store = new AzureProfileStore(directory.resolve("profiles.json"));
		var zebra = accountKeyProfile();
		zebra.setName("Zebra");
		var alpha = accountKeyProfile();
		alpha.setName("alpha");
		store.save(List.of(zebra, alpha));

		List<AzureProfile> loaded = store.load();

		assertEquals(List.of("alpha", "Zebra"), loaded.stream().map(AzureProfile::getName).toList());
	}

	@Test
	@DisplayName("Upsert replaces by id rather than adding a duplicate")
	void upsertReplaces(@TempDir Path directory) throws IOException {

		var store = new AzureProfileStore(directory.resolve("profiles.json"));
		AzureProfile profile = accountKeyProfile();
		store.upsert(profile);

		profile.setName("Renamed");
		store.upsert(profile);

		assertEquals(1, store.load().size());
		assertEquals("Renamed", store.byId(profile.getId()).getName());
	}

	@Test
	@DisplayName("Removing a profile leaves the others alone")
	void removeKeepsTheRest(@TempDir Path directory) throws IOException {

		var store = new AzureProfileStore(directory.resolve("profiles.json"));
		AzureProfile keep = accountKeyProfile();
		keep.setName("Keep");
		AzureProfile drop = accountKeyProfile();
		drop.setName("Drop");
		store.save(List.of(keep, drop));

		store.remove(drop.getId());

		assertEquals(1, store.load().size());
		assertEquals("Keep", store.load().get(0).getName());
		assertNull(store.byId(drop.getId()));
	}

	@Test
	@DisplayName("A missing file reads as an empty list")
	void missingFileIsEmpty(@TempDir Path directory) {
		assertTrue(new AzureProfileStore(directory.resolve("nothing.json")).load().isEmpty());
	}

	@Test
	@DisplayName("A corrupt file costs the saved list, not the use of the panel")
	void corruptFileIsEmpty(@TempDir Path directory) throws IOException {

		Path file = directory.resolve("profiles.json");
		Files.writeString(file, "{ this is not json", StandardCharsets.UTF_8);

		assertTrue(new AzureProfileStore(file).load().isEmpty());
	}

	@Test
	@DisplayName("Unknown fields from a newer version are ignored rather than fatal")
	void unknownFieldsAreIgnored(@TempDir Path directory) throws IOException {

		Path file = directory.resolve("profiles.json");
		Files.writeString(file, """
				[ { "id": "abc", "name": "Future", "authMode": "ACCOUNT_KEY",
				    "accountName": "acct", "somethingNewerVersionsAdded": true } ]
				""", StandardCharsets.UTF_8);

		List<AzureProfile> loaded = new AzureProfileStore(file).load();

		assertEquals(1, loaded.size());
		assertEquals("Future", loaded.get(0).getName());
	}

	@Test
	@DisplayName("A profile missing its id is given one")
	void missingIdIsGenerated(@TempDir Path directory) throws IOException {

		Path file = directory.resolve("profiles.json");
		Files.writeString(file, "[ { \"name\": \"No id\", \"accountName\": \"acct\" } ]", StandardCharsets.UTF_8);

		List<AzureProfile> loaded = new AzureProfileStore(file).load();

		assertEquals(1, loaded.size());
		assertNotNull(loaded.get(0).getId());
		assertFalse(loaded.get(0).getId().isBlank());
		assertEquals(AzureProfile.AuthMode.ENTRA, loaded.get(0).getAuthMode(), "a missing mode defaults to sign-in");
	}

	@Test
	@DisplayName("A profile with no name describes where it points")
	void unnamedProfileDescribesItself() {

		var containerScoped = new AzureProfile();
		containerScoped.setContainer("photos");
		containerScoped.setPrefix("2026/");
		assertEquals("az://photos/2026/", containerScoped.displayName());

		var custom = new AzureProfile();
		custom.setEndpoint("http://127.0.0.1:10000/devstoreaccount1");
		assertEquals("http://127.0.0.1:10000/devstoreaccount1", custom.displayName());

		var plain = new AzureProfile();
		plain.setAccountName("corpdata");
		assertEquals("corpdata.blob.core.windows.net", plain.displayName());

		assertEquals("Azure Blob Storage", new AzureProfile().displayName());
	}

	@Test
	@DisplayName("A profile says how it signs in, without saying anything secret")
	void describesItsAuthentication() {

		var profile = new AzureProfile();
		assertEquals("Microsoft Entra ID", profile.describeAuth(), "a new profile signs in");
		assertFalse(profile.getAuthMode().usesSecret());

		profile.setTenant("contoso.com");
		assertEquals("Microsoft Entra ID: contoso.com", profile.describeAuth());

		profile.setAuthMode(AzureProfile.AuthMode.ACCOUNT_KEY);
		assertEquals("Account key", profile.describeAuth());
		assertTrue(profile.getAuthMode().usesSecret());

		profile.setAuthMode(AzureProfile.AuthMode.SAS_TOKEN);
		assertTrue(profile.getAuthMode().usesSecret());
		assertFalse(AzureProfile.AuthMode.ENVIRONMENT.usesSecret());
	}

	@Test
	@DisplayName("A starting prefix is normalised to a usable key prefix")
	void prefixIsNormalised() {

		var profile = new AzureProfile();

		profile.setPrefix("reports");
		assertEquals("reports/", profile.effectivePrefix(), "a prefix always ends in a slash");

		profile.setPrefix("/reports/2026/");
		assertEquals("reports/2026/", profile.effectivePrefix(), "keys have no leading slash");

		profile.setPrefix("   ");
		assertEquals("", profile.effectivePrefix());

		profile.setPrefix(null);
		assertEquals("", profile.effectivePrefix());
	}
}
