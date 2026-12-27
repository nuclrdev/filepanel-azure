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

import static dev.nuclr.plugin.core.panel.azure.Messages.tr;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import dev.nuclr.platform.plugin.BaseNuclrPlugin;
import dev.nuclr.platform.plugin.FilePanelNuclrPlugin;
import dev.nuclr.platform.plugin.NuclrContextMenuItem;
import dev.nuclr.platform.plugin.NuclrMenuResource;
import dev.nuclr.platform.plugin.NuclrPluginCallback;
import dev.nuclr.platform.plugin.NuclrPluginContext;
import dev.nuclr.platform.plugin.NuclrResource;
import dev.nuclr.platform.plugin.QuickViewNuclrPlugin;
import dev.nuclr.plugin.core.panel.azure.actions.AzureActions;
import dev.nuclr.plugin.core.panel.azure.api.AzureContainerEntry;
import dev.nuclr.plugin.core.panel.azure.api.AzureClient;
import dev.nuclr.plugin.core.panel.azure.api.AzureObjectEntry;
import dev.nuclr.plugin.core.panel.azure.api.AzureResult;
import dev.nuclr.plugin.core.panel.azure.api.AzureXml;
import dev.nuclr.plugin.core.panel.azure.auth.AzureCli;
import dev.nuclr.plugin.core.panel.azure.auth.AzureProfile;
import dev.nuclr.plugin.core.panel.azure.auth.SecretCache;
import dev.nuclr.plugin.core.panel.azure.auth.SecretStore;
import dev.nuclr.plugin.core.panel.azure.transfer.AzureTransfer;
import dev.nuclr.plugin.core.panel.azure.find.AzureFindDialog;
import dev.nuclr.plugin.core.panel.azure.find.AzureFindRequest;
import dev.nuclr.plugin.core.panel.azure.find.AzureFindResultsWindow;
import dev.nuclr.plugin.core.panel.azure.find.AzureFindService;
import dev.nuclr.plugin.core.panel.azure.service.AzureCopyService;
import dev.nuclr.plugin.core.panel.azure.service.AzureDeleteService;
import dev.nuclr.plugin.core.panel.azure.service.AzureMakeFolderService;
import dev.nuclr.plugin.core.panel.azure.service.AzureRenameService;
import dev.nuclr.plugin.core.panel.azure.service.AzureWalk;
import dev.nuclr.plugin.core.panel.azure.service.Selections;
import dev.nuclr.plugin.core.panel.azure.ui.Dialogs;
import dev.nuclr.plugin.core.panel.azure.ui.ProfileDialog;
import lombok.extern.slf4j.Slf4j;

/**
 * The Azure file panel: browse and manage Azure Blob Storage from a commander pane.
 *
 * <p>Navigation has four levels. The {@code Azure} root lists the saved connection profiles; opening
 * one lists its containers (or goes straight into a container, for a profile scoped to one); a container
 * lists its blobs and folders; and a folder is just a name prefix, listed the same way. Every row
 * is a {@link AzureResource} with no local path, which keeps the local filesystem plugin from claiming
 * it and routes navigation back here.
 *
 * <p>One instance backs one pane, so each side keeps its own location, but the clients and
 * credentials live in the process-wide {@link AzureClients}. Opening the same profile
 * on both sides therefore authenticates once, and a copy between the two panes can be a server-side
 * copy rather than a round trip through this machine.
 *
 * <p>Listings are paged rather than loaded whole: a prefix holding more keys than one request
 * returns ends with a "Load more" row that fetches the next page. A container with a million objects
 * opens as quickly as one with ten.
 */
@Slf4j
public class AzureFilePanelPlugin implements FilePanelNuclrPlugin {

	/** The plugin id, matching the manifest. */
	public static final String PLUGIN_ID = "dev.nuclr.plugin.core.panel.azure";

	// The cross-plugin action protocol, mirroring filepanel-fs, filepanel-zip and filepanel-net.
	// The commander does not put these constants on the SDK classpath, so they are spelled out here.
	private static final String ACTION_PATH_OPENED = "filepanel.path.opened";
	private static final String ACTION_COPY = "filepanel.copy";
	private static final String ACTION_MOVE = "filepanel.move";
	private static final String ACTION_ACCEPT_COPY = "accept.copy";
	private static final String ACTION_ACCEPT_MOVE = "accept.move";
	private static final String ACTION_DELETE = "filepanel.delete";
	private static final String ACTION_DELETE_PERMANENT = "filepanel.deletePermanent";
	private static final String ACTION_MAKE_FOLDER = "filepanel.makeFolder";
	private static final String ACTION_VIEW = "filepanel.view";
	private static final String ACTION_FIND = "find";
	private static final String ACTION_REFRESH_PANEL = "refresh.panel";

	// Actions this plugin contributes itself.
	private static final String ACTION_PROFILE_NEW = "azure.profile.new";
	private static final String ACTION_PROFILE_EDIT = "azure.profile.edit";
	private static final String ACTION_PROFILE_REMOVE = "azure.profile.remove";
	private static final String ACTION_SIGN_IN = "azure.sign.in";
	private static final String ACTION_COPY_URL = "azure.copy.url";

	private final String uuid = UUID.randomUUID().toString();

	/** Commander's Configs - Export / Import of saved profiles; see AzureTransfer. */
	private final AzureTransfer transfer = new AzureTransfer(AzureClients::store, AzureClients::secrets);

	private NuclrPluginContext context;

	private boolean focused;

