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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import dev.nuclr.plugin.core.panel.azure.AzureError;
import dev.nuclr.plugin.core.panel.azure.auth.AzureProfile;
import dev.nuclr.plugin.core.panel.azure.auth.CredentialsResolver;
import dev.nuclr.plugin.core.panel.azure.auth.SecretCache;

/**
 * The client against Azurite, Microsoft's storage emulator, which checks signatures the way the
 * service does. Skipped unless an emulator is named:
 *
 * <pre>
 * docker run -d -p 127.0.0.1:10000:10000 mcr.microsoft.com/azure-storage/azurite azurite-blob --blobHost 0.0.0.0
 * mvn test -Dazurite.endpoint=http://127.0.0.1:10000/devstoreaccount1
 * </pre>
 */
@EnabledIfSystemProperty(named = "azurite.endpoint", matches = ".+")
class AzuriteLiveTest {

	private static final String ACCOUNT = "devstoreaccount1";

	/** The emulator's published development key. */
	private static final String KEY =
			"Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";

	private static final HttpClient HTTP = HttpClient.newHttpClient();

	private final String endpoint = System.getProperty("azurite.endpoint");
	private final String container = "nuclr-test-" + Long.toString(System.nanoTime(), 36);

	@BeforeEach
	void createContainer() throws Exception {
		assertEquals(201, containerRequest("PUT"));
	}

	@AfterEach
	void deleteContainer() throws Exception {
		containerRequest("DELETE");
		SecretCache.clear();
		CredentialsResolver.clear();
	}

	/** Create or delete the test container: the plugin itself never does either. */
	private int containerRequest(String method) throws Exception {
		URI uri = URI.create(endpoint + "/" + container + "?restype=container");
		var headers = new LinkedHashMap<String, String>();
		headers.put("x-ms-date", DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
				.withZone(ZoneOffset.UTC).format(Instant.now()));
		headers.put("x-ms-version", AzureClient.API_VERSION);
		String authorization = SharedKey.authorization(ACCOUNT, KEY, method, uri.getRawPath(),
				Map.of("restype", "container"), headers, 0);
		HttpRequest.Builder request = HttpRequest.newBuilder(uri)
				.method(method, HttpRequest.BodyPublishers.noBody())
				.header("Authorization", authorization);
		headers.forEach(request::header);
		return HTTP.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
	}

	private AzureClient client(AzureProfile.AuthMode mode, String secret) {
		AzureProfile profile = new AzureProfile();
		profile.setId("azurite-" + mode + "-" + secret.hashCode());
		profile.setAuthMode(mode);
		profile.setAccountName(ACCOUNT);
		profile.setEndpoint(endpoint);
		SecretCache.put(profile.getId(), secret);
		return new AzureClient(profile, new CredentialsResolver());
	}

	private AzureClient client() {
		return client(AzureProfile.AuthMode.ACCOUNT_KEY, KEY);
	}

	private static <T> T ok(AzureResult<T> result) {
		assertTrue(result.isOk(), () -> "failed: " + result.errorOrNull());
		return result.orNull();
	}

	private List<String> keys(String prefix) {
		// Sorted: the emulator lists folders before blobs, the service in name order.
		return ok(client().listObjects(container, prefix, null)).entries().stream().map(AzureObjectEntry::key)
				.sorted().toList();
	}

