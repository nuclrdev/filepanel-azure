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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import com.github.difflib.DiffUtils;
import com.github.difflib.UnifiedDiffUtils;

import dev.nuclr.platform.plugin.NuclrPluginCallback;
import dev.nuclr.plugin.core.panel.azure.AzureClients;
import dev.nuclr.plugin.core.panel.azure.AzureError;
import dev.nuclr.plugin.core.panel.azure.AzureTempFiles;
import dev.nuclr.plugin.core.panel.azure.api.AzureContainerEntry;
import dev.nuclr.plugin.core.panel.azure.api.AzureClient;
import dev.nuclr.plugin.core.panel.azure.api.AzureObjectEntry;
import dev.nuclr.plugin.core.panel.azure.api.AzureResult;
import dev.nuclr.plugin.core.panel.azure.api.AzureXml;
import dev.nuclr.plugin.core.panel.azure.auth.AzureProfile;
import dev.nuclr.plugin.core.panel.azure.auth.AzureProfileStore;
import lombok.extern.slf4j.Slf4j;

/**
 * Runs the actions this plugin declares in {@code actions.json}: listing saved profiles,
 * containers and objects, reading and writing objects, and copying them.
 *
 * <p>Actions need no pane, selection or open resource, so they behave the same on a
 * headless plugin instance. They share the panels' client registry ({@link AzureClients}),
 * so an agent and a person browsing the same profile resolve its credentials once and are
 * asked for a secret once.
 *
 * <p>Keys are always full object keys, whatever prefix a container-scoped profile opens
 * at; a profile's container and prefix are only defaults.
 *
 * <p>Error messages go back to whoever asked - often an agent - so they say what to
 * do next, not just what went wrong.
 *
 * <p>This class is the only place the plugin uses SDK API newer than its manifest's
 * {@code platformSdkVersion} ({@code onResult}, {@code confirm}); only Commanders
 * that have that API run actions.
 */
@Slf4j
public final class AzureActions {

	public static final String PROFILES_LIST = "azure.profiles.list";
	public static final String CONTAINERS_LIST = "azure.containers.list";
	public static final String LIST = "azure.list";
	public static final String HEAD = "azure.head";
	public static final String READ = "azure.read";
	public static final String WRITE = "azure.write";
	public static final String COPY = "azure.copy";

	/** Every action id this class handles; must match actions.json exactly. */
	public static final Set<String> IDS = Set.of(PROFILES_LIST, CONTAINERS_LIST, LIST, HEAD, READ, WRITE, COPY);

	static final int DEFAULT_LIST_LIMIT = 1000;
	/** Azure returns at most 1000 keys per page. */
	static final int MAX_LIST_LIMIT = 1000;
	static final int DEFAULT_READ_BYTES = 256 * 1024;
	static final int MAX_READ_BYTES = 4 * 1024 * 1024;
	/** Objects larger than this are overwritten without a diff in the confirmation. */
	static final long MAX_DIFF_BYTES = 1024 * 1024;

	private static final AzureActions STANDARD = new AzureActions(AzureClients::store, AzureClients::get);

	private final Supplier<AzureProfileStore> store;
	private final Function<AzureProfile, AzureClient> clients;

	/**
	 * @param store   where saved profiles are read from
	 * @param clients the client for a profile
	 */
	public AzureActions(Supplier<AzureProfileStore> store, Function<AzureProfile, AzureClient> clients) {
		this.store = store;
		this.clients = clients;
	}

	/**
	 * Return the instance backed by the user's saved profiles and the shared client
	 * registry.
	 *
	 * @return the standard instance
	 */
	public static AzureActions standard() {
		return STANDARD;
	}

	/**
	 * Return whether {@code actionType} is one of this plugin's declared actions.
	 *
	 * @param actionType the action id passed to {@code act}
	 * @return {@code true} if {@link #run} handles it
	 */
	public static boolean handles(String actionType) {
		return actionType != null && IDS.contains(actionType);
	}

