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
package dev.nuclr.plugin.core.panel.azure;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.nuclr.plugin.core.panel.azure.api.AzureObjectEntry;

/**
 * Covers the resource model: the key arithmetic that turns a flat namespace into navigable folders,
 * and the invariants the panel's routing depends on.
 */
class AzureResourceTest {

	private static final String PROFILE = "profile-1";

	@Test
	@DisplayName("Every Azure row is path-less, which is what routes it back to this plugin")
	void resourcesArePathLess() {

		// A row with a local path would be claimed by the filesystem plugin, and activating an
		// object would open a temporary file instead of navigating here.
		assertNull(AzureResource.root().getPath());
		assertNull(AzureResource.profileRef(PROFILE).getPath());
		assertNull(AzureResource.containerRef(PROFILE, "my-container").getPath());
		assertNull(AzureResource.objectDir(PROFILE, "my-container", "a/", "a/").getPath());
		assertNull(AzureResource.object(PROFILE, "my-container",
				AzureObjectEntry.object("a/b.txt", 1, -1, "Hot", null)).getPath());

		assertTrue(AzureResource.isAzureResource(AzureResource.root()));
		assertTrue(AzureResource.isAzureResource(AzureResource.containerRef(PROFILE, "my-container")));
	}

	@Test
	@DisplayName("Each kind is recognised as itself and not as the others")
	void kindsAreDistinct() {

		assertTrue(AzureResource.isRoot(AzureResource.root()));
		assertTrue(AzureResource.isProfile(AzureResource.profileRef(PROFILE)));
		assertTrue(AzureResource.isContainer(AzureResource.containerRef(PROFILE, "b")));
		assertTrue(AzureResource.isObjectDir(AzureResource.objectDir(PROFILE, "b", "a/", "a/")));
		assertTrue(AzureResource.isLoadMore(AzureResource.loadMore(PROFILE, "b", "a/", "token")));

		assertFalse(AzureResource.isObject(AzureResource.containerRef(PROFILE, "b")));
		assertFalse(AzureResource.isContainer(AzureResource.objectDir(PROFILE, "b", "a/", "a/")));
	}

	@Test
	@DisplayName("A container and a folder both count as inside a container")
	void insideContainerCoversBothLevels() {

		assertTrue(AzureResource.isInsideContainer(AzureResource.containerRef(PROFILE, "b")));
		assertTrue(AzureResource.isInsideContainer(AzureResource.objectDir(PROFILE, "b", "a/", "a/")));
		assertFalse(AzureResource.isInsideContainer(AzureResource.root()));
		assertFalse(AzureResource.isInsideContainer(AzureResource.profileRef(PROFILE)));
	}

	@Test
	@DisplayName("An object row carries its key, size and timestamp")
	void objectRowCarriesItsMetadata() {

		long modified = 1_772_000_000_000L;
		var resource = AzureResource.object(PROFILE, "my-container",
				AzureObjectEntry.object("reports/q1.pdf", 2048, modified, "Archive", "etag"));

		assertEquals("q1.pdf", resource.getName());
		assertEquals("reports/q1.pdf", AzureResource.objectKey(resource));
		assertEquals("my-container", AzureResource.containerName(resource));
		assertEquals(PROFILE, AzureResource.profileId(resource));
		assertEquals("az://my-container/reports/q1.pdf", resource.getFullPath());
		assertEquals(2048, resource.getLength());
		assertEquals("Archive", resource.getMetadata().get("Access tier"));
		assertFalse(resource.isFolder());
	}

	@Test
	@DisplayName("A blob with no reported access tier shows a dash")
	void missingAccessTierDefaults() {

		var resource = AzureResource.object(PROFILE, "b", AzureObjectEntry.object("a.txt", 1, -1, null, null));

		assertEquals("-", resource.getMetadata().get("Access tier"));
	}

	@Test
	@DisplayName("Going up from a folder lands on its parent prefix")
	void parentOfAFolderIsItsPrefix() {

		var parent = AzureResource.objectParent(PROFILE, "b", "logs/2026/03/");

		assertTrue(AzureResource.isObjectDir(parent));
		assertEquals("logs/2026/", AzureResource.objectPrefix(parent));
		assertEquals("..", parent.getName());
	}

