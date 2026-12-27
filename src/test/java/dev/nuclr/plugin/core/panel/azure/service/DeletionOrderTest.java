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
package dev.nuclr.plugin.core.panel.azure.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Covers the order a tree is deleted in. On an account with real directories a folder cannot go
 * while anything is left inside it, so blobs go first and folders from the deepest up.
 */
class DeletionOrderTest {

	@Test
	@DisplayName("Blobs keep their order and go before every folder")
	void blobsFirst() {
		assertEquals(List.of("a/1.txt", "z.txt", "a/b/2.txt", "a/b/", "a/"),
				AzureWalk.deletionOrder(List.of("a/", "a/1.txt", "a/b/", "z.txt", "a/b/2.txt")));
	}

	@Test
	@DisplayName("Folders go deepest first")
	void deepestFolderFirst() {
		assertEquals(List.of("a/b/c/", "a/x/", "a/b/", "a/"),
				AzureWalk.deletionOrder(List.of("a/", "a/b/", "a/b/c/", "a/x/")));
	}

	@Test
	@DisplayName("Nothing to delete is nothing to order")
	void empty() {
		assertEquals(List.of(), AzureWalk.deletionOrder(List.of()));
	}
}
