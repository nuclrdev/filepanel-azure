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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.nuclr.plugin.core.panel.azure.AzureError;
import dev.nuclr.plugin.core.panel.azure.actions.FakeAzure;
import dev.nuclr.plugin.core.panel.azure.auth.AzureCredentials;
import dev.nuclr.plugin.core.panel.azure.auth.AzureProfile;
import dev.nuclr.plugin.core.panel.azure.auth.CredentialsResolver;
import dev.nuclr.plugin.core.panel.azure.auth.SecretCache;

/**
 * Covers the client against an in-memory Blob Storage: what each operation sends, how folders are
 * made, found and removed, and how failures are told apart.
 */
class AzureClientTest {

	/** The storage emulator's published development key. */
	private static final String KEY =
			"Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";

	private static final String SAS = "sv=2021-08-06&sr=c&sp=rwdl&se=2030-01-01T00:00:00Z&sig=abc%2Bdef%3D";

	private FakeAzure azure;

	@BeforeEach
	void start() throws Exception {
		azure = new FakeAzure();
		azure.container("docs");
	}

	@AfterEach
	void stop() {
		azure.close();
		SecretCache.clear();
		CredentialsResolver.clear();
	}

	private AzureClient client() {
		return client(AzureProfile.AuthMode.ACCOUNT_KEY, KEY);
	}

	private AzureClient client(AzureProfile.AuthMode mode, String secret) {
		AzureProfile profile = new AzureProfile();
		profile.setId("azure-client-test-" + mode);
		profile.setAuthMode(mode);
		profile.setAccountName("testaccount");
		profile.setEndpoint(azure.endpoint());
		SecretCache.put(profile.getId(), secret);
		CredentialsResolver.clear();
		return new AzureClient(profile, new CredentialsResolver());
	}

	private static <T> T ok(AzureResult<T> result) {
		assertTrue(result.isOk(), () -> "failed: " + result.errorOrNull());
		return result.orNull();
	}

	// ---- pure decisions ---------------------------------------------------------------------

	@Test
	@DisplayName("An ordinary large upload uses the default block size")
	void defaultBlockSize() {
		assertEquals(AzureClient.BLOCK_BYTES, AzureClient.blockSizeFor(100L * 1024 * 1024));
		assertEquals(AzureClient.BLOCK_BYTES, AzureClient.blockSizeFor(10L * 1024 * 1024 * 1024));
		assertEquals(AzureClient.BLOCK_BYTES, AzureClient.blockSizeFor(-1));
	}

	@Test
	@DisplayName("A very large upload grows its blocks to stay within the 50,000-block limit")
	void blockSizeGrowsForHugeUploads() {
		long fiveTerabytes = 5L * 1024 * 1024 * 1024 * 1024;
		long blockSize = AzureClient.blockSizeFor(fiveTerabytes);
		assertTrue(blockSize > AzureClient.BLOCK_BYTES);
		assertTrue(fiveTerabytes / blockSize < 50_000);
	}

	@Test
	@DisplayName("Content types are guessed from the name's extension")
	void contentTypeFromExtension() {
		assertEquals("text/plain; charset=utf-8", AzureClient.contentType("notes/readme.txt"));
		assertEquals("application/json", AzureClient.contentType("data.json"));
		assertEquals("image/png", AzureClient.contentType("img/LOGO.PNG"));
		assertEquals("application/octet-stream", AzureClient.contentType("no-extension"));
		assertEquals("application/octet-stream", AzureClient.contentType(null));
	}

	@Test
	@DisplayName("Results carry a value or an error, never both")
	void results() {

		AzureResult<String> ok = AzureResult.ok("value");
		assertTrue(ok.isOk());
		assertEquals("value", ok.orNull());
		assertNull(ok.errorOrNull());
		assertThrows(IllegalStateException.class, ok::propagate);

		AzureResult<String> failed = AzureResult.err(new AzureError.NoSuchKey("a.txt"));
		assertFalse(failed.isOk());
		assertNull(failed.orNull());
		AzureResult<Integer> propagated = failed.propagate();
		assertInstanceOf(AzureError.NoSuchKey.class, propagated.errorOrNull());

		assertTrue(AzureResult.err(new AzureError.Cancelled()).isCancelled());
		assertFalse(AzureResult.err(new AzureError.AccessDenied("nope")).isCancelled());
	}