	@Test
	@DisplayName("Going up from a container root lands on the container list, not on an empty prefix")
	void parentOfAContainerRootIsTheProfile() {

		var parent = AzureResource.objectParent(PROFILE, "b", "");

		assertTrue(AzureResource.isProfile(parent));
		assertEquals("..", parent.getName());
		assertEquals(PROFILE, AzureResource.profileId(parent));
	}

	@Test
	@DisplayName("Prefix arithmetic walks up one level at a time")
	void parentPrefix() {
		assertEquals("a/b/", AzureResource.parentPrefix("a/b/c/"));
		assertEquals("", AzureResource.parentPrefix("a/"));
		assertEquals("", AzureResource.parentPrefix(""));
		assertEquals("a/", AzureResource.parentPrefix("a/b"));
	}

	@Test
	@DisplayName("A key reduces to the prefix that contains it")
	void keyPrefix() {
		assertEquals("a/b/", AzureResource.keyPrefix("a/b/c.txt"));
		assertEquals("", AzureResource.keyPrefix("root.txt"));
		assertEquals("", AzureResource.keyPrefix(null));
	}

	@Test
	@DisplayName("A folder is labelled by its own segment, and a container root by the container")
	void folderLabels() {
		assertEquals("my-container", AzureResource.folderLabel("my-container", ""));
		assertEquals("2026/", AzureResource.folderLabel("my-container", "logs/2026/"));
	}

	@Test
	@DisplayName("Sizes are formatted in human units")
	void sizeFormatting() {
		assertEquals("-", AzureResource.formatSize(-1));
		assertEquals("0 B", AzureResource.formatSize(0));
		assertEquals("512 B", AzureResource.formatSize(512));
		assertEquals("1.0 KB", AzureResource.formatSize(1024));
		assertEquals("1.5 MB", AzureResource.formatSize(1024 * 1024 * 3 / 2));
		assertEquals("2.0 GB", AzureResource.formatSize(2L * 1024 * 1024 * 1024));
	}

	@Test
	@DisplayName("A missing timestamp is shown as a dash rather than 1970")
	void missingTimestampIsADash() {
		assertEquals("-", AzureResource.formatTimestamp(-1));
		assertEquals("-", AzureResource.formatTimestamp(0));
		assertFalse(AzureResource.formatTimestamp(1_772_000_000_000L).equals("-"));
	}

	@Test
	@DisplayName("Two rows for the same object are equal, and rows for different ones are not")
	void identityFollowsTheKey() {

		var first = AzureResource.object(PROFILE, "b", AzureObjectEntry.object("a.txt", 1, -1, null, null));
		var same = AzureResource.object(PROFILE, "b", AzureObjectEntry.object("a.txt", 999, 12345, "Archive", "x"));
		var other = AzureResource.object(PROFILE, "b", AzureObjectEntry.object("z.txt", 1, -1, null, null));

		assertEquals(first, same, "identity is the object, not the metadata a listing happened to report");
		assertFalse(first.equals(other));
	}

	@Test
	@DisplayName("The same key in two profiles is two different rows")
	void profilesDoNotCollide() {

		var one = AzureResource.object("profile-a", "b", AzureObjectEntry.object("a.txt", 1, -1, null, null));
		var two = AzureResource.object("profile-b", "b", AzureObjectEntry.object("a.txt", 1, -1, null, null));

		assertFalse(one.equals(two));
	}

	@Test
	@DisplayName("A load-more row remembers where to resume")
	void loadMoreCarriesItsToken() {

		var row = AzureResource.loadMore(PROFILE, "b", "logs/", "token-abc");

		assertEquals("token-abc", AzureResource.continuation(row));
		assertEquals("logs/", AzureResource.objectPrefix(row));
		assertTrue(row.isFolder(), "it has to be navigable for Enter to fetch the next page");
	}

	@Test
	@DisplayName("Search results carry their hits and the folder to return to")
	void searchResultsCarryTheirContext() {

		var origin = AzureResource.objectDir(PROFILE, "b", "logs/", "logs/");
		var hit = AzureResource.object(PROFILE, "b", AzureObjectEntry.object("logs/a.txt", 1, -1, null, null));
		var results = AzureResource.searchResults(java.util.List.of(hit), "Find: *.txt", origin);

		assertTrue(AzureResource.isSearchResults(results));
		assertEquals(1, AzureResource.searchHits(results).size());
		assertEquals("Find: *.txt", AzureResource.searchTitle(results));
		assertEquals(origin, AzureResource.searchOrigin(results));
	}
}
