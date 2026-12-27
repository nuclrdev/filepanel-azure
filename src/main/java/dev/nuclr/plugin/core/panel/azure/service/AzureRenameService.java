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

import static dev.nuclr.plugin.core.panel.azure.Messages.tr;

import java.util.ArrayList;
import java.util.List;

import dev.nuclr.platform.plugin.NuclrPluginCallback;
import dev.nuclr.platform.plugin.NuclrResource;
import dev.nuclr.plugin.core.panel.azure.AzureClients;
import dev.nuclr.plugin.core.panel.azure.AzureResource;
import dev.nuclr.plugin.core.panel.azure.api.AzureClient;
import dev.nuclr.plugin.core.panel.azure.api.AzureObjectEntry;
import dev.nuclr.plugin.core.panel.azure.api.AzureResult;
import dev.nuclr.plugin.core.panel.azure.ui.Dialogs;
import dev.nuclr.plugin.core.panel.azure.ui.ProgressDialog;
import lombok.extern.slf4j.Slf4j;

/**
 * F6 rename, when both panels show the same folder - the in-place rename a two-pane manager offers
 * instead of a move to nowhere.
 *
 * <p>Azure cannot rename anything. A rename is a copy to the new key followed by a delete of the old
 * one, which has two consequences worth being honest about: renaming a folder means copying every
 * object beneath it, so a large prefix takes real time; and because the copy happens server-side,
 * that time is spent inside the service rather than on the user's connection.
 *
 * <p>The delete only runs once the copy has succeeded, so an interrupted rename leaves the original
 * intact rather than losing it between the two halves.
 */
@Slf4j
public final class AzureRenameService {

	/** Create the service. */
	public AzureRenameService() {
	}

	/**
	 * Prompt for a new name and rename the focused object or folder in place.
	 *
	 * @param focusedResource the row under the cursor
	 * @return {@code true} when something was renamed, so the caller can refresh
	 */
	public boolean rename(NuclrResource focusedResource) {

		if (focusedResource == null || "..".equals(focusedResource.getName())
				|| !(AzureResource.isObject(focusedResource) || AzureResource.isObjectDir(focusedResource))) {
			Dialogs.info(tr("common.rename"), tr("rename.select"));
			return false;
		}

		AzureClient client = AzureClients.byProfileId(AzureResource.profileId(focusedResource));
		if (client == null) {
			Dialogs.error(tr("common.rename"), tr("common.connection.gone"));
			return false;
		}

		boolean isFolder = AzureResource.isObjectDir(focusedResource);
		String currentName = isFolder ? stripSlash(focusedResource.getName()) : focusedResource.getName();

		String entered = Dialogs.prompt(tr("common.rename"), tr("rename.prompt"), currentName);
		if (entered == null) {
			return false;
		}
		String newName = entered.trim();
		if (newName.isBlank() || newName.equals(currentName)) {
			return false;
		}
		if (AzureMakeFolderService.isInvalidName(newName)) {
			Dialogs.error(tr("common.rename"), tr("rename.separators"));
			return false;
		}

		String container = AzureResource.containerName(focusedResource);
		boolean[] renamed = {false};

		if (isFolder) {
			String sourcePrefix = AzureResource.objectPrefix(focusedResource);
			String destinationPrefix = AzureResource.parentPrefix(sourcePrefix) + newName + '/';
			ProgressDialog.run(tr("common.rename"), callback ->
					renamed[0] = renameFolder(client, container, sourcePrefix, destinationPrefix, callback));
		} else {
			String sourceKey = AzureResource.objectKey(focusedResource);
			String destinationKey = AzureResource.keyPrefix(sourceKey) + newName;
			ProgressDialog.run(tr("common.rename"), callback ->
					renamed[0] = renameObject(client, container, sourceKey, destinationKey, callback));
		}

		return renamed[0];
	}