	@Test
	@DisplayName("Every error describes itself in terms a user can act on")
	void errorsDescribeThemselves() {
		assertTrue(new AzureError.NoSuchContainer("gone").describe().contains("gone"));
		assertTrue(new AzureError.NoSuchKey("a.txt").describe().contains("a.txt"));
		assertTrue(new AzureError.Network("connection reset").describe().contains("connection reset"));
		assertTrue(new AzureError.RequestFailed(500, "InternalError", "oops").describe().contains("500"));
		assertTrue(new AzureError.CredentialsUnavailable("no keys").describe().contains("no keys"));
		assertFalse(new AzureError.NotAuthorized("bad signature").describe().isBlank());
		assertFalse(new AzureError.AccessDenied(null).describe().isBlank());
	}

	@Test
	@DisplayName("Credentials know when they have gone stale")
	void credentialExpiry() {
		assertTrue(AzureCredentials.sharedKey("a", KEY).isUsable());
		assertTrue(AzureCredentials.bearer("a", "tok", Instant.now().plusSeconds(3600)).isUsable());
		assertFalse(AzureCredentials.bearer("a", "tok", Instant.now().minusSeconds(1)).isUsable());
		// Inside the refresh margin counts as stale, so a request cannot go out with a token that
		// dies while it is in flight.
		assertFalse(AzureCredentials.bearer("a", "tok", Instant.now().plusSeconds(30)).isUsable());
		assertFalse(AzureCredentials.sharedKey("a", "").isUsable());
	}

	@Test
	@DisplayName("Storage error codes become errors a user can act on")
	void classifiesErrors() {

		var key = AzureCredentials.Kind.SHARED_KEY;
		assertInstanceOf(AzureError.NotAuthorized.class,
				AzureClient.classify(403, "AuthenticationFailed", "bad signature", "c", "k", key));
		assertInstanceOf(AzureError.NoSuchContainer.class,
				AzureClient.classify(404, "ContainerNotFound", "", "c", "k", key));
		assertInstanceOf(AzureError.NoSuchKey.class, AzureClient.classify(404, "BlobNotFound", "", "c", "k", key));
		assertInstanceOf(AzureError.NoSuchKey.class, AzureClient.classify(404, null, null, "c", "k", key));
		assertInstanceOf(AzureError.NoSuchContainer.class, AzureClient.classify(404, null, null, "c", null, key));
		assertInstanceOf(AzureError.AccessDenied.class, AzureClient.classify(403, null, null, "c", "k", key));
		assertInstanceOf(AzureError.NotAuthorized.class, AzureClient.classify(401, null, null, "c", "k", key));

		assertInstanceOf(AzureError.NotAuthorized.class, AzureClient.classify(403, "AuthorizationFailure",
				"Server failed to authenticate the request. Make sure the value of the Authorization header is formed"
						+ " correctly including the signature.", "c", "k", key), "a wrong key, as the emulator words it");
		assertInstanceOf(AzureError.AccessDenied.class, AzureClient.classify(403, "AuthorizationFailure",
				"This request is not authorized to perform this operation.", "c", "k", key), "a firewall rule");

		AzureError throttled = AzureClient.classify(503, "ServerBusy", "slow down", "c", "k", key);
		assertEquals(new AzureError.RequestFailed(503, "ServerBusy", "slow down"), throttled);
	}

	@Test
	@DisplayName("The two refusals an enterprise tenant produces explain themselves")
	void explainsEnterpriseRefusals() {

		// Signed in, but with no data role: the most common first failure with Entra.
		AzureError noRole = AzureClient.classify(403, "AuthorizationPermissionMismatch", "service text", "c", "k",
				AzureCredentials.Kind.BEARER);
		assertTrue(((AzureError.AccessDenied) noRole).detail().contains("Storage Blob Data Reader"));

		// The account has shared-key access switched off.
		AzureError noKeys = AzureClient.classify(403, "KeyBasedAuthenticationNotPermitted", "service text", "c", "k",
				AzureCredentials.Kind.SHARED_KEY);
		assertTrue(((AzureError.AccessDenied) noKeys).detail().contains("Entra"));
	}

	// ---- against the fake service -----------------------------------------------------------

	@Test
	@DisplayName("Requests are signed with the account key and dated")
	void signsRequests() {

		azure.container("logs");

		List<AzureContainerEntry> containers = ok(client().listContainers());

		assertEquals(List.of("docs", "logs"), containers.stream().map(AzureContainerEntry::name).toList());
		assertEquals(FakeAzure.MODIFIED.toEpochMilli(), containers.get(0).modified());
		assertEquals(List.of("GET /?comp=list"), azure.requests);
		assertTrue(azure.authorizations.get(0).startsWith("SharedKey testaccount:"), azure.authorizations.get(0));
	}