	/** Where this pane currently is: the root, a profile, a container, a folder, or search results. */
	private NuclrResource currentResource;

	/**
	 * The rows of the object listing shown right now, excluding {@code ..}. Kept so a make-folder can
	 * check for duplicates and an incoming copy can spot clashes without listing the prefix again.
	 */
	private final List<NuclrResource> currentRows = new ArrayList<>();

	/**
	 * The folders among {@link #currentRows}, by key. A folder's marker blob and the prefix it stands
	 * for can fall on either side of a page boundary, and must still be one row.
	 */
	private final java.util.Set<String> currentFolderKeys = new java.util.HashSet<>();

	// =========================================================================
	// Lifecycle
	// =========================================================================

	@Override
	public String uuid() {
		return uuid;
	}

	@Override
	public void preinit(NuclrPluginContext context) {
		if (context != null) {
			Messages.use(context.getLocale());
			// Remembered secrets live in the OS credential store; every instance gets the same view.
			SecretStore.useCredentialStore(context.getCredentialStore());
		}
		this.context = context;
		this.currentResource = AzureResource.root();
		log.info("Azure file panel plugin loaded");
	}

	@Override
	public void init() {
		// Profiles and credentials are resolved lazily, on the first navigation into one.
	}

	@Override
	public NuclrPluginContext getContext() {
		return context;
	}

	@Override
	public void unload() {
		context = null;
		currentRows.clear();
		AzureClients.clear();
		AzureTempFiles.cleanup();
		log.info("Azure file panel plugin unloaded");
	}

	@Override
	public void closeResource() {
		currentRows.clear();
	}

	@Override
	public boolean onFocusGained() {
		focused = true;
		return true;
	}

	@Override
	public void onFocusLost() {
		focused = false;
	}

	@Override
	public boolean isFocused() {
		return focused;
	}

	@Override
	public NuclrResource getCurrentResource() {
		return currentResource;
	}

	// =========================================================================
	// Drive selector and routing
	// =========================================================================

	@Override
	public MenuItemsHolder getPluginMenuItems() {

		var item = new MenuItem();
		item.setText("Azure");
		item.setUuid(AzureResource.ROOT_UUID);
		item.setPath(AzureResource.root());

		var holder = new MenuItemsHolder();
		holder.setTitle("Azure Blob Storage");
		holder.setMenuItems(List.of(item));
		return holder;
	}

	@Override
	public boolean supports(NuclrResource resource) {
		return AzureResource.isAzureResource(resource);
	}

	// =========================================================================
	// Listing
	// =========================================================================

	@Override
	public NuclrResourceData openResource(NuclrResource resourceToOpen, AtomicBoolean cancelled) {
		return openResource(resourceToOpen, cancelled, null);
	}

	@Override
	public NuclrResourceData openResource(NuclrResource resourceToOpen, AtomicBoolean cancelled, EntrySink sink) {

		if (resourceToOpen == null || !supports(resourceToOpen) || isCancelled(cancelled)) {
			return null;
		}

		// Anything but "load more" abandons the listing being paged through.
		if (!AzureResource.isLoadMore(resourceToOpen)) {
			currentRows.clear();
		}

		if (AzureResource.isSearchResults(resourceToOpen)) {
			this.currentResource = resourceToOpen;
			return listSearchResults(resourceToOpen, cancelled, sink);
		}

		if (AzureResource.isRoot(resourceToOpen)) {
			// Adopt a clean root: the incoming resource may be the ".." row, and the location bar
			// should not read "..".
			this.currentResource = AzureResource.root();
			return listProfiles(cancelled, sink);
		}

		if (AzureResource.isProfile(resourceToOpen)) {
			return openProfile(AzureResource.profileId(resourceToOpen), cancelled, sink);
		}

		if (AzureResource.isInsideContainer(resourceToOpen)) {
			String profileId = AzureResource.profileId(resourceToOpen);
			String container = AzureResource.containerName(resourceToOpen);
			String prefix = AzureResource.objectPrefix(resourceToOpen);
			this.currentResource = AzureResource.objectDir(profileId, container, prefix,
					AzureResource.folderLabel(container, prefix));
			return listObjects(profileId, container, prefix, null, cancelled, sink);
		}

		if (AzureResource.isLoadMore(resourceToOpen)) {
			String profileId = AzureResource.profileId(resourceToOpen);
			String container = AzureResource.containerName(resourceToOpen);
			String prefix = AzureResource.objectPrefix(resourceToOpen);
			this.currentResource = AzureResource.objectDir(profileId, container, prefix,
					AzureResource.folderLabel(container, prefix));
			return listObjects(profileId, container, prefix, AzureResource.continuation(resourceToOpen), cancelled, sink);
		}

		return null;
	}

	/** The root: every saved connection profile. */
	private NuclrResourceData listProfiles(AtomicBoolean cancelled, EntrySink sink) {

		var data = newData(AzureResource.PROFILE_COLUMNS, sink);

		List<AzureProfile> profiles = AzureClients.store().load();
		for (AzureProfile profile : profiles) {
			if (isCancelled(cancelled)) {
				break;
			}
			add(data, sink, AzureResource.profile(profile));
		}

		log.info("Azure profile listing: {} profile(s)", profiles.size());
		return data;
	}