	/**
	 * Run an action and report through the callback: {@code onResult} then
	 * {@code onComplete} on success, {@code onError} otherwise.
	 *
	 * @param id       the action id
	 * @param args     the arguments, already validated against the action's schema
	 * @param callback progress, result, approvals and cancellation
	 */
	public void run(String id, Map<String, Object> args, NuclrPluginCallback callback) {
		Map<String, Object> arguments = args == null ? Map.of() : args;
		try {
			Map<String, Object> result = switch (id) {
				case PROFILES_LIST -> profilesList();
				case CONTAINERS_LIST -> containersList(arguments);
				case LIST -> list(arguments);
				case HEAD -> head(arguments);
				case READ -> read(arguments, callback);
				case WRITE -> write(arguments, callback);
				case COPY -> copy(arguments, callback);
				default -> throw new ActionException("Unknown action '" + id + "'.");
			};
			callback.onResult(result);
			callback.onComplete();
		} catch (ActionException e) {
			callback.onError(e.getMessage(), e);
		} catch (IOException | RuntimeException e) {
			log.warn("Action {} failed: {}", id, e.toString());
			callback.onError(id + " failed: " + describe(e), e);
		}
	}

	// =========================================================================
	// azure.profiles.list
	// =========================================================================

	private Map<String, Object> profilesList() {
		var profiles = new ArrayList<Map<String, Object>>();
		for (AzureProfile profile : store.get().load()) {
			var entry = new LinkedHashMap<String, Object>();
			entry.put("id", profile.getId());
			entry.put("name", profile.displayName());
			entry.put("auth", switch (profile.getAuthMode()) {
				case ENTRA -> "entra";
				case ACCOUNT_KEY -> "account-key";
				case SAS_TOKEN -> "sas-token";
				case ENVIRONMENT -> "environment";
			});
			entry.put("account", profile.getAccountName() == null || profile.getAccountName().isBlank()
					? null : profile.getAccountName());
			entry.put("endpoint", profile.hasCustomEndpoint() ? profile.getEndpoint() : null);
			entry.put("container", profile.isContainerScoped() ? profile.getContainer() : null);
			entry.put("prefix", profile.isContainerScoped() ? profile.effectivePrefix() : null);
			profiles.add(entry);
		}
		profiles.sort((a, b) -> String.valueOf(a.get("name")).compareToIgnoreCase(String.valueOf(b.get("name"))));
		return Map.of("profiles", profiles);
	}

	// =========================================================================
	// azure.containers.list
	// =========================================================================

	private Map<String, Object> containersList(Map<String, Object> args) throws ActionException {
		AzureProfile profile = profile(text(args, "profile", true));
		AzureResult<List<AzureContainerEntry>> listed = clients.apply(profile).listContainers();

		var containers = new ArrayList<Map<String, Object>>();
		var result = new LinkedHashMap<String, Object>();
		if (!listed.isOk()) {
			// Credentials made for one container often may not list containers at all; the
			// profile still says which container it is for.
			if (listed.errorOrNull() instanceof AzureError.AccessDenied && profile.isContainerScoped()) {
				containers.add(containerEntry(profile.getContainer(), -1));
				result.put("containers", containers);
				result.put("note", "These credentials may not list containers; this is the container the profile is for.");
				return result;
			}
			throw failure(profile, listed.errorOrNull(), null);
		}
		for (AzureContainerEntry container : listed.orNull()) {
			containers.add(containerEntry(container.name(), container.modified()));
		}
		result.put("containers", containers);
		return result;
	}

	private static Map<String, Object> containerEntry(String name, long modified) {
		var entry = new LinkedHashMap<String, Object>();
		entry.put("name", name);
		entry.put("lastModified", timestamp(modified));
		return entry;
	}

	// =========================================================================
	// azure.list
	// =========================================================================