	@Test
	@DisplayName("A SAS profile sends its token and no Authorization header")
	void sasRequests() {

		azure.put("docs", "a.txt", "hello");

		AzureObjectEntry entry = ok(client(AzureProfile.AuthMode.SAS_TOKEN, SAS).headObject("docs", "a.txt"));

		assertEquals(5, entry.size());
		assertEquals(List.of("HEAD /docs/a.txt?" + SAS), azure.requests);
		assertEquals(List.of(""), azure.authorizations);
	}

	@Test
	@DisplayName("A listing folds markers, prefixes and placeholders into folders")
	void listsFolders() {

		azure.put("docs", "a.txt", "a").put("docs", "web/1.log", "1").folder("docs", "web").folder("docs", "empty")
				.put("docs", "old/", "");

		AzureXml.ListPage page = ok(client().listObjects("docs", "", null));

		assertEquals(List.of("a.txt", "empty/", "old/", "web/"),
				page.entries().stream().map(AzureObjectEntry::key).toList());
		assertEquals(List.of(false, true, true, true), page.entries().stream().map(AzureObjectEntry::folder).toList());
		assertEquals("Hot", page.entries().get(0).accessTier());
		assertTrue(azure.requests.get(0).contains("include=metadata"), azure.requests.get(0));
	}

	@Test
	@DisplayName("A listing pages by marker")
	void pagesListings() {

		azure.put("docs", "a", "1").put("docs", "b", "2").put("docs", "c", "3");
		AzureClient client = client();

		AzureXml.ListPage first = ok(client.listObjects("docs", "", null, "/", 2));
		assertEquals(2, first.entries().size());
		assertTrue(first.hasMore());

		AzureXml.ListPage second = ok(client.listObjects("docs", "", first.nextContinuationToken(), "/", 2));
		assertEquals(List.of("c"), second.entries().stream().map(AzureObjectEntry::key).toList());
		assertFalse(second.hasMore());
	}

	@Test
	@DisplayName("Properties tell a folder marker from a file")
	void headTellsFoldersFromFiles() {

		azure.put("docs", "a.txt", "hello").folder("docs", "reports");
		AzureClient client = client();

		AzureObjectEntry file = ok(client.headObject("docs", "a.txt"));
		assertFalse(file.folder());
		assertEquals(5, file.size());
		assertEquals(FakeAzure.MODIFIED.toEpochMilli(), file.lastModified());
		assertEquals("0x8DCetag", file.etag());

		AzureObjectEntry folder = ok(client.headObject("docs", "reports"));
		assertTrue(folder.folder());
		assertEquals("reports/", folder.key());
	}

	@Test
	@DisplayName("A missing blob and a missing container are told apart")
	void missingThings() {
		AzureClient client = client();
		assertEquals(new AzureError.NoSuchKey("nope.txt"), client.headObject("docs", "nope.txt").errorOrNull());
		assertEquals(new AzureError.NoSuchContainer("nowhere"), client.listObjects("nowhere", "", null).errorOrNull());
		assertInstanceOf(AzureError.NoSuchKey.class, client.openObject("docs", "nope.txt").errorOrNull());
	}

	@Test
	@DisplayName("An empty file uploads as an empty blob rather than failing")
	void uploadsAZeroLengthBlob() {

		Long sent = ok(client().upload("docs", "empty.txt", () -> new ByteArrayInputStream(new byte[0]), 0, null, null));

		assertEquals(0L, sent);
		assertEquals("", azure.text("docs", "empty.txt"));
		assertEquals(List.of("PUT /docs/empty.txt"), azure.requests);
	}

	@Test
	@DisplayName("A file with content goes up in one request, and reports its progress")
	void uploadsInOneRequest() {

		byte[] content = "hello".getBytes(StandardCharsets.UTF_8);
		var progress = new ArrayList<Long>();

		Long sent = ok(client().upload("docs", "a b/hello.txt", () -> new ByteArrayInputStream(content),
				content.length, (done, total) -> progress.add(done), null));

		assertEquals(5L, sent);
		assertEquals("hello", azure.text("docs", "a b/hello.txt"));
		assertEquals(List.of("docs/a b/hello.txt"), azure.uploads);
		assertFalse(progress.isEmpty());
		assertEquals(5L, progress.get(progress.size() - 1));
	}

