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

import java.io.IOException;
import java.util.Optional;

import dev.nuclr.platform.NuclrCredentialException;
import dev.nuclr.platform.NuclrCredentialStore;

import lombok.extern.slf4j.Slf4j;

/**
 * Storage for the secrets of profiles the user has asked this machine to remember.
 *
 * <p>Separate from {@link AzureProfileStore} on purpose. That file stays free of secrets and safe to
 * sync. Only profiles with {@link AzureProfile#isRememberSecret()} set ever reach here, and a secret
 * the endpoint rejects is deleted again, so a rotated key does not leave the user stuck behind a
 * saved one that no longer works.
 *
 * <p>The secrets live in the OS credential store - Windows Credential Manager, macOS Keychain, or
 * the Linux Secret Service - reached through the {@link NuclrCredentialStore} the host hands this
 * plugin, already scoped to its id. An account key or SAS token is kept under the profile id. Both
 * fit comfortably in one entry: Windows allows 1280 characters, an account key is 88 and a SAS token
 * a few hundred.
 */
@Slf4j
public final class SecretStore {

	/** The longest secret one credential-store entry is trusted to hold on every platform. */
	static final int MAX_SECRET_CHARS = 1200;

	/** The host's store, installed when the plugin is given its context. */
	private static volatile NuclrCredentialStore installed;

	/** The store to use, or {@code null} to use whatever the plugin was given. */
	private final NuclrCredentialStore explicit;

	/**
	 * Create a store over a credential store.
	 *
	 * @param credentials the OS credential store, or {@code null} to use the one installed by
	 *                    {@link #useCredentialStore}
	 */
	public SecretStore(NuclrCredentialStore credentials) {
		this.explicit = credentials;
	}

	/**
	 * The production store: the host's credential store.
	 *
	 * @return the default store
	 */
	public static SecretStore defaultStore() {
		return new SecretStore(null);
	}

	/**
	 * Install the host's credential store for every {@link #defaultStore()}. Called from the
	 * plugin's {@code preinit}; every instance of the plugin is given a view of the same entries.
	 *
	 * @param credentials the store, or {@code null} when the host offers none
	 */
	public static void useCredentialStore(NuclrCredentialStore credentials) {
		installed = credentials;
	}

	/**
	 * The remembered secret for a profile.
	 *
	 * @param profileId the profile id
	 * @return the account key or SAS token, or {@code null} when nothing is remembered for it
	 */
	public synchronized String get(String profileId) {
		if (!isUsableKey(profileId)) {
			return null;
		}
		NuclrCredentialStore credentials = credentials();
		if (credentials == null) {
			return null;
		}
		try {
			Optional<String> secret = credentials.get(profileId);
			return secret.filter(value -> !value.isBlank()).orElse(null);
		} catch (NuclrCredentialException e) {
			log.debug("No saved Azure secret for {}: {}", profileId, e.getMessage());
			return null;
		}
	}

	/**
	 * Remember a profile's secret on this machine, replacing anything held for it.
	 *
	 * @param profileId the profile id
	 * @param secret    the account key or SAS token; a blank value removes the entry instead
	 * @throws IOException if the credential store is missing or refuses; the message is fit to
	 *                     show a user
	 */
	public synchronized void put(String profileId, String secret) throws IOException {

		if (!isUsableKey(profileId)) {
			return;
		}
		if (secret == null || secret.isBlank()) {
			remove(profileId);
			return;
		}
		if (secret.length() > MAX_SECRET_CHARS) {
			throw new IOException("The secret is too long to save, so it is kept for this session only.");
		}

		NuclrCredentialStore credentials = credentials();
		if (credentials == null) {
			throw new IOException("This machine has no OS credential store Commander can use, so the secret"
					+ " is kept for this session only.");
		}
		try {
			credentials.set(profileId, secret);
		} catch (NuclrCredentialException e) {
			throw new IOException(e.getMessage(), e);
		}
	}

	/**
	 * Forget a profile's remembered secret.
	 *
	 * @param profileId the profile id
	 * @throws IOException if the credential store cannot be changed
	 */
	public synchronized void remove(String profileId) throws IOException {

		if (!isUsableKey(profileId)) {
			return;
		}
		NuclrCredentialStore credentials = credentials();
		if (credentials == null) {
			return;
		}
		try {
			credentials.delete(profileId);
		} catch (NuclrCredentialException e) {
			throw new IOException(e.getMessage(), e);
		}
	}

	/**
	 * Whether anything is remembered for a profile.
	 *
	 * @param profileId the profile id
	 * @return {@code true} when a secret is stored for it
	 */
	public synchronized boolean has(String profileId) {
		return get(profileId) != null;
	}

	private NuclrCredentialStore credentials() {
		return explicit != null ? explicit : installed;
	}

	/**
	 * The credential store refuses blank keys and keys with NUL or '|'. Profile ids are generated
	 * UUIDs and always pass; this guards ids that reached the store some other way.
	 */
	private static boolean isUsableKey(String profileId) {
		return profileId != null && !profileId.isBlank()
				&& profileId.indexOf('|') < 0 && profileId.indexOf('\0') < 0;
	}
}