	/**
	 * Open a profile: its containers, or straight into the container it is scoped to.
	 *
	 * <p>The container-scoped case is not a shortcut but a necessity. Credentials are frequently granted
	 * read and write on one container and nothing else, and such credentials cannot list the account's
	 * containers at all - so a profile that names its container skips the listing that would only fail.
	 */
	private NuclrResourceData openProfile(String profileId, AtomicBoolean cancelled, EntrySink sink) {

		AzureProfile profile = AzureClients.store().byId(profileId);
		if (profile == null) {
			Dialogs.error("Azure", tr("panel.profile.gone"));
			this.currentResource = AzureResource.root();
			return listProfiles(cancelled, sink);
		}

		if (profile.isContainerScoped()) {
			String prefix = profile.effectivePrefix();
			this.currentResource = AzureResource.objectDir(profileId, profile.getContainer(), prefix,
					AzureResource.folderLabel(profile.getContainer(), prefix));
			return listObjects(profileId, profile.getContainer(), prefix, null, cancelled, sink);
		}

		this.currentResource = AzureResource.profileRef(profileId);
		return listContainers(profile, cancelled, sink);
	}

	/** A profile's containers. */
	private NuclrResourceData listContainers(AzureProfile profile, AtomicBoolean cancelled, EntrySink sink) {

		var data = newData(AzureResource.CONTAINER_COLUMNS, sink);
		add(data, sink, AzureResource.parentToRoot());

		AzureClient client = AzureClients.get(profile);
		AzureResult<List<AzureContainerEntry>> containers = client.listContainers();

		if (!containers.isOk()) {
			reportListingFailure(profile, containers.errorOrNull());
			return data;
		}

		for (AzureContainerEntry container : containers.orNull()) {
			if (isCancelled(cancelled)) {
				break;
			}
			add(data, sink, AzureResource.container(profile.getId(), container));
		}

		log.info("Azure container listing for {}: {} container(s)", profile.displayName(), containers.orNull().size());
		return data;
	}

	/**
	 * One page of a container prefix. A first page starts with {@code ..}; a later page re-emits the
	 * rows already shown and appends the new ones, because the commander re-renders the whole
	 * listing rather than appending to it.
	 */
	private NuclrResourceData listObjects(String profileId, String container, String prefix, String continuation,
			AtomicBoolean cancelled, EntrySink sink) {

		var data = newData(AzureResource.OBJECT_COLUMNS, sink);

		AzureClient client = AzureClients.byProfileId(profileId);
		if (client == null) {
			Dialogs.error("Azure", tr("panel.profile.gone"));
			return data;
		}

		if (continuation == null) {
			currentRows.clear();
			currentFolderKeys.clear();
			NuclrResource parent = AzureResource.objectParent(profileId, container, prefix);
			add(data, sink, parent);
		} else {
			// Re-emit what is already on screen, then append this page below it.
			NuclrResource parent = AzureResource.objectParent(profileId, container, prefix);
			add(data, sink, parent);
			for (NuclrResource row : currentRows) {
				add(data, sink, row);
			}
		}

		AzureResult<AzureXml.ListPage> page = client.listObjects(container, prefix, continuation);
		if (!page.isOk()) {
			reportListingFailure(AzureClients.store().byId(profileId), page.errorOrNull());
			return data;
		}

		for (AzureObjectEntry entry : page.orNull().entries()) {
			if (isCancelled(cancelled)) {
				break;
			}
			if (entry.folder() && !currentFolderKeys.add(entry.key())) {
				continue;
			}
			NuclrResource row = entry.folder()
					? AzureResource.objectDir(profileId, container, entry.key(), entry.name())
					: AzureResource.object(profileId, container, entry);
			currentRows.add(row);
			add(data, sink, row);
		}

		if (page.orNull().hasMore()) {
			// A transient row, recomputed on each render rather than accumulated into currentRows.
			add(data, sink, AzureResource.loadMore(profileId, container, prefix,
					page.orNull().nextContinuationToken()));
		}

		log.info("Azure listing az://{}/{}: +{} row(s), more={}",
				container, prefix, page.orNull().entries().size(), page.orNull().hasMore());
		return data;
	}

	/** A temporary panel of search hits: a synthetic {@code ..} back to the origin, then the hits. */
	private NuclrResourceData listSearchResults(NuclrResource root, AtomicBoolean cancelled, EntrySink sink) {

		var data = newData(AzureResource.OBJECT_COLUMNS, sink);

		NuclrResource origin = AzureResource.searchOrigin(root);
		if (AzureResource.isInsideContainer(origin)) {
			add(data, sink, AzureResource.objectDir(AzureResource.profileId(origin), AzureResource.containerName(origin),
					AzureResource.objectPrefix(origin), ".."));
		}

		for (NuclrResource hit : AzureResource.searchHits(root)) {
			if (isCancelled(cancelled)) {
				break;
			}
			// Show the full az:// path in the Name column: hits come from all over the container, and
			// a bare file name would not say which one is which.
			hit.getMetadata().put("Name", hit.getFullPath() != null ? hit.getFullPath() : hit.getName());
			add(data, sink, hit);
			currentRows.add(hit);
		}
		return data;
	}