	private Map<String, Object> list(Map<String, Object> args) throws ActionException {
		AzureProfile profile = profile(text(args, "profile", true));
		String containerArg = text(args, "container", false);
		String container = container(profile, containerArg);
		String prefix = text(args, "prefix", false);
		if (prefix == null) {
			// The profile's own prefix is only a default for its own container.
			prefix = containerArg == null && profile.isContainerScoped() ? profile.effectivePrefix() : "";
		}
		boolean recursive = flag(args, "recursive", false);
		int limit = integer(args, "limit", DEFAULT_LIST_LIMIT, 1, MAX_LIST_LIMIT);
		String token = text(args, "continuationToken", false);

		AzureResult<AzureXml.ListPage> page = clients.apply(profile)
				.listObjects(container, prefix, token, recursive ? null : "/", limit);
		if (!page.isOk()) {
			throw failure(profile, page.errorOrNull(), "az://" + container + "/" + prefix);
		}

		var entries = new ArrayList<Map<String, Object>>();
		for (AzureObjectEntry object : page.orNull().entries()) {
			var entry = new LinkedHashMap<String, Object>();
			entry.put("key", object.key());
			entry.put("type", object.folder() ? "folder" : "blob");
			entry.put("size", object.folder() ? null : object.size());
			entry.put("lastModified", object.folder() ? null : timestamp(object.lastModified()));
			entry.put("accessTier", object.accessTier());
			entries.add(entry);
		}

		var result = new LinkedHashMap<String, Object>();
		result.put("container", container);
		result.put("prefix", prefix);
		result.put("entries", entries);
		result.put("nextContinuationToken", page.orNull().hasMore() ? page.orNull().nextContinuationToken() : null);
		result.put("truncated", page.orNull().hasMore());
		return result;
	}

	// =========================================================================
	// azure.head
	// =========================================================================

	private Map<String, Object> head(Map<String, Object> args) throws ActionException {
		AzureProfile profile = profile(text(args, "profile", true));
		String container = container(profile, text(args, "container", false));
		String key = key(args, "key");

		AzureObjectEntry object = existing(profile, clients.apply(profile), container, key);
		if (object == null) {
			throw notFound(container, key);
		}
		var result = new LinkedHashMap<String, Object>();
		result.put("container", container);
		result.put("key", key);
		result.put("size", object.size());
		result.put("lastModified", timestamp(object.lastModified()));
		result.put("accessTier", object.accessTier());
		result.put("etag", object.etag());
		return result;
	}

	// =========================================================================
	// azure.read
	// =========================================================================

	private Map<String, Object> read(Map<String, Object> args, NuclrPluginCallback callback)
			throws ActionException, IOException {
		AzureProfile profile = profile(text(args, "profile", true));
		String container = container(profile, text(args, "container", false));
		String key = key(args, "key");
		int maxBytes = integer(args, "maxBytes", DEFAULT_READ_BYTES, 1, MAX_READ_BYTES);

		AzureClient client = clients.apply(profile);
		AzureObjectEntry object = existing(profile, client, container, key);
		if (object == null) {
			throw notFound(container, key);
		}
		checkCancelled(callback, "Cancelled.");

		byte[] data;
		boolean truncated;
		AzureResult<InputStream> opened = client.openObject(container, key);
		if (!opened.isOk()) {
			throw failure(profile, opened.errorOrNull(), "az://" + container + "/" + key);
		}
		try (InputStream in = opened.orNull()) {
			data = in.readNBytes(maxBytes);
			truncated = in.read() != -1;
		}

		String text = decodeUtf8(data, truncated);
		var result = new LinkedHashMap<String, Object>();
		result.put("container", container);
		result.put("key", key);
		result.put("size", object.size());
		result.put("encoding", text != null ? "utf-8" : "base64");
		result.put("content", text != null ? text : Base64.getEncoder().encodeToString(data));
		result.put("truncated", truncated);
		return result;
	}

