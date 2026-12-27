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
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import lombok.extern.slf4j.Slf4j;

/**
 * Turns a saved {@link AzureProfile} into credentials a request can be authorised with, and keeps
 * the result around until it goes stale.
 *
 * <p>This is the single place that knows what each authentication mode means:
 *
 * <ul>
 *   <li>{@link AzureProfile.AuthMode#ENTRA} - always the Azure CLI, which refreshes the Microsoft
 *       Entra token from its own cache. A missing or expired sign-in surfaces as
 *       {@link AzureCli.LoginRequiredException} so the caller can offer to sign in.</li>
 *   <li>{@link AzureProfile.AuthMode#ACCOUNT_KEY} and {@link AzureProfile.AuthMode#SAS_TOKEN} - the
 *       account name from the profile, the secret from {@link SecretCache}, prompting once per
 *       session when it is not there yet.</li>
 *   <li>{@link AzureProfile.AuthMode#ENVIRONMENT} - environment variables, then a service principal,
 *       then the machine's managed identity.</li>
 * </ul>
 *
 * <p>Results are cached per profile id. Tokens carry an expiry and are re-resolved shortly before
 * it, so a long browsing session across a token boundary refreshes on its own rather than failing.
 * {@link #invalidate} drops an entry after the endpoint rejects it, which is what turns a 403 into a
 * re-prompt instead of a dead panel.
 */
@Slf4j
public final class CredentialsResolver {

	/** Profile id to the last resolved, still-usable credentials. */
	private static final Map<String, AzureCredentials> CACHE = new ConcurrentHashMap<>();

	private final SecretStore secrets;

	/** Create a resolver reading the user's saved secrets. */
	public CredentialsResolver() {
		this(SecretStore.defaultStore());
	}

	/**
	 * Create a resolver over an explicit secret store, as tests do.
	 *
	 * @param secrets where remembered secrets are kept
	 */
	public CredentialsResolver(SecretStore secrets) {
		this.secrets = secrets;
	}

	/**
	 * Resolve credentials for a profile, using the cached set when it is still good.
	 *
	 * <p>May block: it can shell out to the Azure CLI, reach the instance metadata service, or put a
	 * modal prompt on screen, so callers must be off the event dispatch thread.
	 *
	 * @param profile the profile to authenticate
	 * @return usable credentials, never {@code null}
	 * @throws IOException when no credentials could be obtained; the message is fit to show a user
	 */
	public AzureCredentials resolve(AzureProfile profile) throws IOException {

		AzureCredentials cached = CACHE.get(profile.getId());
		if (cached != null && cached.isUsable()) {
			return cached;
		}
		if (cached != null) {
			log.info("Credentials for Azure profile {} expired; re-resolving", profile.displayName());
			CACHE.remove(profile.getId());
		}

		AzureProfile.AuthMode mode = profile.getAuthMode() == null ? AzureProfile.AuthMode.ENTRA : profile.getAuthMode();
		AzureCredentials resolved = switch (mode) {
			case ENTRA -> fromEntra(profile);
			case ACCOUNT_KEY, SAS_TOKEN -> fromSecret(profile, mode);
			case ENVIRONMENT -> fromEnvironment(profile);
		};

		CACHE.put(profile.getId(), resolved);
		return resolved;
	}

	/**
	 * Drop the cached credentials for a profile so the next request resolves them again - and, for
	 * a typed secret, asks for it again.
	 *
	 * @param profile the profile whose credentials should be resolved afresh
	 */
	public void invalidate(AzureProfile profile) {
		if (profile == null) {
			return;
		}
		CACHE.remove(profile.getId());
		if (usesSecret(profile)) {
			SecretCache.drop(profile.getId());
		}
	}

	/**
	 * Drop everything held for a profile whose credentials the endpoint has just <em>rejected</em>,
	 * including any secret saved on this machine.
	 *
	 * <p>Distinct from {@link #invalidate} on purpose. Invalidating is routine - a profile was
	 * edited, a session ended - and must leave a saved secret alone, or editing a profile's
	 * container would silently throw its key away. A rejection is different: a saved key that no
	 * longer works is worse than none, because it would be re-offered on every attempt instead of
	 * the user being asked for the new one.
	 *
	 * @param profile the profile whose credentials were rejected
	 */
	public void rejected(AzureProfile profile) {

		if (profile == null) {
			return;
		}
		invalidate(profile);

		if (!usesSecret(profile)) {
			return;
		}
		try {
			if (secrets.has(profile.getId())) {
				log.info("Forgetting the saved secret for {}: the endpoint rejected it", profile.displayName());
				secrets.remove(profile.getId());
			}
		} catch (IOException e) {
			log.warn("Could not forget the saved secret for {}: {}", profile.displayName(), e.getMessage());
		}
	}

	/**
	 * Drop every cached credential; called when the plugin unloads.
	 */
	public static void clear() {
		CACHE.clear();
	}

	private static boolean usesSecret(AzureProfile profile) {
		return profile.getAuthMode() != null && profile.getAuthMode().usesSecret();
	}

	// -------------------------------------------------------------------------
	// Per-mode resolution
	// -------------------------------------------------------------------------

	/** Microsoft Entra always goes through the CLI, which owns the token cache and its refresh. */
	private AzureCredentials fromEntra(AzureProfile profile) throws IOException {
		String account = requireAccount(profile);
		AzureCredentials credentials = AzureCli.accessToken(account, profile.getTenant());
		log.info("Resolved Azure profile {} through the Azure CLI (expires {})",
				profile.displayName(), credentials.expiresAt());
		return credentials;
	}