	/**
	 * Explain a listing that failed, and offer the one-click fix where there is one.
	 *
	 * <p>A missing or expired sign-in is the case worth special handling: it is both common and entirely
	 * recoverable, and telling the user to go and run a command in a terminal when the panel could
	 * run it for them would be a poor trade.
	 */
	private void reportListingFailure(AzureProfile profile, AzureError error) {

		if (error instanceof AzureError.Cancelled) {
			return;
		}

		if (profile != null && profile.getAuthMode() == AzureProfile.AuthMode.ENTRA
				&& error instanceof AzureError.CredentialsUnavailable && AzureCli.isAvailable()) {
			boolean signIn = Dialogs.confirm("Azure",
					tr("panel.sign.in.now", error.display(), profile.displayName()));
			if (signIn) {
				signIn(profile);
			}
			return;
		}

		if (error instanceof AzureError.AccessDenied && profile != null && !profile.isContainerScoped()) {
			Dialogs.error("Azure", tr("panel.list.containers.denied", error.display()));
			return;
		}

		Dialogs.error("Azure", error);
	}

	// =========================================================================
	// Function keys and context menu
	// =========================================================================

	@Override
	public List<NuclrMenuResource> menuItems(NuclrResource resource) {

		var items = new ArrayList<NuclrMenuResource>();

		if (AzureResource.isRoot(currentResource)) {
			items.add(menu(tr("menu.profile.edit"), "F4", ACTION_PROFILE_EDIT));
			items.add(menu(tr("menu.profile.new"), "F7", ACTION_PROFILE_NEW));
			items.add(menu(tr("menu.profile.remove"), "F8", ACTION_PROFILE_REMOVE));
			items.add(menu(tr("menu.sort.name"), "Ctrl+F3", "filepanel.sort:name:Name"));
			return items;
		}

		if (AzureResource.isProfile(currentResource)) {
			items.add(menu(tr("menu.sort.name"), "Ctrl+F3", "filepanel.sort:name:Name"));
			items.add(menu(tr("menu.sort"), "Ctrl+F12", "filepanel.sort:dialog"));
			return items;
		}

		if (AzureResource.isSearchResults(currentResource)) {
			items.add(menu(tr("menu.view"), "F3", ACTION_VIEW));
			items.add(menu(tr("menu.copy"), "F5", ACTION_COPY));
			items.add(menu(tr("menu.sort.name"), "Ctrl+F3", "filepanel.sort:name:Name"));
			return items;
		}

		if (AzureResource.isInsideContainer(currentResource)) {
			items.add(menu(tr("menu.view"), "F3", ACTION_VIEW));
			items.add(menu(tr("menu.copy"), "F5", ACTION_COPY));
			items.add(menu(resource != null && resource.isFolder() ? tr("menu.move") : tr("menu.rename.move"), "F6", ACTION_MOVE));
			items.add(menu(tr("menu.make.folder"), "F7", ACTION_MAKE_FOLDER));
			items.add(menu(tr("menu.delete"), "F8", ACTION_DELETE));
			items.add(menu(tr("menu.find"), "Alt+F7", ACTION_FIND));
			addSortMenuItems(items);
			return items;
		}

		return items;
	}

	/**
	 * The Ctrl+F3..F12 sort slots. Only criteria a listing genuinely reports are offered: an object
	 * has a size and a modification time, but Azure tells us nothing about when a key was created or
	 * last read, so those slots would sort by a stub.
	 */
	private static void addSortMenuItems(List<NuclrMenuResource> items) {
		items.add(sortByColumn("Name", tr("menu.sort.name"), "Ctrl+F3", "name"));
		items.add(sortByColumn("Extension", tr("menu.sort.extension"), "Ctrl+F4", "ext"));
		items.add(sortByColumn("Modified", tr("menu.sort.modified"), "Ctrl+F5", "modified"));
		items.add(sortByColumn("Size", tr("menu.sort.size"), "Ctrl+F6", "size"));
		items.add(menu(tr("menu.unsort"), "Ctrl+F7", "filepanel.sort:unsorted"));
		items.add(menu(tr("menu.sort"), "Ctrl+F12", "filepanel.sort:dialog"));
	}

	@Override
	public List<NuclrContextMenuItem> contextMenuItems(NuclrResource focusedResource,
			List<NuclrResource> selectedResources) {

		if (AzureResource.isRoot(currentResource)) {
			var items = new ArrayList<NuclrContextMenuItem>();
			items.add(NuclrContextMenuItem.builder().label(tr("context.profile.new"))
					.actionType(ACTION_PROFILE_NEW).iconKey("server-add").build());
			items.add(NuclrContextMenuItem.builder().label(tr("context.profile.edit"))
					.actionType(ACTION_PROFILE_EDIT).iconKey("edit").build());
			AzureProfile profile = profileOf(focusedResource);
			if (profile != null && profile.getAuthMode() == AzureProfile.AuthMode.ENTRA) {
				items.add(NuclrContextMenuItem.builder().label(tr("context.sign.in"))
						.actionType(ACTION_SIGN_IN).iconKey("key").build());
			}
			items.add(NuclrContextMenuItem.separator());
			items.add(NuclrContextMenuItem.builder().label(tr("context.profile.remove"))
					.actionType(ACTION_PROFILE_REMOVE).iconKey("delete").destructive(true).build());
			return items;
		}

		if (!AzureResource.isInsideContainer(currentResource) && !AzureResource.isSearchResults(currentResource)) {
			return List.of();
		}

		var items = new ArrayList<NuclrContextMenuItem>();
		if (focusedResource != null && !"..".equals(focusedResource.getName())) {
			items.add(NuclrContextMenuItem.builder().label(tr("context.copy.url"))
					.actionType(ACTION_COPY_URL).iconKey("copy").build());
			items.add(NuclrContextMenuItem.separator());
		}
		items.add(NuclrContextMenuItem.builder().label(tr("context.make.folder"))
				.actionType(ACTION_MAKE_FOLDER).iconKey("folder-add").build());
		items.add(NuclrContextMenuItem.builder().label(tr("context.find"))
				.actionType(ACTION_FIND).iconKey("search").build());
		items.add(NuclrContextMenuItem.separator());
		items.add(NuclrContextMenuItem.builder().label(tr("context.delete"))
				.actionType(ACTION_DELETE).iconKey("delete").destructive(true).build());
		return items;
	}