	@Test
	@DisplayName("The emulator accepts the Shared Key signature on every kind of request")
	void fullRoundTrip(@TempDir Path dir) throws Exception {

		AzureClient client = client();

		assertTrue(ok(client.listContainers()).stream().anyMatch(entry -> entry.name().equals(container)));
		assertEquals(List.of(), keys(""));

		// Names that exercise the encoding of the path and of the signed resource.
		String name = "reports 2026/Q4 r\u00e9sum\u00e9 (final)+v2 #1.txt";
		byte[] small = "hello, blob".getBytes(StandardCharsets.UTF_8);
		ok(client.upload(container, name, () -> new ByteArrayInputStream(small), small.length, null, null));
		ok(client.upload(container, "empty.bin", () -> new ByteArrayInputStream(new byte[0]), 0, null, null));

		// Unknown length takes the block path: three blocks, then the commit.
		byte[] large = new byte[(int) (AzureClient.BLOCK_BYTES * 2 + 12345)];
		new Random(42).nextBytes(large);
		assertEquals((long) large.length,
				ok(client.upload(container, "big/data.bin", () -> new ByteArrayInputStream(large), -1, null, null)));

		ok(client.createFolder(container, "empty folder/"));
		ok(client.createFolder(container, "empty folder/"));

		assertEquals(List.of("big/", "empty folder/", "empty.bin", "reports 2026/"), keys(""));
		assertEquals(List.of(name), keys("reports 2026/"));

		AzureObjectEntry head = ok(client.headObject(container, name));
		assertEquals(small.length, head.size());
		assertTrue(head.lastModified() > 0);
		assertTrue(ok(client.headObject(container, "empty folder")).folder());
		assertEquals(new AzureError.NoSuchKey("nope"), client.headObject(container, "nope").errorOrNull());
		assertEquals(new AzureError.NoSuchContainer("nuclr-no-such-container"),
				client.listObjects("nuclr-no-such-container", "", null).errorOrNull());

		Path downloaded = dir.resolve("big.bin");
		assertEquals((long) large.length, ok(client.downloadToFile(container, "big/data.bin", downloaded, null, null)));
		assertArrayEquals(large, Files.readAllBytes(downloaded));

		ok(client.copyObject(container, name, container, "copies/" + name));
		try (var stream = ok(client.openObject(container, "copies/" + name))) {
			assertArrayEquals(small, stream.readAllBytes());
		}
		assertInstanceOf(AzureError.NoSuchKey.class,
				client.copyObject(container, "nope", container, "copy-of-nope").errorOrNull());

		// Paging: two entries a page.
		AzureXml.ListPage first = ok(client.listObjects(container, "", null, "/", 2));
		assertEquals(2, first.entries().size());
		assertTrue(first.hasMore());
		AzureXml.ListPage second = ok(client.listObjects(container, "", first.nextContinuationToken(), "/", 2));
		assertFalse(second.entries().isEmpty());

		ok(client.deleteObjects(container, List.of("empty folder/", name, "copies/" + name, "big/data.bin",
				"empty.bin", "never-there.txt")));
		assertEquals(List.of(), keys(""));
	}

	@Test
	@DisplayName("A share link opens without credentials, and a changed one is refused")
	void shareLink() throws Exception {

		AzureClient client = client();
		byte[] content = "shared".getBytes(StandardCharsets.UTF_8);
		String name = "shared docs/a b.txt";
		ok(client.upload(container, name, () -> new ByteArrayInputStream(content), content.length, null, null));

		AzureClient.SasLink link = ok(client.sasLink(container, name, Duration.ofMinutes(10)));

		HttpResponse<byte[]> opened = HTTP.send(HttpRequest.newBuilder(link.uri()).GET().build(),
				HttpResponse.BodyHandlers.ofByteArray());
		assertEquals(200, opened.statusCode(), () -> new String(opened.body(), StandardCharsets.UTF_8));
		assertArrayEquals(content, opened.body());

		// The same signature on another blob must not work.
		URI other = URI.create(link.uri().toString().replace("a%20b.txt", "other.txt"));
		assertEquals(403, HTTP.send(HttpRequest.newBuilder(other).GET().build(),
				HttpResponse.BodyHandlers.discarding()).statusCode());

		// The link's token, used as a SAS profile's secret, reads that blob and nothing else.
		AzureClient sas = client(AzureProfile.AuthMode.SAS_TOKEN, link.uri().getRawQuery());
		assertEquals(content.length, ok(sas.headObject(container, name)).size());
		assertFalse(sas.listObjects(container, "", null).isOk());
		assertFalse(sas.upload(container, name, () -> new ByteArrayInputStream(content), content.length, null, null)
				.isOk(), "a read-only token cannot write");
	}

	@Test
	@DisplayName("A wrong key is rejected, forgotten and asked for again")
	void wrongKey() {

		AzureClient client = client(AzureProfile.AuthMode.ACCOUNT_KEY, "d3Jvbmcga2V5IHdyb25nIGtleSB3cm9uZyBrZXk=");

		AzureError error = client.listObjects(container, "", null).errorOrNull();

		// The rejection drops the key and asks again; with no one to ask, that is where it ends.
		assertInstanceOf(AzureError.CredentialsUnavailable.class, error, String.valueOf(error));
		assertNull(SecretCache.secret(client.profile().getId()), "a rejected key is not offered again");
	}
}