	/** Account name from the profile, key or SAS from the session cache, the saved store or a prompt. */
	private AzureCredentials fromSecret(AzureProfile profile, AzureProfile.AuthMode mode) throws IOException {

		String account = requireAccount(profile);
		String secret = SecretCache.secret(profile.getId());

		// Anything remembered on this machine counts as already entered, which is the whole point
		// of remembering it: the prompt below is never reached on the second run. Deliberately not
		// gated on the profile's own flag - the store only ever holds what the user asked it to
		// hold, and one source of truth cannot disagree with itself.
		if (secret == null || secret.isBlank()) {
			String saved = secrets.get(profile.getId());
			if (saved != null && !saved.isBlank()) {
				secret = saved;
				SecretCache.put(profile.getId(), secret);
			}
		}

		if (secret == null || secret.isBlank()) {
			SecretPrompt.Entry entered = SecretPrompt.ask(profile, false);
			if (entered == null) {
				throw new IOException(mode == AzureProfile.AuthMode.SAS_TOKEN
						? "No SAS token was entered for " + profile.displayName() + "."
						: "No account key was entered for " + profile.displayName() + ".");
			}
			secret = entered.secret();
			SecretCache.put(profile.getId(), secret);
			remember(profile, entered.remember(), secret);
		}

		try {
			return interpret(account, secret, mode);
		} catch (IOException e) {
			// What was typed can never work: do not keep offering it.
			rejected(profile);
			throw e;
		}
	}

	/**
	 * Read what was typed where a key or SAS token was asked for. People paste what the portal's
	 * copy button gives them, so a whole connection string, a SAS URL and a token with its leading
	 * {@code ?} are all taken for what they are.
	 *
	 * @param account the storage account
	 * @param secret  what was typed
	 * @param mode    whether a key or a SAS token was asked for
	 * @return the credentials it amounts to
	 * @throws IOException when it cannot be either; the message is fit to show a user
	 */
	static AzureCredentials interpret(String account, String secret, AzureProfile.AuthMode mode) throws IOException {

		String value = secret.trim();

		if (ConnectionString.looksLikeOne(value)) {
			ConnectionString connection = ConnectionString.parse(value);
			if (connection.accountName() != null && !connection.accountName().equalsIgnoreCase(account)) {
				throw new IOException("That connection string is for the account " + connection.accountName()
						+ ", not " + account + ".");
			}
			if (connection.accountKey() != null) {
				return AzureCredentials.sharedKey(account, validKey(connection.accountKey()))
						.at(account, connection.customBlobEndpoint());
			}
			if (connection.sasToken() != null) {
				return AzureCredentials.sas(account, connection.sasToken()).at(account, connection.customBlobEndpoint());
			}
			throw new IOException("That connection string carries neither an account key nor a SAS.");
		}

		// A SAS URL, or a bare token: the signature parameter gives either away.
		if (value.contains("sig=") && value.contains("sv=")) {
			int question = value.indexOf('?');
			return AzureCredentials.sas(account, question < 0 ? value : value.substring(question + 1));
		}

		if (mode == AzureProfile.AuthMode.SAS_TOKEN) {
			throw new IOException("That is not a SAS token: it has no signature (sig=).");
		}
		return AzureCredentials.sharedKey(account, validKey(value));
	}

	/** An account key is base64; anything else would only fail later, at the first signature. */
	private static String validKey(String key) throws IOException {
		try {
			if (Base64.getDecoder().decode(key.trim()).length == 0) {
				throw new IllegalArgumentException("empty");
			}
			return key.trim();
		} catch (IllegalArgumentException e) {
			throw new IOException("That is not an account key: it should be the base64 text shown under"
					+ " Access keys in the portal.");
		}
	}

	/**
	 * Act on the choice made in the prompt: save the secret for next time, or make sure nothing
	 * stale is left behind for a profile the user has decided not to remember.
	 *
	 * <p>A failure to write is reported to the log and no further: the credentials in hand are
	 * good, and the panel opening is worth more to the user than the convenience they asked for.
	 */
	private void remember(AzureProfile profile, boolean remember, String secret) {

		try {
			if (remember) {
				secrets.put(profile.getId(), secret);
				log.info("Saved the secret for {} on this machine", profile.displayName());
			} else {
				secrets.remove(profile.getId());
			}
		} catch (IOException e) {
			log.warn("Could not save the secret for {}: {}", profile.displayName(), e.getMessage());
		}
	}

	/** Whatever the machine already has: storage settings, a service principal, a managed identity. */
	private AzureCredentials fromEnvironment(AzureProfile profile) throws IOException {
		AzureCredentials credentials = EnvironmentCredentials.resolve(profile.getAccountName());
		if (credentials == null) {
			throw new IOException("No Azure Storage credentials were found in the environment for "
					+ profile.displayName() + ". Set AZURE_STORAGE_CONNECTION_STRING, "
					+ "or switch this profile to another authentication mode.");
		}
		return credentials;
	}

	private static String requireAccount(AzureProfile profile) throws IOException {
		String account = profile.getAccountName();
		if (account == null || account.isBlank()) {
			throw new IOException("Profile " + profile.displayName() + " has no storage account name. Edit it to add one.");
		}
		return account.trim();
	}
}
