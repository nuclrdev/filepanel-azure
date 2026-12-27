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
package dev.nuclr.plugin.core.panel.azure.transfer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.nuclr.platform.NuclrCredentialException;
import dev.nuclr.platform.NuclrCredentialStore;
import dev.nuclr.plugin.core.panel.azure.AzureClients;
import dev.nuclr.plugin.core.panel.azure.AzureFilePanelPlugin;
import dev.nuclr.plugin.core.panel.azure.auth.CredentialsResolver;
import dev.nuclr.plugin.core.panel.azure.auth.AzureCredentials;
import dev.nuclr.plugin.core.panel.azure.auth.AzureProfile;
import dev.nuclr.plugin.core.panel.azure.auth.AzureProfileStore;
import dev.nuclr.plugin.core.panel.azure.auth.SecretCache;
import dev.nuclr.plugin.core.panel.azure.auth.SecretStore;

class AzureTransferTest {

	private static final String KEY =
			"Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";

	@TempDir
	Path dir;

	private final Keychain keychain = new Keychain();
	private Path file;
	private AzureProfileStore store;
	private SecretStore secrets;
	private AzureFilePanelPlugin plugin;

	@BeforeEach
	void setUp() {
		file = dir.resolve("profiles.json");
		store = new AzureProfileStore(file);
		secrets = new SecretStore(keychain);
		AzureClients.useStore(store);
		AzureClients.useSecretStore(secrets);
		plugin = new AzureFilePanelPlugin();
		plugin.preinit(null);
	}

	@AfterEach
	void tearDown() {
		plugin.unload();
		SecretCache.clear();
		CredentialsResolver.clear();
		AzureClients.useStore(AzureProfileStore.defaultStore());
		AzureClients.useSecretStore(SecretStore.defaultStore());
	}

	/** One action through the plugin's act, as Commander sends it. */
	private Map<String, Object> act(String action, Map<String, Object> input) {
		var data = new HashMap<String, Object>(input);
		data.put("transfer.protocol", 1);
		if (!action.equals(AzureTransfer.Describe)) {
			data.putIfAbsent("type", "connections");
		}
		plugin.act(null, action, List.of(), null, data, null);
		return data;
	}

	@SuppressWarnings("unchecked")
	private List<Map<String, Object>> rows() {
		return (List<Map<String, Object>>) act(AzureTransfer.Snapshot, Map.of()).get("rows");
	}

	@Test
	void describeDeclaresTheConnectionsCategoryAndOneSecret() {
		var data = act(AzureTransfer.Describe, Map.of());

		@SuppressWarnings("unchecked")
		var provider = ((List<Map<String, Object>>) data.get("transfer.providers")).getFirst();
		assertEquals("connections", provider.get("type"));
		assertEquals(1, provider.get("version"));
		assertEquals("Azure", provider.get("title"));
		var kinds = new HashMap<String, Object>();
		var suffixes = new HashMap<String, Object>();
		for (Object field : (List<?>) provider.get("fields")) {
			var map = (Map<?, ?>) field;
			String name = (String) map.get("name");
			assertTrue(name.matches("[A-Za-z][A-Za-z0-9_.-]{0,63}"), name);
			kinds.put(name, map.get("kind"));
			suffixes.put(name, map.get("credentialSuffix"));
		}
		assertEquals("ROUTING", kinds.get("endpoint"));
		assertEquals("ROUTING", kinds.get("accountName"));
		assertEquals("PLAIN", kinds.get("authMode"));
		assertEquals("PLAIN", kinds.get("tenant"));
		assertEquals("PLAIN", kinds.get("rememberSecret"));
		assertEquals("PLAIN", kinds.get("container"));
		assertEquals("SECRET", kinds.get("secret"));
		assertEquals("", suffixes.get("secret"));
		assertEquals(1, kinds.values().stream().filter("SECRET"::equals).count());
	}