	// =========================================================================
	// Actions
	// =========================================================================

	@Override
	public void act(BaseNuclrPlugin other, String actionType, List<NuclrResource> selectedResources,
			NuclrResource focusedResource, Map<String, Object> data, NuclrPluginCallback callback) {

		// Settings transfer: Commander asks the action instance, off the EDT, with plain maps.
		if (AzureTransfer.handles(actionType)) {
			transfer.handle(actionType, data);
			return;
		}

		// Actions declared in actions.json (agents, command palette). They need no pane,
		// selection or open resource, so they run the same on a headless instance; see
		// AzureActions.
		if (AzureActions.handles(actionType)) {
			AzureActions.standard().run(actionType, data, callback);
			return;
		}

		// Commander's share flow: describe what sharing here would mean, then share once picked.
		if (dev.nuclr.plugin.core.panel.azure.share.AzureShare.SHARE_DESCRIBE.equals(actionType)) {
			if (data != null) {
				data.putAll(dev.nuclr.plugin.core.panel.azure.share.AzureShare.describe(selectedResources,
						AzureClients.store().load().size()));
			}
			return;
		}
		if (dev.nuclr.plugin.core.panel.azure.share.AzureShare.SHARE_FILES.equals(actionType)) {
			shareFiles(selectedResources, data);
			return;
		}

		switch (actionType) {
			case ACTION_PROFILE_NEW -> newProfile(data);
			case ACTION_PROFILE_EDIT -> editProfile(focusedResource, data);
			case ACTION_PROFILE_REMOVE -> removeProfile(focusedResource, data);
			case ACTION_SIGN_IN -> signIn(profileOf(focusedResource));
			case ACTION_COPY_URL -> copyUrlToClipboard(focusedResource);
			case ACTION_PATH_OPENED -> { /* activation is handled by navigation itself */ }
			case ACTION_COPY -> bridge(other, ACTION_ACCEPT_COPY, selectedResources, focusedResource, data, callback);
			case ACTION_MOVE -> bridgeMove(other, selectedResources, focusedResource, data, callback);
			case ACTION_ACCEPT_COPY -> acceptTransfer(false, selectedResources, focusedResource);
			case ACTION_ACCEPT_MOVE -> acceptTransfer(true, selectedResources, focusedResource);
			case ACTION_DELETE, ACTION_DELETE_PERMANENT -> delete(selectedResources, focusedResource);
			case ACTION_MAKE_FOLDER -> makeFolder(data);
			case ACTION_FIND -> openFindDialog();
			case ACTION_REFRESH_PANEL -> refreshCurrentListing();
			default -> log.debug("Azure panel ignoring unhandled action [{}]", actionType);
		}
	}

	// -------------------------------------------------------------------------
	// Profile management
	// -------------------------------------------------------------------------

	private void newProfile(Map<String, Object> data) {

		ProfileDialog.Result result =
				ProfileDialog.show(Dialogs.activeWindow(), tr("profile.new.title"), new AzureProfile());
		if (result == null) {
			return;
		}
		if (!saveProfile(result)) {
			return;
		}
		requestRefresh(data, AzureResource.profile(result.profile()));
	}

	private void editProfile(NuclrResource focusedResource, Map<String, Object> data) {

		AzureProfile existing = profileOf(focusedResource);
		if (existing == null) {
			Dialogs.error(tr("context.profile.edit"), tr("profile.edit.select"));
			return;
		}

		// A secret remembered from the connect prompt is recorded only in the secret store, not in
		// the profile's flag. Show it as remembered, or pressing OK would read as "forget it".
		String profileId = existing.getId();
		if (AzureClients.secrets().has(profileId)) {
			existing.setRememberSecret(true);
		}
		String cachedSecret = SecretCache.secret(profileId);

		ProfileDialog.Result result =
				ProfileDialog.show(Dialogs.activeWindow(), tr("profile.edit.title"), existing);
		if (result == null) {
			return;
		}

		// The account, endpoint or credentials may all have changed: drop everything cached about
		// this profile so the next open uses the new settings rather than the old session.
		AzureClients.forget(profileId);

		// The secret box always opens empty, so leaving it empty means "keep the secret I have",
		// as long as it is still the same kind of secret for the same account.
		AzureProfile edited = result.profile();
		if (result.secret() == null && cachedSecret != null
				&& edited.getAuthMode() == existing.getAuthMode() && edited.getAuthMode().usesSecret()
				&& Objects.equals(existing.getAccountName(), edited.getAccountName())) {
			result = new ProfileDialog.Result(edited, cachedSecret, result.rememberSecret());
		}

		if (!saveProfile(result)) {
			return;
		}
		requestRefresh(data, AzureResource.profile(result.profile()));
	}