	/** Copy one key to its new name, then remove the old one. */
	private boolean renameObject(AzureClient client, String container, String sourceKey, String destinationKey,
			NuclrPluginCallback callback) {

		callback.onStart(tr("rename.progress", AzureObjectEntry.lastSegment(sourceKey)));

		AzureResult<Void> copied = client.copyObject(container, sourceKey, container, destinationKey);
		if (!copied.isOk()) {
			Dialogs.error(tr("common.rename"), tr("rename.object.failed", copied.errorOrNull().display()));
			return false;
		}

		AzureResult<Void> deleted = client.deleteObject(container, sourceKey);
		if (!deleted.isOk()) {
			// The new key exists, so nothing was lost - but both names are now present, and the
			// user needs to know rather than discover a duplicate later.
			Dialogs.error(tr("common.rename"), tr("rename.object.not.removed", deleted.errorOrNull().display()));
			return true;
		}

		log.info("Renamed az://{}/{} to {}", container, sourceKey, destinationKey);
		return true;
	}

	/** Copy every key under a prefix to the new prefix, then remove the originals. */
	private boolean renameFolder(AzureClient client, String container, String sourcePrefix, String destinationPrefix,
			NuclrPluginCallback callback) {

		callback.onStart(tr("rename.listing", sourcePrefix));
		AzureResult<List<AzureObjectEntry>> contents = AzureWalk.collect(client, container, sourcePrefix, callback::isCancelled);
		if (contents.isCancelled()) {
			return false;
		}
		if (!contents.isOk()) {
			Dialogs.error(tr("common.rename"), tr("rename.list.failed", contents.errorOrNull().display()));
			return false;
		}

		List<AzureObjectEntry> entries = contents.orNull();
		var copiedKeys = new ArrayList<String>(entries.size());

		if (entries.isEmpty()) {
			// An empty folder is nothing but its marker: without this the rename would only delete it.
			AzureResult<Void> created = client.createFolder(container, destinationPrefix);
			if (!created.isOk()) {
				Dialogs.error(tr("common.rename"), tr("rename.folder.failed", destinationPrefix,
						created.errorOrNull().display()));
				return false;
			}
		}

		for (int i = 0; i < entries.size(); i++) {

			if (callback.isCancelled()) {
				// The copies made so far stay: removing them could destroy an object that was
				// already at the destination. The user sees both prefixes and can decide.
				Dialogs.info(tr("common.rename"), tr("rename.cancelled", "az://" + container + '/' + destinationPrefix));
				return true;
			}

			AzureObjectEntry entry = entries.get(i);
			String relative = AzureWalk.relativeKey(entry.key(), sourcePrefix);
			callback.onStart(tr("rename.progress", relative));
			callback.onProgress(i, entries.size());

			AzureResult<Void> copied = client.copyObject(container, entry.key(), container, destinationPrefix + relative);
			if (!copied.isOk()) {
				Dialogs.error(tr("common.rename"), tr("rename.folder.failed", relative, copied.errorOrNull().display()));
				return false;
			}
			copiedKeys.add(entry.key());
		}

		callback.onStart(tr("rename.removing"));
		// The prefix's own placeholder goes too, or the emptied folder stays visible.
		copiedKeys.add(sourcePrefix);
		List<String> ordered = AzureWalk.deletionOrder(copiedKeys);

		for (int start = 0; start < ordered.size(); start += AzureClient.DELETE_BATCH_SIZE) {
			List<String> batch = ordered.subList(start,
					Math.min(start + AzureClient.DELETE_BATCH_SIZE, ordered.size()));
			AzureResult<Void> deleted = client.deleteObjects(container, batch);
			if (!deleted.isOk()) {
				Dialogs.error(tr("common.rename"), tr("rename.folder.not.removed", deleted.errorOrNull().display()));
				return true;
			}
		}

		callback.onProgress(entries.size(), entries.size());
		log.info("Renamed az://{}/{} to {} ({} object(s))", container, sourcePrefix, destinationPrefix, entries.size());
		return true;
	}

	private static String stripSlash(String name) {
		return name != null && name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
	}
}