	@Test
	void aSnapshotNeverCarriesASecret() throws Exception {
		var profile = accountKey("a", "prod");
		profile.setEndpoint("https://admin:hunter2@storage.example.com:9000/acct?sv=2021-08-06&sig=tok&keep=1");
		store.upsert(profile);
		secrets.put("a", KEY);

		var row = rows().getFirst();

		assertEquals("a", row.get("rowId"));
		assertEquals("prod", row.get("label"));
		assertEquals(true, row.get("hasSecrets"));
		var fields = (Map<?, ?>) row.get("fields");
		assertEquals("https://storage.example.com:9000/acct?sv=2021-08-06&keep=1", fields.get("endpoint"));
		assertEquals("acct", fields.get("accountName"));
		assertEquals("ACCOUNT_KEY", fields.get("authMode"));
		assertEquals("true", fields.get("rememberSecret"));
		String all = fields.toString();
		assertFalse(all.contains("hunter2") || all.contains("tok") || all.contains(KEY), all);
		fields.values().forEach(value -> assertTrue(value instanceof String));
	}

	@Test
	void readSecretsGivesTheAccountKey() throws Exception {
		store.upsert(accountKey("a", "prod"));
		secrets.put("a", KEY);
		rows();

		var answer = (Map<?, ?>) act(AzureTransfer.ReadSecrets, Map.of("rowId", "a")).get("secrets");

		assertEquals(Map.of("secret", KEY), answer);
	}

	@Test
	void aSasProfileExportsItsToken() throws Exception {
		var profile = accountKey("s", "sas");
		profile.setAuthMode(AzureProfile.AuthMode.SAS_TOKEN);
		store.upsert(profile);
		secrets.put("s", "sv=2021-08-06&sr=c&sig=abc");

		assertEquals(true, rows().getFirst().get("hasSecrets"));
		assertEquals(Map.of("secret", "sv=2021-08-06&sr=c&sig=abc"),
				act(AzureTransfer.ReadSecrets, Map.of("rowId", "s")).get("secrets"));
	}

	@Test
	void aSignInProfileExportsNoSecretEvenIfOneIsLeftInTheKeychain() throws Exception {
		var profile = new AzureProfile();
		profile.setId("p");
		profile.setAuthMode(AzureProfile.AuthMode.ENTRA);
		profile.setAccountName("corp");
		profile.setTenant("contoso.onmicrosoft.com");
		store.upsert(profile);
		secrets.put("p", KEY); // left behind by an earlier mode

		var row = rows().getFirst();

		assertEquals(false, row.get("hasSecrets"));
		assertEquals("contoso.onmicrosoft.com", ((Map<?, ?>) row.get("fields")).get("tenant"));
		assertEquals("ENTRA", ((Map<?, ?>) row.get("fields")).get("authMode"));
		assertEquals(Map.of(), act(AzureTransfer.ReadSecrets, Map.of("rowId", "p")).get("secrets"));
	}

	@Test
	void anEntryWithoutAnIdIsStillExportable() throws Exception {
		Files.writeString(file, "[{\"id\":\"\",\"name\":\"legacy\"},{\"id\":\"b\",\"name\":\"other\"}]");

		var first = rows();
		var second = rows();

		assertEquals(List.of("#1", "b"), first.stream().map(row -> row.get("rowId")).toList());
		assertEquals(first.stream().map(row -> row.get("rowId")).toList(),
				second.stream().map(row -> row.get("rowId")).toList(), "row ids are stable between snapshots");
		assertEquals(false, first.getFirst().get("hasSecrets"));
		assertEquals(Map.of(), act(AzureTransfer.ReadSecrets, Map.of("rowId", "#1")).get("secrets"));
	}