	@Test
	@DisplayName("Content of unknown length goes up as blocks, then is committed")
	void uploadsBlocks() {

		byte[] content = "streamed content".getBytes(StandardCharsets.UTF_8);

		Long sent = ok(client().upload("docs", "stream.bin", () -> new ByteArrayInputStream(content), -1, null, null));

		assertEquals((long) content.length, sent);
		assertEquals("streamed content", azure.text("docs", "stream.bin"));
		assertEquals(List.of("PUT /docs/stream.bin?blockid=MDAwMDAwMDA%3D&comp=block",
				"PUT /docs/stream.bin?comp=blocklist"), azure.requests);
	}

	@Test
	@DisplayName("A source that ends before its declared size is an error, never a truncated blob")
	void truncatedBlockUpload() {

		long declared = 1024L * 1024 * 1024;
		azure.put("docs", "big.bin", "the earlier, complete version");

		AzureResult<Long> result = client().upload("docs", "big.bin",
				() -> new ByteArrayInputStream("short".getBytes(StandardCharsets.UTF_8)), declared, null, null);

		assertFalse(result.isOk(), "five bytes are not a gigabyte");
		assertInstanceOf(AzureError.Network.class, result.errorOrNull());
		assertEquals("the earlier, complete version", azure.text("docs", "big.bin"));
		assertTrue(azure.requests.stream().noneMatch(request -> request.contains("comp=blocklist")),
				"nothing was committed: " + azure.requests);
	}

	@Test
	@DisplayName("A source that ends at once, of unknown length, is an empty blob")
	void emptyStreamOfUnknownLength() {
		assertEquals(0L, ok(client().upload("docs", "empty.bin", () -> new ByteArrayInputStream(new byte[0]), -1,
				null, null)));
		assertEquals("", azure.text("docs", "empty.bin"));
	}

	@Test
	@DisplayName("A cancelled upload stops and says so")
	void cancelledUpload() {
		AzureResult<Long> result = client().upload("docs", "stream.bin",
				() -> new ByteArrayInputStream(new byte[10]), -1, null, () -> true);
		assertTrue(result.isCancelled());
		assertFalse(azure.has("docs", "stream.bin"));
	}

	@Test
	@DisplayName("A download lands in the file, byte for byte")
	void downloads(@TempDir Path dir) throws Exception {

		azure.put("docs", "a.txt", "hello world");
		Path target = dir.resolve("a.txt");

		Long bytes = ok(client().downloadToFile("docs", "a.txt", target, null, null));

		assertEquals(11L, bytes);
		assertEquals("hello world", Files.readString(target));
		try (var stream = ok(client().openObject("docs", "a.txt"))) {
			assertEquals("hello world", new String(stream.readAllBytes(), StandardCharsets.UTF_8));
		}
	}

	@Test
	@DisplayName("A copy names its source by URL and never moves the bytes through here")
	void copiesServerSide() {

		azure.put("docs", "a b.txt", "hello").container("backup");

		ok(client().copyObject("docs", "a b.txt", "backup", "2026/a b.txt"));

		assertEquals("hello", azure.text("backup", "2026/a b.txt"));
		assertEquals(List.of("/docs/a b.txt"), azure.copies);
		assertTrue(azure.uploads.isEmpty());
	}

	@Test
	@DisplayName("Copying a blob that is gone names the source, not the destination")
	void copyOfAMissingBlob() {
		assertEquals(new AzureError.NoSuchKey("gone.txt"),
				client().copyObject("docs", "gone.txt", "docs", "copy.txt").errorOrNull());
	}

	@Test
	@DisplayName("Copying a folder makes the folder at the destination")
	void copyingAFolderCreatesIt() {

		ok(client().copyObject("docs", "reports/", "docs", "archive/reports/"));

		assertTrue(azure.folderMarkers.contains("docs/archive/reports"));
		assertTrue(azure.copies.isEmpty());
	}

	@Test
	@DisplayName("A new folder is an empty blob marked as one, named without the slash")
	void createsAFolderMarker() {

		AzureClient client = client();
		ok(client.createFolder("docs", "reports/"));

		assertEquals("", azure.text("docs", "reports"));
		assertTrue(azure.folderMarkers.contains("docs/reports"));
		assertFalse(azure.has("docs", "reports/"));

		ok(client.createFolder("docs", "reports/"));
		assertTrue(azure.folderMarkers.contains("docs/reports"), "making it twice is not an error");
	}

