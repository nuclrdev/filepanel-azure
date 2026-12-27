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
package dev.nuclr.plugin.core.panel.azure.actions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.nuclr.platform.plugin.NuclrPluginCallback;
import dev.nuclr.plugin.core.panel.azure.AzureClients;
import dev.nuclr.plugin.core.panel.azure.AzureFilePanelPlugin;
import dev.nuclr.plugin.core.panel.azure.auth.AzureProfile;
import dev.nuclr.plugin.core.panel.azure.auth.AzureProfileStore;
import dev.nuclr.plugin.core.panel.azure.auth.SecretCache;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The actions against an in-memory Blob Storage server, run the way the commander runs them:
 * through {@code act} on an instance that shows no pane, with no other panel, no
 * selection and no focused resource.
 */
class AzureActionsTest {

	/** Records what an action reports, and answers its confirmations. */
	private static final class Recording implements NuclrPluginCallback {

		Map<String, Object> result;
		String error;
		boolean completed;
		boolean approve;
		final List<String> confirmTitles = new ArrayList<>();
		final List<String> confirmDiffs = new ArrayList<>();

		@Override
		public void onStart(String description) {
		}

		@Override
		public void onProgress(long current, long total) {
		}

		@Override
		public void onComplete() {
			completed = true;
		}

		@Override
		public void onError(String description, Exception e) {
			error = description;
		}

		@Override
		public boolean isCancelled() {
			return false;
		}

		@Override
		public void onResult(Map<String, Object> result) {
			this.result = result;
		}

		@Override
		public boolean confirm(String title, String details, String diff) {
			confirmTitles.add(title);
			confirmDiffs.add(diff);
			return approve;
		}
	}

	/** The storage emulator's published development key: valid base64, and no secret. */
	private static final String ACCOUNT_KEY =
			"Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";

	private FakeAzure azure;
	private FakeAzure other;
	private AzureFilePanelPlugin plugin;
	private AzureProfile main;
	private AzureProfile scoped;
	private AzureProfile remote;

	@BeforeEach
	void setUp(@TempDir Path dir) throws Exception {
		azure = new FakeAzure();
		other = new FakeAzure();
		var store = new AzureProfileStore(dir.resolve("profiles.json"));
		AzureClients.useStore(store);

		main = profile("main-id", "Main", azure, "");
		scoped = profile("scoped-id", "Scoped", azure, "assets");
		scoped.setPrefix("web");
		remote = profile("remote-id", "Remote", other, "");
		store.upsert(main);
		store.upsert(scoped);
		store.upsert(remote);

		plugin = new AzureFilePanelPlugin();
		plugin.preinit(null);
		plugin.init();
	}

	private static AzureProfile profile(String id, String name, FakeAzure server, String container) {
		var profile = new AzureProfile();
		profile.setId(id);
		profile.setName(name);
		profile.setAuthMode(AzureProfile.AuthMode.ACCOUNT_KEY);
		profile.setAccountName("testaccount");
		profile.setEndpoint(server.endpoint());
		profile.setContainer(container);
		SecretCache.put(id, ACCOUNT_KEY);
		return profile;
	}

	@AfterEach
	void tearDown() {
		plugin.unload();
		azure.close();
		other.close();
		AzureClients.useStore(AzureProfileStore.defaultStore());
	}

	private Recording run(String id, Map<String, Object> args, boolean approve) {
		var callback = new Recording();
		callback.approve = approve;
		plugin.act(null, id, List.of(), null, new HashMap<>(args), callback);
		return callback;
	}

	private Map<String, Object> ok(String id, Map<String, Object> args) {
		Recording callback = run(id, args, false);
		assertNull(callback.error, () -> id + " failed: " + callback.error);
		assertTrue(callback.completed);
		assertNotNull(callback.result);
		return callback.result;
	}

	private String error(String id, Map<String, Object> args) {
		Recording callback = run(id, args, false);
		assertNotNull(callback.error, () -> id + " should fail, but returned " + callback.result);
		assertFalse(callback.completed);
		return callback.error;
	}

	@SuppressWarnings("unchecked")
	private static <T> T get(Map<String, Object> map, String key) {
		return (T) map.get(key);
	}

