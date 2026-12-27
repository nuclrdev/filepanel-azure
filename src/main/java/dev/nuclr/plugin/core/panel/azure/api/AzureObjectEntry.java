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

/**
 * One immediate child of a container path: either a blob or a folder.
 *
 * <p>Blob Storage has no directories unless the account has a hierarchical namespace. A listing with
 * a {@code /} delimiter reports the blobs directly under a prefix and one "blob prefix" for
 * everything deeper, and it is those prefixes the panel renders as folders. The marker blobs tools
 * write to keep an empty folder alive are folded into the same folder entry rather than shown as
 * empty files; see {@link AzureXml#parseListBlobs}.
 *
 * @param name         the display name: the last path segment, with a trailing {@code /} for folders
 * @param key          the full blob name; for a folder, the prefix it stands for, ending in {@code /}
 * @param folder       whether this entry is navigable
 * @param size         the blob size in bytes, or {@code -1} for a folder
 * @param lastModified the blob's last-modified timestamp in epoch milliseconds, or {@code -1} when unknown
 * @param accessTier   the access tier ({@code Hot}, {@code Cool}, {@code Archive}, ...), or {@code null}
 *                     for a folder or when the endpoint does not report one
 * @param etag         the entity tag, quotes stripped, or {@code null} for a folder
 */
public record AzureObjectEntry(
		String name,
		String key,
		boolean folder,
		long size,
		long lastModified,
		String accessTier,
		String etag) {

	/**
	 * Build a folder entry for a prefix.
	 *
	 * @param prefix the full prefix, ending in {@code /}
	 * @return the folder entry
	 */
	public static AzureObjectEntry folder(String prefix) {
		return new AzureObjectEntry(lastSegment(prefix) + "/", prefix, true, -1, -1, null, null);
	}

	/**
	 * Build a blob entry.
	 *
	 * @param key          the full blob name
	 * @param size         the size in bytes
	 * @param lastModified the last-modified timestamp in epoch milliseconds, or {@code -1}
	 * @param accessTier   the access tier
	 * @param etag         the entity tag
	 * @return the object entry
	 */
	public static AzureObjectEntry object(String key, long size, long lastModified, String accessTier, String etag) {
		return new AzureObjectEntry(lastSegment(key), key, false, size, lastModified, accessTier, etag);
	}

	/**
	 * The last path segment of a key, ignoring a trailing slash.
	 *
	 * @param key the blob name or prefix
	 * @return the final segment, empty when the key is
	 */
	public static String lastSegment(String key) {
		if (key == null || key.isEmpty()) {
			return "";
		}
		String trimmed = key.endsWith("/") ? key.substring(0, key.length() - 1) : key;
		int slash = trimmed.lastIndexOf('/');
		return slash < 0 ? trimmed : trimmed.substring(slash + 1);
	}
}
