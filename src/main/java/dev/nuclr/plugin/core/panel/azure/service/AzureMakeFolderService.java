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

import java.util.Set;

import dev.nuclr.plugin.core.panel.azure.api.AzureClient;
import dev.nuclr.plugin.core.panel.azure.api.AzureResult;
import dev.nuclr.plugin.core.panel.azure.ui.Dialogs;
import lombok.extern.slf4j.Slf4j;

/**
 * F7 make folder.
 *
 * <p>Blob Storage has no folders unless the account has a hierarchical namespace, so this writes
 * what Azure's own tools write: an empty blob marked {@code hdi_isfolder}. This panel and those tools
 * read it as a folder, and it is what lets a new folder be visible and navigable before anything
 * has been put in it. On an account with a hierarchical namespace it is a real directory.
 *
 * <p>The name rules match the local file panel's - no separators, no {@code .} or {@code ..}, and
 * nothing that already exists in the listing - so the same typing habits carry across panels.
 */
@Slf4j
public final class AzureMakeFolderService {

	/** Create the service. */
	public AzureMakeFolderService() {
	}

	/**
	 * Prompt for a name and create the folder under a prefix.
	 *
	 * @param client        the client to create through
	 * @param container        the container
	 * @param prefix        the prefix the folder is created in
	 * @param existingNames the names already shown in this listing, for the duplicate check
	 * @return the new folder's name, or {@code null} when nothing was created
	 */
	public String makeFolder(AzureClient client, String container, String prefix, Set<String> existingNames) {

		String entered = Dialogs.prompt(tr("folder.make.title"), tr("folder.name.prompt"), null);
		if (entered == null) {
			return null; // cancelled
		}

		String folderName = entered.trim();
		if (folderName.isBlank()) {
			return null;
		}
		if (isInvalidName(folderName)) {
			Dialogs.error(tr("folder.make.title"), tr("folder.name.separators"));
			return null;
		}
		if (existingNames != null
				&& (existingNames.contains(folderName) || existingNames.contains(folderName + "/"))) {
			Dialogs.error(tr("folder.make.title"), tr("folder.name.exists"));
			return null;
		}

		String folderKey = prefix + folderName + "/";
		AzureResult<Void> result = client.createFolder(container, folderKey);
		if (!result.isOk()) {
			log.warn("Could not create az://{}/{}: {}", container, folderKey, result.errorOrNull().describe());
			Dialogs.error(tr("folder.make.title"), tr("folder.failed", result.errorOrNull().display()));
			return null;
		}

		log.info("Created az://{}/{}", container, folderKey);
		return folderName;
	}

	/**
	 * Whether a name is unusable as a single folder segment.
	 *
	 * @param folderName the proposed name
	 * @return {@code true} when it must be rejected
	 */
	static boolean isInvalidName(String folderName) {
		return folderName.equals(".")
				|| folderName.equals("..")
				|| folderName.indexOf('/') >= 0
				|| folderName.indexOf('\\') >= 0
				|| folderName.indexOf('\0') >= 0;
	}
}
