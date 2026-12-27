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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Covers when a remembered secret survives and when it must not.
 *
 * <p>The distinction is the whole point of the feature: routine housekeeping has to leave a saved
 * key alone, or remembering it would be worthless, while a key the endpoint has rejected has to go,
 * or the user would be stuck re-offering it forever.
 */
class RememberedSecretTest {

	private static final String SECRET = 
			"Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";

	@AfterEach
	void clearCaches() {
		SecretCache.clear();
		CredentialsResolver.clear();
	}

	@Test
	@DisplayName("A remembered secret is used instead of prompting")
	void usesTheRememberedSecret(@TempDir Path dir) throws Exception {

		SecretStore secrets = storeIn(dir);
		AzureProfile profile = profile();
		secrets.put(profile.getId(), SECRET);

		// No prompt can appear in a headless test, so resolving at all is the assertion: had the
		// store been ignored, this would have tried to open a dialog instead of returning.
		AzureCredentials credentials = resolver(secrets).resolve(profile);

		assertEquals(AzureCredentials.Kind.SHARED_KEY, credentials.kind());
		assertEquals(SECRET, credentials.secret());
		assertEquals("testaccount", credentials.accountName());
	}

	@Test
	@DisplayName("A remembered secret is used even when the profile flag was never set")
	void doesNotGateReadingOnTheProfileFlag(@TempDir Path dir) throws Exception {

		// The flag records the choice made in the profile dialog; ticking "remember" in the
		// connect prompt writes the store without touching it. Reading must not depend on it.
		SecretStore secrets = storeIn(dir);
		AzureProfile profile = profile();
		profile.setRememberSecret(false);
		secrets.put(profile.getId(), SECRET);

		assertEquals(SECRET, resolver(secrets).resolve(profile).secret());
	}

	@Test
	@DisplayName("Editing a profile leaves the remembered secret in place")
	void invalidateKeepsTheSavedSecret(@TempDir Path dir) throws Exception {

		SecretStore secrets = storeIn(dir);
		AzureProfile profile = profile();
		secrets.put(profile.getId(), SECRET);

		// What happens on every profile edit, and at the end of every session.
		resolver(secrets).invalidate(profile);

		assertTrue(secrets.has(profile.getId()),
				"changing a container must not throw the saved key away");
	}

	@Test
	@DisplayName("Credentials the endpoint rejects are forgotten")
	void rejectionDropsTheSavedSecret(@TempDir Path dir) throws Exception {

		SecretStore secrets = storeIn(dir);
		AzureProfile profile = profile();
		secrets.put(profile.getId(), SECRET);

		resolver(secrets).rejected(profile);

		assertFalse(secrets.has(profile.getId()),
				"a rejected key must not be re-offered on the next attempt");
	}

	@Test
	@DisplayName("A remembered secret that could never be a key is forgotten on first use")
	void anUnusableSavedSecretIsDropped(@TempDir Path dir) throws Exception {

		SecretStore secrets = storeIn(dir);
		AzureProfile profile = profile();
		secrets.put(profile.getId(), "not base64 at all!");

		org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
				() -> resolver(secrets).resolve(profile));

		assertFalse(secrets.has(profile.getId()));
	}

	@Test
	@DisplayName("A sign-in profile has no secret to forget")
	void rejectionLeavesOtherModesAlone(@TempDir Path dir) throws Exception {

		SecretStore secrets = storeIn(dir);
		AzureProfile profile = profile();
		profile.setAuthMode(AzureProfile.AuthMode.ENTRA);
		secrets.put(profile.getId(), SECRET);

		resolver(secrets).rejected(profile);

		assertTrue(secrets.has(profile.getId()));
	}

	@Test
	@DisplayName("Rejecting a profile that saved nothing is harmless")
	void rejectionWithoutASavedSecret(@TempDir Path dir) {
		resolver(storeIn(dir)).rejected(profile());
	}

	private static AzureProfile profile() {
		AzureProfile profile = new AzureProfile();
		profile.setId("remembered-secret-test");
		profile.setAuthMode(AzureProfile.AuthMode.ACCOUNT_KEY);
		profile.setAccountName("testaccount");
		profile.setRememberSecret(true);
		return profile;
	}

	private static CredentialsResolver resolver(SecretStore secrets) {
		return new CredentialsResolver(secrets);
	}

	private static SecretStore storeIn(Path dir) {
		return new SecretStore(new InMemoryCredentialStore());
	}
}