	@Test
	void findEmbeddedSecretsNamesAnEndpointThatStillCarriesOne() {
		assertEquals(List.of("endpoint"), embedded("https://u:p@storage:9000"));
		assertEquals(List.of("endpoint"), embedded("https://acct.blob.core.windows.net/?sv=2021-08-06&sig=abc"));
		assertEquals(List.of("endpoint"), embedded("storage:9000?SharedAccessSignature=abc"));
		assertEquals(List.of(), embedded("https://acct.blob.core.windows.net"));
		assertEquals(List.of(), embedded("http://127.0.0.1:10000/devstoreaccount1"));
		assertEquals(List.of(), act(AzureTransfer.FindEmbeddedSecrets, Map.of("fields", Map.of("name", "x")))
				.get("fieldNames"));
	}

	private Object embedded(String endpoint) {
		return act(AzureTransfer.FindEmbeddedSecrets, Map.of("fields", Map.of("endpoint", endpoint))).get("fieldNames");
	}

	@Test
	void applyAppendsUnderTheGivenIdsKeepsTheRestAndNeverWritesTheKeychain() throws Exception {
		store.upsert(accountKey("existing", "local"));
		secrets.put("existing", KEY);
		var before = new LinkedHashMap<>(keychain.entries);

		var data = act(AzureTransfer.Apply, Map.of("items", List.of(
				item("new-1", Map.of("name", "emulator", "authMode", "ACCOUNT_KEY", "accountName", "devstoreaccount1",
						"rememberSecret", "true",
						"endpoint", "https://root:crafted@storage.example.com:9000/dev?sig=t",
						"container", "data", "prefix", "reports/")),
				item("new-2", Map.of("authMode", "ENTRA", "accountName", "corp", "tenant", "contoso.com")),
				item("new-3", Map.of("accountName", "plain")))));

		var ids = store.loadAsSaved().stream().map(AzureProfile::getId).toList();
		assertEquals(List.of("existing", "new-1", "new-2", "new-3"), ids);
		AzureProfile emulator = store.byId("new-1");
		assertEquals("emulator", emulator.getName());
		assertEquals("devstoreaccount1", emulator.getAccountName());
		assertTrue(emulator.isRememberSecret());
		assertEquals("https://storage.example.com:9000/dev", emulator.getEndpoint(), "a crafted file cannot keep a password");
		assertEquals("data", emulator.getContainer());
		assertEquals("reports/", emulator.getPrefix());
		AzureProfile entra = store.byId("new-2");
		assertEquals(AzureProfile.AuthMode.ENTRA, entra.getAuthMode());
		assertEquals("contoso.com", entra.getTenant());
		assertEquals(AzureProfile.AuthMode.ENTRA, store.byId("new-3").getAuthMode(), "no mode means sign-in");
		assertFalse(data.containsKey("recoveredSecrets"));
		assertEquals(before, keychain.entries, "apply never writes the keychain");
		assertFalse(Files.readString(file).contains("crafted"));
	}

	@Test
	void anImportedProfileUsesTheKeyCommanderStoresUnderItsNewId() throws Exception {
		act(AzureTransfer.Apply, Map.of("items", List.of(item("new-1",
				Map.of("authMode", "ACCOUNT_KEY", "accountName", "acct", "rememberSecret", "true")))));
		// What Commander does after apply returns: newId + credentialSuffix ("").
		keychain.entries.put("new-1", KEY);

		var credentials = new CredentialsResolver(secrets).resolve(store.byId("new-1"));

		assertEquals(AzureCredentials.Kind.SHARED_KEY, credentials.kind());
		assertEquals("acct", credentials.accountName());
		assertEquals(KEY, credentials.secret());
	}

	@Test
	void applyOverAnUnreadableStoreThrowsAndChangesNothing() throws Exception {
		Files.writeString(file, "{not json");
		byte[] before = Files.readAllBytes(file);

		assertThrows(IllegalStateException.class,
				() -> act(AzureTransfer.Apply, Map.of("items", List.of(item("n", Map.of("name", "x"))))));
		assertThrows(IllegalStateException.class, () -> act(AzureTransfer.Remove, Map.of("ids", List.of("n"))));
		assertArrayEquals(before, Files.readAllBytes(file));
	}