	private static List<Object> keys(Map<String, Object> listing) {
		List<Map<String, Object>> entries = get(listing, "entries");
		return entries.stream().map(entry -> entry.get("key")).toList();
	}

	// ------------------------------------------------------------------
	// actions.json
	// ------------------------------------------------------------------

	@Test
	void actionsJsonDeclaresExactlyTheHandledActions() throws Exception {
		String json = plugin.getActionsJson();
		assertNotNull(json, "actions.json should be found next to the plugin class");
		JsonNode root = new ObjectMapper().readTree(json);
		var ids = new HashSet<String>();
		for (JsonNode action : root.get("actions")) {
			String id = action.get("id").asString();
			ids.add(id);
			String doc = action.get("doc").asString();
			assertNotNull(AzureFilePanelPlugin.class.getResource(doc), id + ": missing doc " + doc);
			String expected = id.equals(AzureActions.WRITE) || id.equals(AzureActions.COPY) ? "write" : "read";
			assertEquals(expected, action.get("class").asString(), id);
		}
		assertEquals(AzureActions.IDS, ids);
	}

	// ------------------------------------------------------------------
	// Profiles and containers
	// ------------------------------------------------------------------

	@Test
	void listsProfilesWithoutCredentials() {
		Map<String, Object> result = ok(AzureActions.PROFILES_LIST, Map.of());
		List<Map<String, Object>> profiles = get(result, "profiles");
		assertEquals(List.of("Main", "Remote", "Scoped"), profiles.stream().map(p -> p.get("name")).toList());
		Map<String, Object> scopedEntry = profiles.get(2);
		assertEquals("assets", scopedEntry.get("container"));
		assertEquals("web/", scopedEntry.get("prefix"));
		assertEquals("account-key", scopedEntry.get("auth"));
		assertEquals("testaccount", scopedEntry.get("account"));
		assertFalse(profiles.toString().contains(ACCOUNT_KEY), "no keys in the result");
	}

	@Test
	void listsContainers() {
		azure.container("assets").container("logs");
		Map<String, Object> result = ok(AzureActions.CONTAINERS_LIST, Map.of("profile", "main"));
		List<Map<String, Object>> containers = get(result, "containers");
		assertEquals(List.of("assets", "logs"), containers.stream().map(b -> b.get("name")).toList());
	}

	@Test
	void unknownProfileNamesTheSavedOnes() {
		String error = error(AzureActions.CONTAINERS_LIST, Map.of("profile", "nope"));
		assertTrue(error.contains("Main") && error.contains("Scoped"), error);
	}

	@Test
	void containerIsRequiredForAProfileNotTiedToOne() {
		String error = error(AzureActions.LIST, Map.of("profile", "Main"));
		assertTrue(error.contains("azure.containers.list"), error);
	}

	// ------------------------------------------------------------------
	// azure.list
	// ------------------------------------------------------------------

	@Test
	void listsFoldersAndObjects() {
		azure.put("logs", "a.txt", "a").put("logs", "web/1.log", "1").put("logs", "web/2026/2.log", "2");
		Map<String, Object> root = ok(AzureActions.LIST, Map.of("profile", "Main", "container", "logs"));
		assertEquals(List.of("a.txt", "web/"), keys(root));

		Map<String, Object> web = ok(AzureActions.LIST, Map.of("profile", "Main", "container", "logs", "prefix", "web/"));
		assertEquals(List.of("web/1.log", "web/2026/"), keys(web));
		List<Map<String, Object>> entries = get(web, "entries");
		assertEquals("blob", entries.get(0).get("type"));
		assertEquals(1L, entries.get(0).get("size"));
		assertEquals("folder", entries.get(1).get("type"));

		Map<String, Object> all = ok(AzureActions.LIST,
				Map.of("profile", "Main", "container", "logs", "prefix", "web/", "recursive", true));
		assertEquals(List.of("web/1.log", "web/2026/2.log"), keys(all));
	}