	/**
	 * Decode as UTF-8 text, or return {@code null} for binary data. When the data
	 * was cut short, up to three trailing bytes may be a split character and are
	 * dropped rather than counted as binary.
	 */
	static String decodeUtf8(byte[] data, boolean truncated) {
		int maxTrim = truncated ? Math.min(3, data.length) : 0;
		for (int trim = 0; trim <= maxTrim; trim++) {
			try {
				String text = StandardCharsets.UTF_8.newDecoder()
						.onMalformedInput(CodingErrorAction.REPORT)
						.onUnmappableCharacter(CodingErrorAction.REPORT)
						.decode(ByteBuffer.wrap(data, 0, data.length - trim))
						.toString();
				return text.indexOf('\0') >= 0 ? null : text;
			} catch (CharacterCodingException e) {
				// try again without a possibly split last character
			}
		}
		return null;
	}

	// =========================================================================
	// azure.write
	// =========================================================================

	private Map<String, Object> write(Map<String, Object> args, NuclrPluginCallback callback)
			throws ActionException, IOException {
		AzureProfile profile = profile(text(args, "profile", true));
		String container = container(profile, text(args, "container", false));
		String key = key(args, "key");
		if (key.endsWith("/")) {
			throw new ActionException("'" + key + "' ends in '/', which Azure tools show as a folder; give a blob name.");
		}
		if (!(args.get("content") instanceof String content)) {
			throw new ActionException("Missing argument 'content' (the blob's full new content).");
		}
		String encoding = text(args, "encoding", false);
		byte[] bytes = encode(content, encoding == null ? "utf-8" : encoding);
		String address = "az://" + container + "/" + key;

		AzureClient client = clients.apply(profile);
		AzureObjectEntry existing = existing(profile, client, container, key);
		checkCancelled(callback, "Cancelled; nothing was written.");
		if (existing != null) {
			byte[] old = existing.size() <= MAX_DIFF_BYTES ? readAll(profile, client, container, key) : null;
			if (old != null && Arrays.equals(old, bytes)) {
				return writeResult(container, key, 0, false, true);
			}
			String diff = old == null ? null : unifiedDiff(address, old, bytes);
			String details = "Profile: " + profile.displayName() + "\n"
					+ "Object: " + address + "\n"
					+ "Size: " + existing.size() + " -> " + bytes.length + " bytes"
					+ (diff == null ? "\nNo diff to show: the blob is binary or larger than 1 MB." : "")
					+ "\nUnless the storage account keeps versions or deleted blobs, the current content cannot be recovered.";
			if (!callback.confirm("Overwrite " + address + "?", details, diff)) {
				throw new ActionException("Not written: overwriting " + address + " was not approved.");
			}
		}

		checkCancelled(callback, "Cancelled; " + address + " was not written.");
		AzureResult<Long> uploaded = client.upload(container, key, () -> new ByteArrayInputStream(bytes), bytes.length,
				callback::onProgress, callback::isCancelled);
		if (!uploaded.isOk()) {
			if (uploaded.isCancelled()) {
				throw new ActionException("Cancelled; " + address + " was not written.");
			}
			throw failure(profile, uploaded.errorOrNull(), address);
		}
		AzureTempFiles.invalidate(AzureTempFiles.cacheKey(profile.getId(), container, key));
		return writeResult(container, key, bytes.length, existing == null, false);
	}

	private static Map<String, Object> writeResult(String container, String key, long bytesWritten, boolean created,
			boolean unchanged) {
		var result = new LinkedHashMap<String, Object>();
		result.put("container", container);
		result.put("key", key);
		result.put("bytesWritten", bytesWritten);
		result.put("created", created);
		result.put("unchanged", unchanged);
		return result;
	}

	private static byte[] encode(String content, String encoding) throws ActionException {
		return switch (encoding) {
			case "utf-8" -> content.getBytes(StandardCharsets.UTF_8);
			case "base64" -> {
				try {
					yield Base64.getDecoder().decode(content);
				} catch (IllegalArgumentException e) {
					throw new ActionException("'content' is not valid base64: " + e.getMessage());
				}
			}
			default -> throw new ActionException("Unknown encoding '" + encoding + "'; use utf-8 or base64.");
		};
	}

