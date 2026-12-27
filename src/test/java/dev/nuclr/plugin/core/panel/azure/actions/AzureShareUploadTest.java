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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.nuclr.plugin.core.panel.azure.AzureClients;
import dev.nuclr.plugin.core.panel.azure.auth.AzureProfile;
import dev.nuclr.plugin.core.panel.azure.auth.SecretCache;
import dev.nuclr.plugin.core.panel.azure.share.AzureShare;

/** Sharing to Azure end to end against the fake server: uploads, then SAS links to each file. */
class AzureShareUploadTest {

	private final FakeAzure azure = new FakeAzure();

	AzureShareUploadTest() throws Exception {
	}

	@AfterEach
	void close() {
		azure.close();
	}

	@Test
	void uploadsEveryFileAndLinksToIt(@TempDir Path dir) throws Exception {
		azure.container("shares");
		var profile = new AzureProfile();
		profile.setId("share-id");
		profile.setAuthMode(AzureProfile.AuthMode.ACCOUNT_KEY);
		profile.setAccountName("testaccount");
		profile.setEndpoint(azure.endpoint());
		SecretCache.put("share-id",
				"Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==");
		Path a = Files.writeString(dir.resolve("a.txt"), "hello");
		Path b = Files.writeString(dir.resolve("b.txt"), "world!");
		var items = List.of(new AzureShare.Item("a.txt", 5, () -> Files.newInputStream(a)),
				new AzureShare.Item("b.txt", 6, () -> Files.newInputStream(b)));

		var result = AzureShare.share(AzureClients.get(profile), "shares", "shared/x/", items, Duration.ofDays(1),
				(name, done, total) -> {
				}, () -> false);

		assertTrue(result.isOk(), () -> String.valueOf(result));
		assertEquals(List.of("shares/shared/x/a.txt", "shares/shared/x/b.txt"), azure.uploads);
		var shared = result.orNull();
		assertEquals(2, shared.links().size());
		String link = shared.links().get(0).uri().toString();
		assertTrue(link.startsWith(azure.endpoint() + "/shares/shared/x/a.txt?"), link);
		assertTrue(link.contains("sp=r") && link.contains("sr=b"), "a read-only link to that one blob: " + link);
		assertTrue(link.contains("sig="), link);
		assertFalse(link.contains("Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1"), "the key signs the link and stays out of it");
	}
}