	@Test
	void pagesThroughContinuationTokens() {
		azure.put("logs", "a", "1").put("logs", "b", "2").put("logs", "c", "3");
		Map<String, Object> first = ok(AzureActions.LIST, Map.of("profile", "Main", "container", "logs", "limit", 2));
		assertEquals(List.of("a", "b"), keys(first));
		assertEquals(true, first.get("truncated"));

		Map<String, Object> second = ok(AzureActions.LIST, Map.of("profile", "Main", "container", "logs", "limit", 2,
				"continuationToken", first.get("nextContinuationToken")));
		assertEquals(List.of("c"), keys(second));
		assertEquals(false, second.get("truncated"));
		assertNull(second.get("nextContinuationToken"));
	}

	@Test
	void aContainerScopedProfileDefaultsToItsContainerAndPrefix() {
		azure.put("assets", "web/logo.png", "png").put("assets", "other/x", "x");
		Map<String, Object> result = ok(AzureActions.LIST, Map.of("profile", "Scoped"));
		assertEquals("assets", result.get("container"));
		assertEquals("web/", result.get("prefix"));
		assertEquals(List.of("web/logo.png"), keys(result));
	}

	// ------------------------------------------------------------------
	// azure.head / azure.read
	// ------------------------------------------------------------------

	@Test
	void headReportsSize() {
		azure.put("logs", "a.txt", "hello");
		Map<String, Object> result = ok(AzureActions.HEAD, Map.of("profile", "Main", "container", "logs", "key", "/a.txt"));
		assertEquals("a.txt", result.get("key"));
		assertEquals(5L, result.get("size"));
	}

	@Test
	void missingObjectSuggestsListing() {
		azure.container("logs");
		String error = error(AzureActions.HEAD, Map.of("profile", "Main", "container", "logs", "key", "nope.txt"));
		assertTrue(error.contains("azure.list"), error);
	}

	@Test
	void readsTextBinaryAndTruncates() {
		azure.put("logs", "a.txt", "hello world").put("logs", "b.bin", new byte[] { 0, 1, 2, (byte) 0xff });
		Map<String, Object> text = ok(AzureActions.READ, Map.of("profile", "Main", "container", "logs", "key", "a.txt"));
		assertEquals("utf-8", text.get("encoding"));
		assertEquals("hello world", text.get("content"));
		assertEquals(false, text.get("truncated"));

		Map<String, Object> binary = ok(AzureActions.READ, Map.of("profile", "Main", "container", "logs", "key", "b.bin"));
		assertEquals("base64", binary.get("encoding"));
		assertEquals(Base64.getEncoder().encodeToString(new byte[] { 0, 1, 2, (byte) 0xff }), binary.get("content"));

		Map<String, Object> cut = ok(AzureActions.READ,
				Map.of("profile", "Main", "container", "logs", "key", "a.txt", "maxBytes", 5));
		assertEquals("hello", cut.get("content"));
		assertEquals(true, cut.get("truncated"));
		assertEquals(11L, cut.get("size"));
	}

	// ------------------------------------------------------------------
	// azure.write
	// ------------------------------------------------------------------

	@Test
	void writesANewObjectWithoutAsking() {
		azure.container("cfg");
		Recording callback = run(AzureActions.WRITE,
				Map.of("profile", "Main", "container", "cfg", "key", "flags.json", "content", "{}"), false);
		assertNull(callback.error, callback.error);
		assertTrue(callback.confirmTitles.isEmpty());
		assertEquals(true, callback.result.get("created"));
		assertEquals("{}", azure.text("cfg", "flags.json"));
	}

	@Test
	void overwritingAsksWithADiff() {
		azure.put("cfg", "flags.json", "beta=false\n");
		Recording approved = run(AzureActions.WRITE,
				Map.of("profile", "Main", "container", "cfg", "key", "flags.json", "content", "beta=true\n"), true);
		assertNull(approved.error, approved.error);
		assertEquals(1, approved.confirmTitles.size());
		String diff = approved.confirmDiffs.get(0);
		assertTrue(diff.contains("-beta=false") && diff.contains("+beta=true"), diff);
		assertEquals(false, approved.result.get("created"));
		assertEquals("beta=true\n", azure.text("cfg", "flags.json"));
	}