	@Test
	void aFailedWriteThrowsAndLeavesTheFileAsItWas() throws Exception {
		store.upsert(accountKey("existing", "local"));
		byte[] before = Files.readAllBytes(file);
		Files.createDirectory(dir.resolve("profiles.json.tmp")); // the write cannot land

		assertThrows(UncheckedIOException.class,
				() -> act(AzureTransfer.Apply, Map.of("items", List.of(item("n", Map.of("name", "x"))))));
		assertArrayEquals(before, Files.readAllBytes(file));
	}

	@Test
	void anUnknownAuthModeIsRefusedBeforeAnythingIsWritten() throws Exception {
		store.upsert(accountKey("existing", "local"));
		byte[] before = Files.readAllBytes(file);

		assertThrows(IllegalArgumentException.class, () -> act(AzureTransfer.Apply,
				Map.of("items", List.of(item("n", Map.of("authMode", "NOPE"))))));
		assertArrayEquals(before, Files.readAllBytes(file));
	}

	@Test
	void removeDeletesOnlyTheGivenIds() throws Exception {
		store.upsert(accountKey("keep", "a"));
		store.upsert(accountKey("drop", "b"));

		act(AzureTransfer.Remove, Map.of("ids", List.of("drop", "unknown")));

		assertEquals(List.of("keep"), store.loadAsSaved().stream().map(AzureProfile::getId).toList());
	}

	@Test
	void anotherProtocolVersionOrCategoryIsNotAnswered() {
		var data = new HashMap<String, Object>();
		data.put("transfer.protocol", 2);
		plugin.act(null, AzureTransfer.Describe, List.of(), null, data, null);
		assertEquals(Map.of("transfer.protocol", 2), data);

		var other = act(AzureTransfer.Snapshot, Map.of("type", "profiles"));
		assertFalse(other.containsKey("rows"));
		var noType = new HashMap<String, Object>(Map.of("transfer.protocol", 1));
		plugin.act(null, AzureTransfer.Snapshot, List.of(), null, noType, null);
		assertFalse(noType.containsKey("rows"));
	}

	@Test
	void everyExportedFieldIsDeclaredAndNotSecret() {
		var profile = accountKey("x", "n");
		profile.setTenant("t");
		profile.setEndpoint("https://e");
		profile.setContainer("b");
		profile.setPrefix("p/");
		var exported = new ArrayList<>(AzureTransfer.fields(profile).keySet());

		assertEquals(8, exported.size(), exported.toString());
		assertTrue(AzureTransfer.fieldNames().containsAll(exported), exported.toString());
		assertFalse(exported.contains("secret"));
	}

	private static AzureProfile accountKey(String id, String name) {
		var profile = new AzureProfile();
		profile.setId(id);
		profile.setName(name);
		profile.setAuthMode(AzureProfile.AuthMode.ACCOUNT_KEY);
		profile.setAccountName("acct");
		profile.setRememberSecret(true);
		return profile;
	}

	private static Map<String, Object> item(String id, Map<String, String> fields) {
		return Map.of("newId", id, "fields", fields, "keyFiles", Map.of());
	}

	/** The OS credential store in memory; {@link #failWrites} stands in for a locked keychain. */
	private static final class Keychain implements NuclrCredentialStore {

		final Map<String, String> entries = new LinkedHashMap<>();
		boolean failWrites;

		@Override
		public Optional<String> get(String key) {
			return Optional.ofNullable(entries.get(key));
		}

		@Override
		public void set(String key, String secret) throws NuclrCredentialException {
			if (failWrites) {
				throw new NuclrCredentialException(NuclrCredentialException.Reason.ACCESS_FAILED, "Locked.");
			}
			entries.put(key, secret);
		}

		@Override
		public void delete(String key) {
			entries.remove(key);
		}
	}
}