	/** A unified diff of two text versions, or {@code null} if either is not text. */
	static String unifiedDiff(String name, byte[] before, byte[] after) {
		String oldText = decodeUtf8(before, false);
		String newText = decodeUtf8(after, false);
		if (oldText == null || newText == null) {
			return null;
		}
		List<String> oldLines = Arrays.asList(oldText.split("\n", -1));
		List<String> newLines = Arrays.asList(newText.split("\n", -1));
		List<String> diff = UnifiedDiffUtils.generateUnifiedDiff(name, name, oldLines,
				DiffUtils.diff(oldLines, newLines), 3);
		return String.join("\n", diff);
	}

	// =========================================================================
	// azure.copy
	// =========================================================================

	private Map<String, Object> copy(Map<String, Object> args, NuclrPluginCallback callback)
			throws ActionException, IOException {
		AzureProfile fromProfile = profile(text(args, "fromProfile", true));
		String toProfileArg = text(args, "toProfile", false);
		AzureProfile toProfile = toProfileArg == null ? fromProfile : profile(toProfileArg);
		String fromContainer = container(fromProfile, text(args, "fromContainer", false));
		String fromKey = key(args, "fromKey");
		String toContainerArg = text(args, "toContainer", false);
		String toContainer = toContainerArg != null ? toContainerArg
				: toProfile != fromProfile && toProfile.isContainerScoped() ? toProfile.getContainer() : fromContainer;
		String toKey = key(args, "toKey");
		boolean overwrite = flag(args, "overwrite", false);

		String from = "az://" + fromContainer + "/" + fromKey;
		String to = "az://" + toContainer + "/" + toKey;
		boolean sameProfile = fromProfile.getId().equals(toProfile.getId());
		if (fromKey.endsWith("/") || toKey.endsWith("/")) {
			throw new ActionException("azure.copy copies one blob; keys ending in '/' are folders. "
					+ "List the folder with azure.list (recursive: true) and copy each blob.");
		}
		if (sameProfile && fromContainer.equals(toContainer) && fromKey.equals(toKey)) {
			throw new ActionException("Cannot copy " + from + " onto itself.");
		}

		AzureClient source = clients.apply(fromProfile);
		AzureClient target = clients.apply(toProfile);
		AzureObjectEntry object = existing(fromProfile, source, fromContainer, fromKey);
		if (object == null) {
			throw notFound(fromContainer, fromKey);
		}
		AzureObjectEntry existing = existing(toProfile, target, toContainer, toKey);
		if (existing != null) {
			if (!overwrite) {
				throw new ActionException(to + " already exists" + (sameProfile ? "" : " in " + toProfile.displayName())
						+ ". Nothing was copied. Pass overwrite: true to replace it.");
			}
			if (!callback.confirm("Replace " + to + "?",
					"Copying " + from + " (" + fromProfile.displayName() + ", " + object.size() + " bytes)\n"
							+ "over " + to + " (" + toProfile.displayName() + ", " + existing.size() + " bytes).\n"
							+ "Unless the storage account keeps versions or deleted blobs, the current content cannot be recovered.",
					null)) {
				throw new ActionException("Nothing was copied: replacing " + to + " was not approved.");
			}
		}

		checkCancelled(callback, "Cancelled; nothing was copied.");
		callback.onStart("Copying " + from + " to " + to);
		boolean serverSide = sameProfile;
		if (serverSide) {
			// Azure copies inside the endpoint; the bytes never pass through this machine.
			AzureResult<Void> copied = source.copyObject(fromContainer, fromKey, toContainer, toKey);
			if (!copied.isOk()) {
				throw failure(fromProfile, copied.errorOrNull(), from + " -> " + to);
			}
		} else {
			copyThroughTempFile(fromProfile, source, fromContainer, fromKey, toProfile, target, toContainer, toKey,
					object.size(), callback);
		}
		AzureTempFiles.invalidate(AzureTempFiles.cacheKey(toProfile.getId(), toContainer, toKey));

		var result = new LinkedHashMap<String, Object>();
		result.put("from", from);
		result.put("to", to);
		result.put("bytes", object.size());
		result.put("serverSide", serverSide);
		result.put("replaced", existing != null);
		return result;
	}