	@Test
	@DisplayName("A folder is never created over a file of the same name")
	void folderDoesNotReplaceAFile() {

		azure.put("docs", "reports", "I am a file");

		AzureResult<Void> result = client().createFolder("docs", "reports/");

		assertFalse(result.isOk());
		assertEquals(409, ((AzureError.RequestFailed) result.errorOrNull()).status());
		assertEquals("I am a file", azure.text("docs", "reports"));
	}

	@Test
	@DisplayName("Deleting a folder removes its marker and its placeholder, and spares a file of that name")
	void deletesFolders() {

		azure.folder("docs", "marked").put("docs", "placeholder/", "").put("docs", "file", "keep me");
		AzureClient client = client();

		ok(client.deleteObject("docs", "marked/"));
		ok(client.deleteObject("docs", "placeholder/"));
		ok(client.deleteObject("docs", "file/"));
		ok(client.deleteObject("docs", "never-existed/"));

		assertFalse(azure.has("docs", "marked"));
		assertFalse(azure.has("docs", "placeholder/"));
		assertEquals("keep me", azure.text("docs", "file"));
	}

	@Test
	@DisplayName("A batch delete removes blobs first, then folders from the deepest up")
	void deletesInBatches() {

		azure.put("docs", "a/1.txt", "1").put("docs", "a/b/2.txt", "2").folder("docs", "a").folder("docs", "a/b")
				.put("docs", "keep.txt", "k");

		ok(client().deleteObjects("docs", List.of("a/", "a/b/", "a/1.txt", "a/b/2.txt", "already-gone.txt")));

		assertEquals(List.of("keep.txt"), List.copyOf(azure.containers.get("docs").keySet()));
		List<String> deletes = azure.requests.stream().filter(request -> request.startsWith("DELETE ")).toList();
		assertTrue(deletes.indexOf("DELETE /docs/a/b") < deletes.indexOf("DELETE /docs/a"), deletes.toString());
		assertTrue(deletes.indexOf("DELETE /docs/a/1.txt") < deletes.indexOf("DELETE /docs/a/b"), deletes.toString());
	}

	@Test
	@DisplayName("A batch larger than the limit is refused whole")
	void refusesOversizedBatches() {
		var keys = new ArrayList<String>();
		for (int i = 0; i <= AzureClient.DELETE_BATCH_SIZE; i++) {
			keys.add("k" + i);
		}
		assertFalse(client().deleteObjects("docs", keys).isOk());
		assertTrue(azure.requests.isEmpty());
		assertTrue(client().deleteObjects("docs", List.of()).isOk());
	}

	@Test
	@DisplayName("A share link from an account key is a read-only SAS on the blob's own address")
	void sharesWithAnAccountKey() {

		AzureClient.SasLink link = ok(client().sasLink("docs", "a b.txt", Duration.ofHours(1)));

		String url = link.uri().toString();
		assertTrue(url.startsWith(azure.endpoint() + "/docs/a%20b.txt?sv=2021-08-06&st="), url);
		assertTrue(url.contains("&sr=b&sp=r&sig="), url);
		assertFalse(url.contains("spr=https"), "the endpoint is plain http, so the link must not demand https");
		assertTrue(link.expires().isAfter(Instant.now().plusSeconds(3500)));
		assertTrue(azure.requests.isEmpty(), "signing with the key needs no request");
	}

	@Test
	@DisplayName("A SAS profile cannot issue links, and says what can")
	void sasProfilesCannotShare() {
		AzureResult<AzureClient.SasLink> result =
				client(AzureProfile.AuthMode.SAS_TOKEN, SAS).sasLink("docs", "a.txt", Duration.ofHours(1));
		assertInstanceOf(AzureError.CredentialsUnavailable.class, result.errorOrNull());
		assertNotNull(result.errorOrNull().describe());
	}

	@Test
	@DisplayName("A secret that could never work fails before any request, and is not kept")
	void unusableSecret() {

		AzureClient client = client(AzureProfile.AuthMode.ACCOUNT_KEY, "definitely not base64!");

		AzureResult<List<AzureContainerEntry>> result = client.listContainers();

		assertInstanceOf(AzureError.CredentialsUnavailable.class, result.errorOrNull());
		assertTrue(azure.requests.isEmpty());
		assertNull(SecretCache.secret("azure-client-test-ACCOUNT_KEY"));
	}
}
