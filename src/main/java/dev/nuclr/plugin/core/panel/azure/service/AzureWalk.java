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

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import dev.nuclr.plugin.core.panel.azure.AzureError;
import dev.nuclr.plugin.core.panel.azure.api.AzureClient;
import dev.nuclr.plugin.core.panel.azure.api.AzureObjectEntry;
import dev.nuclr.plugin.core.panel.azure.api.AzureResult;
import dev.nuclr.plugin.core.panel.azure.api.AzureXml;

/**
 * Walks every object under a prefix, page by page.
 *
 * <p>Copying, moving, deleting and sizing a "folder" all mean the same thing in Azure: enumerating
 * every key that starts with a prefix. The listing is done without a delimiter, so one pass returns
 * the whole subtree flat rather than a folder at a time, and results are handed to a consumer as
 * each page arrives - a prefix holding a million keys walks in bounded memory, and a cancel takes
 * effect at the next page rather than after the last one.
 */
public final class AzureWalk {

	/** One page per request; the service maximum, and the fewest round trips. */
	private static final int PAGE_SIZE = 1000;

	private AzureWalk() {}

	/**
	 * Visit every object under a prefix, deepest paths included.
	 *
	 * <p>Folders - marker blobs and real directories, reported with a key ending in {@code /} - are
	 * visited too, because a caller deleting a folder has to remove them as well for the folder to
	 * actually disappear.
	 *
	 * @param client    the client to list through
	 * @param container    the container
	 * @param prefix    the prefix to walk under
	 * @param visitor   receives each object as it is discovered
	 * @param cancelled polled between pages, or {@code null}
	 * @return success, or the error that stopped the walk
	 */
	public static AzureResult<Void> walk(AzureClient client, String container, String prefix,
			Consumer<AzureObjectEntry> visitor, BooleanSupplier cancelled) {

		String continuation = null;
		do {
			if (cancelled != null && cancelled.getAsBoolean()) {
				return AzureResult.err(new AzureError.Cancelled());
			}

			AzureResult<AzureXml.ListPage> page =
					client.listObjects(container, prefix, continuation, null, PAGE_SIZE);
			if (!page.isOk()) {
				return page.propagate();
			}

			for (AzureObjectEntry entry : page.orNull().entries()) {
				visitor.accept(entry);
			}
			continuation = page.orNull().nextContinuationToken();

		} while (continuation != null && !continuation.isBlank());

		return AzureResult.ok(null);
	}

	/**
	 * Collect every object under a prefix into a list.
	 *
	 * <p>Convenient when the caller needs the whole set up front - to count it for a confirmation,
	 * or to batch it into delete requests - and the prefix is one a person is plausibly acting on
	 * by hand.
	 *
	 * @param client    the client to list through
	 * @param container    the container
	 * @param prefix    the prefix to walk under
	 * @param cancelled polled between pages, or {@code null}
	 * @return every object beneath the prefix, or the error that stopped the walk
	 */
	public static AzureResult<List<AzureObjectEntry>> collect(AzureClient client, String container, String prefix,
			BooleanSupplier cancelled) {

		var collected = new ArrayList<AzureObjectEntry>();
		AzureResult<Void> outcome = walk(client, container, prefix, collected::add, cancelled);
		return outcome.isOk() ? AzureResult.ok(List.copyOf(collected)) : outcome.propagate();
	}

	/**
	 * Put keys in the order they can be deleted in: blobs first, then folders, deepest first. On an
	 * account with real directories one cannot be removed while anything is left inside it, and a
	 * delete is sent in batches, so the order has to hold across the whole list.
	 *
	 * @param keys the keys to delete; folders end in {@code /}
	 * @return the same keys, reordered
	 */
	public static List<String> deletionOrder(List<String> keys) {
		var blobs = new ArrayList<String>();
		var folders = new ArrayList<String>();
		for (String key : keys) {
			(key.endsWith("/") ? folders : blobs).add(key);
		}
		folders.sort(java.util.Comparator.comparingInt(String::length).reversed()
				.thenComparing(java.util.Comparator.reverseOrder()));
		blobs.addAll(folders);
		return blobs;
	}

	/**
	 * The key of an object relative to the prefix it was found under: {@code logs/2026/a.txt} under
	 * {@code logs/} becomes {@code 2026/a.txt}.
	 *
	 * <p>This is what turns a flat key listing back into a directory tree at the destination.
	 *
	 * @param key    the full object key
	 * @param prefix the prefix it was listed under
	 * @return the key relative to the prefix
	 */
	public static String relativeKey(String key, String prefix) {
		if (prefix == null || prefix.isEmpty() || !key.startsWith(prefix)) {
			return key;
		}
		return key.substring(prefix.length());
	}
}