	@Test
	void declinedOverwriteWritesNothing() {
		azure.put("cfg", "flags.json", "beta=false\n");
		Recording declined = run(AzureActions.WRITE,
				Map.of("profile", "Main", "container", "cfg", "key", "flags.json", "content", "beta=true\n"), false);
		assertNotNull(declined.error);
		assertTrue(declined.error.contains("not approved"), declined.error);
		assertEquals("beta=false\n", azure.text("cfg", "flags.json"));
		assertTrue(azure.uploads.isEmpty());
	}

	@Test
	void writingTheSameContentChangesNothing() {
		azure.put("cfg", "flags.json", "same");
		Recording callback = run(AzureActions.WRITE,
				Map.of("profile", "Main", "container", "cfg", "key", "flags.json", "content", "same"), false);
		assertNull(callback.error, callback.error);
		assertEquals(true, callback.result.get("unchanged"));
		assertTrue(callback.confirmTitles.isEmpty());
		assertTrue(azure.uploads.isEmpty());
	}

	@Test
	void writesBase64Content() {
		azure.container("cfg");
		ok(AzureActions.WRITE, Map.of("profile", "Main", "container", "cfg", "key", "b.bin", "content",
				Base64.getEncoder().encodeToString("bytes".getBytes()), "encoding", "base64"));
		assertEquals("bytes", azure.text("cfg", "b.bin"));
	}

	// ------------------------------------------------------------------
	// azure.copy
	// ------------------------------------------------------------------

	@Test
	void copiesServerSideWithinAProfile() {
		azure.put("logs", "a.txt", "hello").container("backup");
		Map<String, Object> result = ok(AzureActions.COPY, Map.of("fromProfile", "Main", "fromContainer", "logs",
				"fromKey", "a.txt", "toContainer", "backup", "toKey", "2026/a.txt"));
		assertEquals(true, result.get("serverSide"));
		assertEquals(List.of("/logs/a.txt"), azure.copies);
		assertEquals("hello", azure.text("backup", "2026/a.txt"));
	}

	@Test
	void copiesBetweenProfilesThroughThisMachine() {
		azure.put("logs", "a.txt", "hello");
		other.container("archive");
		Map<String, Object> result = ok(AzureActions.COPY, Map.of("fromProfile", "Main", "fromContainer", "logs",
				"fromKey", "a.txt", "toProfile", "Remote", "toContainer", "archive", "toKey", "a.txt"));
		assertEquals(false, result.get("serverSide"));
		assertEquals(5L, result.get("bytes"));
		assertEquals("hello", other.text("archive", "a.txt"));
	}

	@Test
	void copyNeverReplacesSilently() {
		azure.put("logs", "a.txt", "new").put("logs", "b.txt", "old");
		String error = error(AzureActions.COPY,
				Map.of("fromProfile", "Main", "fromContainer", "logs", "fromKey", "a.txt", "toKey", "b.txt"));
		assertTrue(error.contains("overwrite: true"), error);
		assertEquals("old", azure.text("logs", "b.txt"));

		Recording declined = run(AzureActions.COPY, Map.of("fromProfile", "Main", "fromContainer", "logs", "fromKey", "a.txt",
				"toKey", "b.txt", "overwrite", true), false);
		assertNotNull(declined.error);
		assertEquals("old", azure.text("logs", "b.txt"));

		Recording approved = run(AzureActions.COPY, Map.of("fromProfile", "Main", "fromContainer", "logs", "fromKey", "a.txt",
				"toKey", "b.txt", "overwrite", true), true);
		assertNull(approved.error, approved.error);
		assertEquals(true, approved.result.get("replaced"));
		assertEquals("new", azure.text("logs", "b.txt"));
	}

	@Test
	void copyRefusesFoldersAndItself() {
		azure.put("logs", "a.txt", "x");
		String folder = error(AzureActions.COPY,
				Map.of("fromProfile", "Main", "fromContainer", "logs", "fromKey", "web/", "toKey", "x/"));
		assertTrue(folder.contains("recursive"), folder);
		String self = error(AzureActions.COPY,
				Map.of("fromProfile", "Main", "fromContainer", "logs", "fromKey", "a.txt", "toKey", "a.txt"));
		assertTrue(self.contains("onto itself"), self);
	}
}