	private boolean saveProfile(ProfileDialog.Result result) {
		try {
			AzureClients.store().upsert(result.profile());
		} catch (IOException e) {
			log.warn("Could not save the Azure profile {}: {}", result.profile().displayName(), e.getMessage());
			Dialogs.error(tr("profile.error.title"), tr("profile.error.save", e.getMessage()));
			return false;
		}
		// A secret typed in the dialog never goes into the profile file. It is cached for this
		// session, and saved to the OS credential store only when the user asked for that.
		String profileId = result.profile().getId();
		if (result.secret() != null) {
			SecretCache.put(profileId, result.secret());
		}
		try {
			if (result.rememberSecret() && result.secret() != null) {
				AzureClients.secrets().put(profileId, result.secret());
			} else if (!result.rememberSecret()) {
				// Unticking it is how the user withdraws a secret they saved earlier.
				AzureClients.secrets().remove(profileId);
			}
		} catch (IOException e) {
			log.warn("Could not update the saved secret for {}: {}", result.profile().displayName(), e.getMessage());
			Dialogs.error(tr("profile.error.title"), tr("profile.error.secret", e.getMessage()));
		}
		return true;
	}

	private void removeProfile(NuclrResource focusedResource, Map<String, Object> data) {

		AzureProfile profile = profileOf(focusedResource);
		if (profile == null) {
			Dialogs.error(tr("context.profile.remove"), tr("profile.remove.select"));
			return;
		}
		if (!Dialogs.confirm(tr("context.profile.remove"), tr("profile.remove.confirm", profile.displayName()))) {
			return;
		}

		try {
			AzureClients.store().remove(profile.getId());
		} catch (IOException e) {
			Dialogs.error(tr("context.profile.remove"), tr("profile.remove.failed", e.getMessage()));
			return;
		}
		AzureClients.forget(profile.getId());
		try {
			// The profile is gone; a secret saved for it would only outlive what it was for.
			AzureClients.secrets().remove(profile.getId());
		} catch (IOException e) {
			log.warn("Could not remove the saved secret for {}: {}", profile.displayName(), e.getMessage());
		}
		requestRefresh(data, null);
	}

	/**
	 * Run an interactive Microsoft Entra sign-in for a profile, off the event dispatch thread since
	 * it waits on a browser round trip.
	 */
	private void signIn(AzureProfile profile) {

		if (profile == null) {
			Dialogs.error(tr("signin.title"), tr("signin.select"));
			return;
		}
		if (profile.getAuthMode() != AzureProfile.AuthMode.ENTRA) {
			Dialogs.info(tr("signin.title"), tr("signin.not.entra", profile.displayName()));
			return;
		}

		Thread.ofVirtual().name("azure-sign-in").start(() -> {
			try {
				log.info("Starting a Microsoft Entra sign-in for {}", profile.displayName());
				AzureCli.login(profile.getTenant());
				AzureClients.resolver().invalidate(profile);
				Dialogs.info(tr("signin.title"), tr("signin.signed.in", profile.displayName()));
			} catch (IOException e) {
				log.warn("Sign-in failed for {}: {}", profile.displayName(), e.getMessage());
				Dialogs.error(tr("signin.title"), tr("signin.failed", e.getMessage()));
			}
		});
	}

	/** Upload the files Commander hands over and share links to them. */
	private void shareFiles(List<NuclrResource> resources, Map<String, Object> data) {
		var items = dev.nuclr.plugin.core.panel.azure.share.AzureShare.items(resources);
		var profiles = AzureClients.store().load();
		if (items.isEmpty() || profiles.isEmpty()) {
			return;
		}
		java.awt.Component owner = data != null
				&& data.get(dev.nuclr.plugin.core.panel.azure.share.AzureShare.OWNER_KEY) instanceof java.awt.Component c ? c : null;
		javax.swing.SwingUtilities.invokeLater(() -> dev.nuclr.plugin.core.panel.azure.share.AzureShareDialog.show(owner, items, profiles));
	}

	/**
	 * Put a row's blob URL on the clipboard - the {@code https://} address azcopy, the Azure CLI and
	 * Storage Explorer all accept. It carries no signature: whoever uses it still has to sign in.
	 */
	private void copyUrlToClipboard(NuclrResource resource) {

		if (resource == null || resource.getFullPath() == null) {
			return;
		}
		String url = resource.getFullPath();
		AzureProfile profile = profileOf(resource);
		String container = AzureResource.containerName(resource);
		if (profile != null && container != null) {
			String key = AzureResource.isObject(resource)
					? AzureResource.objectKey(resource) : AzureResource.objectPrefix(resource);
			String address = new dev.nuclr.plugin.core.panel.azure.api.AzureEndpoint(profile).profileUrl(container, key);
			if (address != null) {
				url = address;
			}
		}
		try {
			java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(
					new java.awt.datatransfer.StringSelection(url), null);
			log.info("Copied {} to the clipboard", url);
		} catch (RuntimeException e) {
			log.warn("Could not copy to the clipboard: {}", e.getMessage());
			Dialogs.error(tr("context.copy.url"), tr("copy.url.failed", e.getMessage()));
		}
	}

	// -------------------------------------------------------------------------
	// Transfers
	// -------------------------------------------------------------------------