	/**
	 * Copy between profiles - two accounts or endpoints Azure cannot copy between on its
	 * own authority: download to a temporary file, then upload it.
	 * The target is only written by the upload, so a failure or Cancel while
	 * downloading leaves it as it was.
	 */
	private static void copyThroughTempFile(AzureProfile fromProfile, AzureClient source, String fromContainer, String fromKey,
			AzureProfile toProfile, AzureClient target, String toContainer, String toKey, long size,
			NuclrPluginCallback callback) throws ActionException, IOException {
		Path temp = Files.createTempFile("nuclr-azure-copy-", ".tmp");
		try {
			AzureResult<Long> downloaded = source.downloadToFile(fromContainer, fromKey, temp,
					(done, total) -> callback.onProgress(done, size * 2), callback::isCancelled);
			if (!downloaded.isOk()) {
				if (downloaded.isCancelled()) {
					throw new ActionException("Cancelled while downloading; nothing was copied.");
				}
				throw failure(fromProfile, downloaded.errorOrNull(), "az://" + fromContainer + "/" + fromKey);
			}
			long length = Files.size(temp);
			AzureResult<Long> uploaded = target.upload(toContainer, toKey, () -> Files.newInputStream(temp), length,
					(done, total) -> callback.onProgress(size + done, size * 2), callback::isCancelled);
			if (!uploaded.isOk()) {
				if (uploaded.isCancelled()) {
					throw new ActionException("Cancelled while uploading; az://" + toContainer + "/" + toKey
							+ " was left as it was.");
				}
				throw failure(toProfile, uploaded.errorOrNull(), "az://" + toContainer + "/" + toKey);
			}
		} finally {
			Files.deleteIfExists(temp);
		}
	}

	// =========================================================================
	// Shared helpers
	// =========================================================================

	/** Find a saved profile by id, or by name ignoring case. */
	AzureProfile profile(String reference) throws ActionException {
		List<AzureProfile> profiles = store.get().load();
		for (AzureProfile profile : profiles) {
			if (profile.getId().equals(reference)) {
				return profile;
			}
		}
		List<AzureProfile> byName = profiles.stream()
				.filter(profile -> reference.equalsIgnoreCase(profile.displayName())
						|| reference.equalsIgnoreCase(profile.getName()))
				.toList();
		if (byName.size() == 1) {
			return byName.get(0);
		}
		String names = profiles.stream().map(AzureProfile::displayName).collect(Collectors.joining(", "));
		if (byName.isEmpty()) {
			throw new ActionException("No saved Azure profile '" + reference + "'. Saved profiles: "
					+ (names.isEmpty() ? "none - ask the user to add one in Commander, under Configs → Connections." : names + "."));
		}
		throw new ActionException("'" + reference + "' matches " + byName.size()
				+ " saved profiles; use the id from azure.profiles.list instead.");
	}

	/** The container named, or the profile's own container when none is. */
	private static String container(AzureProfile profile, String container) throws ActionException {
		if (container != null) {
			return container;
		}
		if (profile.isContainerScoped()) {
			return profile.getContainer();
		}
		throw new ActionException("Missing argument 'container': profile " + profile.displayName()
				+ " is not tied to one container. Use azure.containers.list to see its containers.");
	}

	private static String key(Map<String, Object> args, String name) throws ActionException {
		String key = text(args, name, true);
		return key.startsWith("/") ? key.substring(1) : key;
	}

