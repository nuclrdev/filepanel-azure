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
package dev.nuclr.plugin.core.panel.azure.share;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.nuclr.plugin.core.panel.azure.Messages;
import dev.nuclr.plugin.core.panel.azure.auth.AzureProfile;
import dev.nuclr.platform.plugin.NuclrResource;

class AzureShareTest {

	@TempDir
	Path dir;

	@BeforeAll
	static void english() {
		Messages.use(Locale.ENGLISH);
	}

	static final class Res extends NuclrResource {
		private static final long serialVersionUID = 1L;

		Res(Path path, String name, boolean folder) {
			super(path);
			setName(name);
			setFolder(folder);
		}

		@Override
		public java.io.InputStream openInputStream(java.nio.file.OpenOption... options) {
			throw new UnsupportedOperationException();
		}
	}

	@Test
	void withoutAConnectionAzureCannotBePicked() {
		var answer = AzureShare.describe(List.of(new Res(null, "a.txt", false)), 0);
		assertEquals("Add an Azure connection first: Alt+F1 > Azure.", answer.get(AzureShare.UNAVAILABLE_KEY));
	}

	@Test
	void foldersAreLeftOutAndFoldersAloneCannotGo() {
		var mixed = AzureShare.describe(List.of(new Res(null, "a.txt", false), new Res(null, "dir", true)), 1);
		assertEquals("Left out: 1 folder", mixed.get(AzureShare.WARNING_KEY));
		assertFalse(mixed.containsKey(AzureShare.UNAVAILABLE_KEY));
		var folders = AzureShare.describe(List.of(new Res(null, "dir", true)), 1);
		assertTrue(folders.containsKey(AzureShare.UNAVAILABLE_KEY));
	}

	@Test
	void itemsAreFilesWithNamesThatAreOneKeySegmentAndUnique() throws Exception {
		Path a = Files.writeString(dir.resolve("a.txt"), "hello");
		var items = AzureShare.items(List.of(new Res(a, "a.txt", false), new Res(a, "a.txt", false),
				new Res(null, "x/y.txt", false), new Res(dir, "dir", true)));
		assertEquals(List.of("a.txt", "a (2).txt", "x_y.txt"), items.stream().map(AzureShare.Item::name).toList());
		assertEquals(5, items.get(0).size());
		assertEquals(-1, items.get(2).size(), "a pathless resource with length 0 is not known to be empty");
	}

	@Test
	void eachShareGetsAFolderOfItsOwnUnderTheProfilePrefix() {
		var profile = new AzureProfile();
		profile.setPrefix("team");
		String folder = AzureShare.folder(profile, Instant.parse("2026-12-23T10:00:00Z"));
		assertTrue(folder.matches("team/shared/2026-12-23-[a-z2-9]{6}/"), folder);
		assertEquals("a/b/", AzureShare.normaliseFolder(" /a/b "));
		assertEquals("", AzureShare.normaliseFolder("/"));
	}
}