	/**
	 * Hand a copy to the other panel, or take it ourselves when there is no other panel to hand it
	 * to - the same bridging protocol the local and archive panels use.
	 */
	private void bridge(BaseNuclrPlugin other, String acceptAction, List<NuclrResource> selectedResources,
			NuclrResource focusedResource, Map<String, Object> data, NuclrPluginCallback callback) {

		if (!AzureResource.isInsideContainer(currentResource) && !AzureResource.isSearchResults(currentResource)) {
			return;
		}

		// Copying out of Azure to a local folder, or to another Azure panel, is ours to run: we are the
		// side that knows how to read the source.
		if (other != null && !other.uuid().equals(uuid) && !(other instanceof QuickViewNuclrPlugin)) {
			boolean moving = ACTION_ACCEPT_MOVE.equals(acceptAction);
			if (new AzureCopyService(moving).copyOut(other, selectedResources, focusedResource, context, uuid)) {
				refreshCurrentListing();
				requestRefresh(data, null);
			}
			return;
		}

		this.act(null, acceptAction, selectedResources, focusedResource, data, callback);
	}

	/** F6 with both panels on the same folder means an in-place rename, as it does elsewhere. */
	private void bridgeMove(BaseNuclrPlugin other, List<NuclrResource> selectedResources,
			NuclrResource focusedResource, Map<String, Object> data, NuclrPluginCallback callback) {

		if (!AzureResource.isInsideContainer(currentResource)) {
			return;
		}

		if (other == null || other.uuid().equals(uuid) || other instanceof QuickViewNuclrPlugin) {
			if (new AzureRenameService().rename(focusedResource)) {
				refreshCurrentListing();
				requestRefresh(data, null);
			}
			return;
		}

		bridge(other, ACTION_ACCEPT_MOVE, selectedResources, focusedResource, data, callback);
	}

	/** Take an incoming transfer: upload the other panel's selection into the prefix open here. */
	private void acceptTransfer(boolean moving, List<NuclrResource> selectedResources,
			NuclrResource focusedResource) {

		boolean transferred = new AzureCopyService(moving).acceptCopy(
				selectedResources, focusedResource, currentResource, context, uuid, currentRowsByName());
		if (transferred) {
			refreshCurrentListing();
		}
	}

	// -------------------------------------------------------------------------
	// Delete, make folder, find
	// -------------------------------------------------------------------------

	private void delete(List<NuclrResource> selectedResources, NuclrResource focusedResource) {

		if (!AzureResource.isInsideContainer(currentResource)) {
			return;
		}
		int deleted = new AzureDeleteService().delete(selectedResources, focusedResource);
		if (deleted > 0) {
			refreshCurrentListing();
			Selections.refreshPanel(context, uuid);
		}
	}

	private void makeFolder(Map<String, Object> data) {

		if (!AzureResource.isInsideContainer(currentResource)) {
			Dialogs.info(tr("folder.make.title"), tr("folder.open.container"));
			return;
		}

		String profileId = AzureResource.profileId(currentResource);
		String container = AzureResource.containerName(currentResource);
		String prefix = AzureResource.objectPrefix(currentResource);
		AzureClient client = AzureClients.byProfileId(profileId);
		if (client == null) {
			Dialogs.error(tr("folder.make.title"), tr("common.connection.gone"));
			return;
		}

		String created = new AzureMakeFolderService().makeFolder(client, container, prefix, currentRowNames());
		if (created == null) {
			return; // cancelled, rejected, or failed - already explained
		}

		refreshCurrentListing();
		requestRefresh(data, AzureResource.objectDir(profileId, container, prefix + created + '/', created + "/"));
	}

	private void openFindDialog() {

		if (!AzureResource.isInsideContainer(currentResource)) {
			Dialogs.info(tr("find.title"), tr("find.open.container"));
			return;
		}

		NuclrResource origin = currentResource;
		AzureFindRequest request = AzureFindDialog.show(AzureResource.profileId(origin),
				AzureResource.containerName(origin), AzureResource.objectPrefix(origin));
		if (request == null) {
			return;
		}

		var results = new AzureFindResultsWindow(Dialogs.mainWindow(), request,
				this::navigateToResult,
				hits -> openResultsInTempPanel(hits, request, origin));
		AzureFindService.SearchHandle handle = new AzureFindService().search(request, results);
		results.bind(handle);
		results.setVisible(true);
	}

	/** Take the panel to a search hit: open its folder, with the cursor on the hit. */
	private void navigateToResult(NuclrResource resource) {

		if (context == null || context.getEventBus() == null) {
			return;
		}

		var payload = new HashMap<String, Object>();
		if (AzureResource.isObject(resource)) {
			String key = AzureResource.objectKey(resource);
			payload.put("resource", AzureResource.objectDir(AzureResource.profileId(resource),
					AzureResource.containerName(resource), AzureResource.keyPrefix(key), ""));
			payload.put("selectChild", resource);
		} else if (AzureResource.isObjectDir(resource)) {
			payload.put("resource", resource);
		} else {
			return;
		}
		context.getEventBus().emit(this, ACTION_PATH_OPENED, payload);
	}

	/** Send a whole result set to a temporary panel in this pane. */
	private void openResultsInTempPanel(List<NuclrResource> hits, AzureFindRequest request, NuclrResource origin) {

		if (context == null || context.getEventBus() == null) {
			return;
		}
		var payload = new HashMap<String, Object>();
		payload.put("resource", AzureResource.searchResults(hits, request.title(), origin));
		context.getEventBus().emit(this, ACTION_PATH_OPENED, payload);
	}

	// =========================================================================
	// Recursive walk (folder sizes, and anything else that needs the subtree)
	// =========================================================================