	/** The object's metadata, or {@code null} if there is no such object. */
	private static AzureObjectEntry existing(AzureProfile profile, AzureClient client, String container, String key)
			throws ActionException {
		AzureResult<AzureObjectEntry> head = client.headObject(container, key);
		if (head.isOk()) {
			if (head.orNull().folder()) {
				throw new ActionException("az://" + container + "/" + key + " is a folder, not a blob.");
			}
			return head.orNull();
		}
		if (head.errorOrNull() instanceof AzureError.NoSuchKey) {
			return null;
		}
		throw failure(profile, head.errorOrNull(), "az://" + container + "/" + key);
	}

	private static byte[] readAll(AzureProfile profile, AzureClient client, String container, String key)
			throws ActionException, IOException {
		AzureResult<InputStream> opened = client.openObject(container, key);
		if (!opened.isOk()) {
			throw failure(profile, opened.errorOrNull(), "az://" + container + "/" + key);
		}
		try (InputStream in = opened.orNull()) {
			return in.readAllBytes();
		}
	}

	private static ActionException notFound(String container, String key) {
		return new ActionException("No blob az://" + container + "/" + key + ". Keys are full paths inside the container; "
				+ "use azure.list to see what there is.");
	}

	/** An Azure error as a message for the caller, with a next step where there is an obvious one. */
	private static ActionException failure(AzureProfile profile, AzureError error, String what) {
		if (error == null) {
			return new ActionException("The request failed for an unknown reason.");
		}
		String hint = switch (error) {
			case AzureError.NoSuchContainer ignored -> " Use azure.containers.list to see the containers this profile can reach.";
			case AzureError.NotAuthorized ignored -> " Ask the user to check the profile's credentials in Commander, under Configs → Connections.";
			case AzureError.CredentialsUnavailable ignored -> " Ask the user to open the profile in the Azure panel once.";
			default -> "";
		};
		return new ActionException(profile.displayName() + (what == null ? "" : " (" + what + ")") + ": "
				+ error.describe() + hint);
	}

	private static String timestamp(long epochMillis) {
		return epochMillis <= 0 ? null : Instant.ofEpochMilli(epochMillis).toString();
	}

	private static void checkCancelled(NuclrPluginCallback callback, String message) throws ActionException {
		if (callback.isCancelled()) {
			throw new ActionException(message);
		}
	}

	private static String describe(Exception e) {
		String message = e.getMessage();
		return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
	}

	static String text(Map<String, Object> args, String name, boolean required) throws ActionException {
		Object value = args.get(name);
		if (value instanceof String text && !text.isBlank()) {
			return text;
		}
		if (value != null && !(value instanceof String)) {
			throw new ActionException("Argument '" + name + "' must be a string.");
		}
		if (required) {
			throw new ActionException("Missing argument '" + name + "'.");
		}
		return null;
	}

	static int integer(Map<String, Object> args, String name, int defaultValue, int min, int max)
			throws ActionException {
		Object value = args.get(name);
		if (value == null) {
			return defaultValue;
		}
		if (!(value instanceof Number number) || number.doubleValue() != Math.rint(number.doubleValue())) {
			throw new ActionException("Argument '" + name + "' must be a whole number.");
		}
		long whole = number.longValue();
		if (whole < min || whole > max) {
			throw new ActionException("Argument '" + name + "' must be between " + min + " and " + max + ".");
		}
		return (int) whole;
	}

	static boolean flag(Map<String, Object> args, String name, boolean defaultValue) throws ActionException {
		Object value = args.get(name);
		if (value == null) {
			return defaultValue;
		}
		if (!(value instanceof Boolean bool)) {
			throw new ActionException("Argument '" + name + "' must be true or false.");
		}
		return bool;
	}

	/** A failure whose message is meant for the caller as it stands. */
	static final class ActionException extends Exception {

		private static final long serialVersionUID = 1L;

		ActionException(String message) {
			super(message);
		}

		ActionException(String message, Throwable cause) {
			super(message, cause);
		}
	}

}