	@Override
	public void walkDescendants(NuclrResource resource, Consumer<NuclrResource> visitor, AtomicBoolean cancelled,
			boolean recursive) throws IOException {

		if (!AzureResource.isInsideContainer(resource)) {
			throw new IOException(tr("walk.not.folder"));
		}

		String profileId = AzureResource.profileId(resource);
		String container = AzureResource.containerName(resource);
		String prefix = AzureResource.objectPrefix(resource);
		AzureClient client = AzureClients.byProfileId(profileId);
		if (client == null) {
			throw new IOException(tr("common.connection.gone"));
		}

		if (!recursive) {
			AzureResult<AzureXml.ListPage> page = client.listObjects(container, prefix, null);
			if (!page.isOk()) {
				throw new IOException(page.errorOrNull().display());
			}
			for (AzureObjectEntry entry : page.orNull().entries()) {
				visitor.accept(entry.folder()
						? AzureResource.objectDir(profileId, container, entry.key(), entry.name())
						: AzureResource.object(profileId, container, entry));
			}
			return;
		}

		AzureResult<Void> outcome = AzureWalk.walk(client, container, prefix,
				entry -> visitor.accept(AzureResource.object(profileId, container, entry)),
				() -> cancelled != null && cancelled.get());
		if (!outcome.isOk() && !outcome.isCancelled()) {
			throw new IOException(outcome.errorOrNull().display());
		}
	}

	// =========================================================================
	// Display text
	// =========================================================================

	@Override
	public String getCurrentLocationDisplayText() {

		if (AzureResource.isSearchResults(currentResource)) {
			return "Azure: " + AzureResource.searchTitle(currentResource);
		}
		if (AzureResource.isInsideContainer(currentResource)) {
			return "Azure: az://" + AzureResource.containerName(currentResource) + '/'
					+ AzureResource.objectPrefix(currentResource);
		}
		if (AzureResource.isProfile(currentResource)) {
			AzureProfile profile = AzureClients.store().byId(AzureResource.profileId(currentResource));
			return "Azure: " + (profile == null ? tr("location.containers") : profile.displayName());
		}
		return "Azure: " + tr("location.connections");
	}

	@Override
	public String getWindowTitle() {
		return getCurrentLocationDisplayText();
	}

	@Override
	public String getSelectionSummaryText(List<NuclrResource> selectedResources) {

		if (selectedResources == null || selectedResources.isEmpty()) {
			return getCurrentLocationDisplayText();
		}
		if (selectedResources.size() == 1) {
			NuclrResource only = selectedResources.get(0);
			return only.isFolder()
					? only.getName()
					: only.getName() + "   " + AzureResource.formatSize(only.getLength());
		}

		long bytes = 0;
		for (NuclrResource resource : selectedResources) {
			bytes += Math.max(resource.getLength(), 0);
		}
		return tr("selection.summary", String.valueOf(selectedResources.size()), AzureResource.formatSize(bytes));
	}

	// =========================================================================
	// Helpers
	// =========================================================================

	private NuclrResourceData newData(List<String> columns, EntrySink sink) {
		var data = new NuclrResourceData();
		data.setColumnNames(columns);
		if (sink != null) {
			sink.columns(columns);
		}
		return data;
	}

	/** Append an entry to both the returned listing and the streaming sink, when there is one. */
	private static void add(NuclrResourceData data, EntrySink sink, NuclrResource entry) {
		data.getEntries().add(entry);
		if (sink != null) {
			sink.add(entry);
		}
	}

	private static boolean isCancelled(AtomicBoolean cancelled) {
		return cancelled != null && cancelled.get();
	}

	/** The profile a root row stands for, or {@code null} when the row is not a profile. */
	private AzureProfile profileOf(NuclrResource resource) {
		String profileId = AzureResource.profileId(resource);
		return profileId == null ? null : AzureClients.store().byId(profileId);
	}

	/** The names in the current listing, for the make-folder duplicate check. */
	private Set<String> currentRowNames() {
		var names = new HashSet<String>();
		for (NuclrResource row : currentRows) {
			if (row != null && !"..".equals(row.getName())) {
				names.add(row.getName());
			}
		}
		return names;
	}

	/** Name to row for the current listing, for an incoming transfer's clash check. */
	private Map<String, NuclrResource> currentRowsByName() {
		var byName = new HashMap<String, NuclrResource>();
		for (NuclrResource row : currentRows) {
			if (row != null && !"..".equals(row.getName())) {
				byName.put(row.getName(), row);
			}
		}
		return byName;
	}

	/**
	 * Drop what this panel is showing so the commander's reload fetches it again. There is no
	 * listing cache to invalidate - Azure listings are always live - so this only resets the paging
	 * state, which is what a Ctrl+R after adding an object needs.
	 */
	private void refreshCurrentListing() {
		currentRows.clear();
	}

	/**
	 * Ask the commander to reload this panel after the action returns, optionally putting the cursor
	 * on a particular row.
	 */
	private void requestRefresh(Map<String, Object> data, NuclrResource selectChild) {
		if (data == null) {
			return;
		}
		try {
			data.put("result.refresh", true);
			if (selectChild != null) {
				data.put("result.refresh.selected.resource", selectChild);
			}
		} catch (UnsupportedOperationException e) {
			// Some callers pass an immutable payload; the panel still reloads on its own.
			log.debug("The action payload is immutable, so no row will be pre-selected.");
		}
	}

	private static NuclrMenuResource menu(String name, String functionKey, String eventType) {
		return new NuclrMenuResource(name, functionKey, eventType);
	}

	private static NuclrMenuResource sortByColumn(String columnName, String label, String functionKey,
			String criterion) {
		return menu(label, functionKey, "filepanel.sort:" + criterion + ':' + columnName);
	}
}
