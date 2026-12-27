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
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import dev.nuclr.platform.plugin.NuclrResource;
import dev.nuclr.plugin.core.panel.azure.api.AzureContainerEntry;
import dev.nuclr.plugin.core.panel.azure.api.AzureClient;
import dev.nuclr.plugin.core.panel.azure.api.AzureObjectEntry;
import dev.nuclr.plugin.core.panel.azure.api.AzureResult;
import dev.nuclr.plugin.core.panel.azure.auth.AzureProfile;
import lombok.extern.slf4j.Slf4j;

/**
 * The virtual, path-less resource behind every row of the Azure panel.
 *
 * <p>There are six kinds, matching the levels the panel navigates: the {@code Azure} root that lists
 * saved profiles, one entry per profile, a container, a folder inside a container (an object-key prefix),
 * a leaf object, and two synthetic rows - "load more" for a listing that ran past its page, and a
 * search-results container.
 *
 * <p>Every one carries {@link #MARKER} so {@link AzureFilePanelPlugin#supports} can claim it, and every
 * one has a {@code null} {@link #getPath() path}. That absence is deliberate and load-bearing: it
 * keeps the local filesystem plugin from claiming these rows, and it is what routes navigation back
 * here. An object stays path-less even after its bytes are sitting in a local temporary file, so
 * pressing Enter still opens it through this plugin rather than handing the temporary file to a
 * desktop application.
 */
@Slf4j
public final class AzureResource extends NuclrResource {

	private static final long serialVersionUID = 1L;

	/** Metadata flag marking a resource as belonging to the Azure panel. */
	static final String MARKER = "nuclr.azure.panel";

	/** Metadata key naming which kind of resource this is. */
	static final String KIND = "nuclr.azure.kind";

	static final String KIND_ROOT = "root";
	static final String KIND_PROFILE = "profile";
	static final String KIND_CONTAINER = "container";
	static final String KIND_OBJECT_DIR = "object-dir";
	static final String KIND_OBJECT = "object";
	static final String KIND_LOAD_MORE = "load-more";
	static final String KIND_SEARCH_RESULTS = "search-results";

	/** Metadata: the owning connection profile's id, carried by everything below the root. */
	static final String PROFILE_ID = "nuclr.azure.profileId";

	/** Metadata: the container name, on container, folder, object and load-more resources. */
	static final String CONTAINER = "nuclr.azure.container";

	/** Metadata: the object-key prefix, on container, folder and load-more resources. */
	static final String PREFIX = "nuclr.azure.prefix";

	/** Metadata: the full object key, on object resources. */
	static final String OBJECT_KEY = "nuclr.azure.objectKey";

	/** Metadata: the continuation token a load-more row resumes from. */
	static final String CONTINUATION = "nuclr.azure.continuation";

	/** Metadata on a search-results root: the hits, the panel title, and where the search started. */
	private static final String SEARCH_HITS = "nuclr.azure.search.hits";
	private static final String SEARCH_TITLE = "nuclr.azure.search.title";
	private static final String SEARCH_ORIGIN = "nuclr.azure.search.origin";

	/** Stable identifier of the single Azure root mount. */
	public static final String ROOT_UUID = "az://";

	/** Columns for the profile list at the root. */
	public static final List<String> PROFILE_COLUMNS = List.of("Name", "Location", "Authentication");

	/** Columns for the container list inside a profile. */
	public static final List<String> CONTAINER_COLUMNS = List.of("Name", "Modified");

	/** Columns for an object listing inside a container. */
	public static final List<String> OBJECT_COLUMNS = List.of("Name", "Size", "Modified", "Access tier");

	private static final DateTimeFormatter DISPLAY_STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

	private static final LocalDateTime EPOCH = LocalDateTime.ofEpochSecond(0, 0, ZoneOffset.UTC);

	private AzureResource() {
		super(null);
		getMetadata().put(MARKER, Boolean.TRUE);
		// Non-null timestamps so the panel's date sort comparators never trip over a virtual row.
		setCreatedDateTime(EPOCH);
		setLastModifiedDateTime(EPOCH);
		setLastAccessDateTime(EPOCH);
	}

	// -------------------------------------------------------------------------
	// Factories
	// -------------------------------------------------------------------------

	/**
	 * The single Azure root - the mount shown in the Alt+F1 / Alt+F2 drive selector, which lists the
	 * saved connection profiles.
	 *
	 * @return the root resource
	 */
	public static AzureResource root() {
		AzureResource resource = new AzureResource();
		resource.setUuid(ROOT_UUID);
		resource.setFullPath(ROOT_UUID);
		resource.setFolder(true);
		resource.getMetadata().put(KIND, KIND_ROOT);
		resource.rename("Azure");
		return resource;
	}

	/**
	 * The synthetic {@code ..} entry leading from a profile back to the profile list.
	 *
	 * @return the parent navigation resource
	 */
	public static AzureResource parentToRoot() {
		AzureResource resource = root();
		resource.rename("..");
		return resource;
	}

	/**
	 * One saved connection profile, shown at the root and navigable into its containers.
	 *
	 * @param profile the profile
	 * @return the profile row
	 */
	public static AzureResource profile(AzureProfile profile) {
		AzureResource resource = profileRef(profile.getId());
		resource.rename(profile.displayName());
		resource.getMetadata().put("Location", profile.address());
		resource.getMetadata().put("Authentication", profile.describeAuth());
		return resource;
	}

	/**
	 * A bare reference to a profile by id, used as the panel's current location and as the
	 * {@code ..} target coming back from a container.
	 *
	 * @param profileId the profile id
	 * @return the profile reference
	 */
	public static AzureResource profileRef(String profileId) {
		AzureResource resource = new AzureResource();
		resource.setUuid(ROOT_UUID + "profile/" + profileId);
		resource.setFullPath(resource.getUuid());
		resource.setFolder(true);
		resource.getMetadata().put(KIND, KIND_PROFILE);
		resource.getMetadata().put(PROFILE_ID, profileId);
		resource.rename(profileId);
		return resource;
	}

	/**
	 * The synthetic {@code ..} entry leading from a container listing back to the container list.
	 *
	 * @param profileId the owning profile id
	 * @return the parent navigation resource
	 */
	public static AzureResource parentToProfile(String profileId) {
		AzureResource resource = profileRef(profileId);
		resource.rename("..");
		return resource;
	}

	/**
	 * A container row, navigable into its contents.
	 *
	 * @param profileId the owning profile id
	 * @param container    the container
	 * @return the container row
	 */
	public static AzureResource container(String profileId, AzureContainerEntry container) {
		AzureResource resource = containerRef(profileId, container.name());
		resource.getMetadata().put("Modified", formatTimestamp(container.modified()));
		return resource;
	}

	/**
	 * A bare reference to a container root.
	 *
	 * @param profileId the owning profile id
	 * @param container    the container name
	 * @return the container reference
	 */
	public static AzureResource containerRef(String profileId, String container) {
		AzureResource resource = new AzureResource();
		resource.setUuid(ROOT_UUID + profileId + '/' + container);
		resource.setFullPath("az://" + container);
		resource.setFolder(true);
		resource.getMetadata().put(KIND, KIND_CONTAINER);
		resource.getMetadata().put(PROFILE_ID, profileId);
		resource.getMetadata().put(CONTAINER, container);
		resource.getMetadata().put(PREFIX, "");
		resource.rename(container);
		resource.getMetadata().put("Modified", "-");
		return resource;
	}

	/**
	 * A folder inside a container, identified by an object-key prefix. Used for sub-folders, for the
	 * panel's current location, and for the {@code ..} row.
	 *
	 * @param profileId   the owning profile id
	 * @param container      the container name
	 * @param prefix      the key prefix, ending in {@code /}, or {@code ""} for the container root
	 * @param displayName the label to show
	 * @return the folder row
	 */
	public static AzureResource objectDir(String profileId, String container, String prefix, String displayName) {
		AzureResource resource = new AzureResource();
		resource.setUuid(ROOT_UUID + profileId + '/' + container + '/' + prefix);
		resource.setFullPath("az://" + container + '/' + prefix);
		resource.setFolder(true);
		resource.getMetadata().put(KIND, KIND_OBJECT_DIR);
		resource.getMetadata().put(PROFILE_ID, profileId);
		resource.getMetadata().put(CONTAINER, container);
		resource.getMetadata().put(PREFIX, prefix);
		resource.rename(displayName);
		resource.getMetadata().put("Size", "-");
		resource.getMetadata().put("Modified", "-");
		resource.getMetadata().put("Access tier", "-");
		return resource;
	}

	/**
	 * A leaf object row.
	 *
	 * @param profileId the owning profile id
	 * @param container    the container name
	 * @param entry     the object as the listing reported it
	 * @return the object row
	 */
	public static AzureResource object(String profileId, String container, AzureObjectEntry entry) {
		AzureResource resource = new AzureResource();
		resource.setUuid(ROOT_UUID + profileId + '/' + container + '/' + entry.key());
		resource.setFullPath("az://" + container + '/' + entry.key());
		resource.setFolder(false);
		resource.getMetadata().put(KIND, KIND_OBJECT);
		resource.getMetadata().put(PROFILE_ID, profileId);
		resource.getMetadata().put(CONTAINER, container);
		resource.getMetadata().put(OBJECT_KEY, entry.key());
		resource.rename(entry.name());
		resource.setLength(Math.max(entry.size(), 0));
		if (entry.lastModified() > 0) {
			LocalDateTime modified = LocalDateTime.ofInstant(
					java.time.Instant.ofEpochMilli(entry.lastModified()), ZoneId.systemDefault());
			resource.setLastModifiedDateTime(modified);
			resource.setCreatedDateTime(modified);
		}
		resource.getMetadata().put("Size", formatSize(entry.size()));
		resource.getMetadata().put("Modified", formatTimestamp(entry.lastModified()));
		resource.getMetadata().put("Access tier",
				entry.accessTier() == null || entry.accessTier().isBlank() ? "-" : entry.accessTier());
		return resource;
	}

	/**
	 * The {@code ..} target for an object listing: the parent prefix, or the container list when
	 * already at the container root.
	 *
	 * @param profileId the owning profile id
	 * @param container    the container name
	 * @param prefix    the prefix currently open
	 * @return the parent navigation resource
	 */
	public static AzureResource objectParent(String profileId, String container, String prefix) {
		if (prefix == null || prefix.isEmpty()) {
			return parentToProfile(profileId);
		}
		return objectDir(profileId, container, parentPrefix(prefix), "..");
	}

	/**
	 * The synthetic row that fetches the next page of the listing it sits at the end of.
	 *
	 * @param profileId    the owning profile id
	 * @param container       the container name
	 * @param prefix       the prefix being listed
	 * @param continuation the continuation token to resume from
	 * @return the load-more row
	 */
	public static AzureResource loadMore(String profileId, String container, String prefix, String continuation) {
		AzureResource resource = new AzureResource();
		resource.setUuid(ROOT_UUID + profileId + '/' + container + '/' + prefix + " load-more");
		resource.setFullPath(resource.getUuid());
		resource.setFolder(true);
		resource.getMetadata().put(KIND, KIND_LOAD_MORE);
		resource.getMetadata().put(PROFILE_ID, profileId);
		resource.getMetadata().put(CONTAINER, container);
		resource.getMetadata().put(PREFIX, prefix);
		resource.getMetadata().put(CONTINUATION, continuation);
		resource.rename(tr("listing.load.more"));
		resource.getMetadata().put("Size", "-");
		resource.getMetadata().put("Modified", "-");
		resource.getMetadata().put("Access tier", "-");
		return resource;
	}

	/**
	 * A synthetic search-results folder whose children are the given hits rather than a real
	 * listing. Navigating to it shows the results as a temporary panel; {@code ..} returns to
	 * {@code origin}.
	 *
	 * @param hits   the matching resources
	 * @param title  the panel title
	 * @param origin the folder the search started from
	 * @return the search-results root
	 */
	public static AzureResource searchResults(List<NuclrResource> hits, String title, NuclrResource origin) {
		AzureResource resource = new AzureResource();
		String label = title == null || title.isBlank() ? tr("search.results.default") : title;
		resource.setUuid(ROOT_UUID + "search/" + UUID.randomUUID());
		resource.setFullPath(resource.getUuid());
		resource.setFolder(true);
		resource.getMetadata().put(KIND, KIND_SEARCH_RESULTS);
		resource.getMetadata().put(SEARCH_HITS, new ArrayList<>(hits));
		resource.getMetadata().put(SEARCH_TITLE, label);
		if (origin != null) {
			resource.getMetadata().put(SEARCH_ORIGIN, origin);
		}
		resource.rename(label);
		return resource;
	}

	// -------------------------------------------------------------------------
	// Content
	// -------------------------------------------------------------------------

	/**
	 * Stream this object's content.
	 *
	 * <p>The object is downloaded to a local temporary file on first access and served from
	 * {@link AzureTempFiles} afterwards. The temporary file is deliberately <b>not</b> adopted as this
	 * resource's {@link #getPath() path}: staying path-less is what keeps the resource routed to
	 * this plugin, so Enter opens it here rather than handing the download to the desktop. The
	 * host's own quick-view providers select by {@link #getName() name} and read through this
	 * stream, so no Azure-specific viewer is needed.
	 *
	 * @param options open options passed through to the local file
	 * @return the object's content
	 * @throws Exception if the object cannot be downloaded
	 */
	@Override
	public InputStream openInputStream(OpenOption... options) throws Exception {
		if (!KIND_OBJECT.equals(getMetadata().get(KIND))) {
			return super.openInputStream(options);
		}
		return Files.newInputStream(materialize(), options);
	}

	/**
	 * Download this object once and return the local file backing it.
	 *
	 * @return the local file holding the object's bytes
	 * @throws IOException if the object cannot be downloaded
	 */
	public synchronized Path materialize() throws IOException {

		String profileId = profileId(this);
		String container = containerName(this);
		String key = objectKey(this);
		if (profileId == null || container == null || key == null) {
			throw new IOException(tr("download.not.object", getName()));
		}

		String cacheKey = AzureTempFiles.cacheKey(profileId, container, key);
		Path cached = AzureTempFiles.cached(cacheKey);
		if (cached != null) {
			return cached;
		}

		AzureClient client = AzureClients.byProfileId(profileId);
		if (client == null) {
			throw new IOException(tr("download.connection.gone", getName()));
		}

		long startNanos = System.nanoTime();
		Path temp = Files.createTempFile("nuclr-azure-", "-" + AzureTempFiles.sanitize(getName()));
		AzureResult<Long> result = client.downloadToFile(container, key, temp, null, null);
		if (!result.isOk()) {
			Files.deleteIfExists(temp);
			throw new IOException(tr("download.failed", "az://" + container + '/' + key,
					result.errorOrNull().display()));
		}

		AzureTempFiles.register(cacheKey, temp);
		log.info("Downloaded az://{}/{} for viewing in {} ms", container, key,
				(System.nanoTime() - startNanos) / 1_000_000L);
		return temp;
	}

	// -------------------------------------------------------------------------
	// Predicates and accessors
	// -------------------------------------------------------------------------

	/**
	 * Whether a resource belongs to this panel.
	 *
	 * @param resource any resource
	 * @return {@code true} when the Azure panel owns it
	 */
	public static boolean isAzureResource(NuclrResource resource) {
		return resource != null
				&& resource.getPath() == null
				&& Boolean.TRUE.equals(resource.getMetadata().get(MARKER));
	}

	/**
	 * Whether this is the Azure root (the profile list).
	 *
	 * @param resource the resource
	 * @return {@code true} for the root
	 */
	public static boolean isRoot(NuclrResource resource) {
		return isKind(resource, KIND_ROOT);
	}

	/**
	 * Whether this is a connection profile entry.
	 *
	 * @param resource the resource
	 * @return {@code true} for a profile
	 */
	public static boolean isProfile(NuclrResource resource) {
		return isKind(resource, KIND_PROFILE);
	}

	/**
	 * Whether this is a container root.
	 *
	 * @param resource the resource
	 * @return {@code true} for a container
	 */
	public static boolean isContainer(NuclrResource resource) {
		return isKind(resource, KIND_CONTAINER);
	}

	/**
	 * Whether this is a folder inside a container.
	 *
	 * @param resource the resource
	 * @return {@code true} for an object-key prefix
	 */
	public static boolean isObjectDir(NuclrResource resource) {
		return isKind(resource, KIND_OBJECT_DIR);
	}

	/**
	 * Whether this is a leaf object.
	 *
	 * @param resource the resource
	 * @return {@code true} for an object
	 */
	public static boolean isObject(NuclrResource resource) {
		return isKind(resource, KIND_OBJECT);
	}

	/**
	 * Whether this is the synthetic "load more" row.
	 *
	 * @param resource the resource
	 * @return {@code true} for a load-more row
	 */
	public static boolean isLoadMore(NuclrResource resource) {
		return isKind(resource, KIND_LOAD_MORE);
	}

	/**
	 * Whether this is a search-results container.
	 *
	 * @param resource the resource
	 * @return {@code true} for search results
	 */
	public static boolean isSearchResults(NuclrResource resource) {
		return isKind(resource, KIND_SEARCH_RESULTS);
	}

	/**
	 * Whether this resource is somewhere inside a container - a container root or a folder in one.
	 *
	 * @param resource the resource
	 * @return {@code true} when object operations apply
	 */
	public static boolean isInsideContainer(NuclrResource resource) {
		return isContainer(resource) || isObjectDir(resource);
	}

	/**
	 * The owning profile id.
	 *
	 * @param resource the resource
	 * @return the profile id, or {@code null}
	 */
	public static String profileId(NuclrResource resource) {
		return metaString(resource, PROFILE_ID);
	}

	/**
	 * The container name.
	 *
	 * @param resource the resource
	 * @return the container name, or {@code null}
	 */
	public static String containerName(NuclrResource resource) {
		return metaString(resource, CONTAINER);
	}

	/**
	 * The object-key prefix of a container, folder or load-more resource.
	 *
	 * @param resource the resource
	 * @return the prefix, never {@code null}
	 */
	public static String objectPrefix(NuclrResource resource) {
		String prefix = metaString(resource, PREFIX);
		return prefix == null ? "" : prefix;
	}

	/**
	 * The full object key of an object resource.
	 *
	 * @param resource the resource
	 * @return the key, or {@code null}
	 */
	public static String objectKey(NuclrResource resource) {
		return metaString(resource, OBJECT_KEY);
	}

	/**
	 * The continuation token a load-more row resumes from.
	 *
	 * @param resource the resource
	 * @return the token, or {@code null}
	 */
	public static String continuation(NuclrResource resource) {
		return metaString(resource, CONTINUATION);
	}

	/**
	 * The hits carried by a search-results container.
	 *
	 * @param resource the search-results resource
	 * @return the hits, never {@code null}
	 */
	@SuppressWarnings("unchecked")
	public static List<NuclrResource> searchHits(NuclrResource resource) {
		Object value = resource == null ? null : resource.getMetadata().get(SEARCH_HITS);
		return value instanceof List<?> list ? (List<NuclrResource>) list : List.of();
	}

	/**
	 * The title of a search-results container.
	 *
	 * @param resource the search-results resource
	 * @return the title
	 */
	public static String searchTitle(NuclrResource resource) {
		String title = metaString(resource, SEARCH_TITLE);
		return title == null ? tr("search.results.default") : title;
	}

	/**
	 * The folder a search started from.
	 *
	 * @param resource the search-results resource
	 * @return the origin folder, or {@code null}
	 */
	public static NuclrResource searchOrigin(NuclrResource resource) {
		Object value = resource == null ? null : resource.getMetadata().get(SEARCH_ORIGIN);
		return value instanceof NuclrResource origin ? origin : null;
	}

	// -------------------------------------------------------------------------
	// Key helpers
	// -------------------------------------------------------------------------

	/**
	 * The parent of a prefix: {@code "a/b/c/"} becomes {@code "a/b/"}, and {@code "a/"} becomes
	 * {@code ""}.
	 *
	 * @param prefix the prefix
	 * @return the parent prefix
	 */
	public static String parentPrefix(String prefix) {
		if (prefix == null || prefix.isEmpty()) {
			return "";
		}
		String trimmed = prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
		int slash = trimmed.lastIndexOf('/');
		return slash < 0 ? "" : trimmed.substring(0, slash + 1);
	}

	/**
	 * The prefix an object key sits in: {@code "a/b/c.txt"} becomes {@code "a/b/"}.
	 *
	 * @param key the object key
	 * @return the containing prefix
	 */
	public static String keyPrefix(String key) {
		if (key == null) {
			return "";
		}
		int slash = key.lastIndexOf('/');
		return slash < 0 ? "" : key.substring(0, slash + 1);
	}

	/**
	 * The label for a folder: the container name at the root, otherwise the last segment with its
	 * trailing slash.
	 *
	 * @param container the container name
	 * @param prefix the prefix
	 * @return the display label
	 */
	public static String folderLabel(String container, String prefix) {
		if (prefix == null || prefix.isEmpty()) {
			return container;
		}
		return AzureObjectEntry.lastSegment(prefix) + "/";
	}

	// -------------------------------------------------------------------------
	// Formatting
	// -------------------------------------------------------------------------

	/**
	 * Format a byte count the way the panel shows sizes.
	 *
	 * @param bytes the size, or a negative value when unknown
	 * @return the formatted size
	 */
	public static String formatSize(long bytes) {
		if (bytes < 0) {
			return "-";
		}
		if (bytes < 1024) {
			return bytes + " B";
		}
		String[] units = {"KB", "MB", "GB", "TB", "PB"};
		double value = bytes;
		int unit = -1;
		do {
			value /= 1024.0;
			unit++;
		} while (value >= 1024 && unit < units.length - 1);
		return String.format(Locale.ROOT, "%.1f %s", value, units[unit]);
	}

	/**
	 * Format an epoch-millisecond timestamp for display.
	 *
	 * @param epochMillis the timestamp, or a negative value when unknown
	 * @return the formatted timestamp
	 */
	public static String formatTimestamp(long epochMillis) {
		if (epochMillis <= 0) {
			return "-";
		}
		return DISPLAY_STAMP.format(
				LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault()));
	}

	/** Set the name and keep the "Name" display column in sync with it. */
	private void rename(String newName) {
		setName(newName);
		getMetadata().put("Name", newName);
	}

	private static boolean isKind(NuclrResource resource, String kind) {
		return resource != null && kind.equals(resource.getMetadata().get(KIND));
	}

	private static String metaString(NuclrResource resource, String key) {
		if (resource == null) {
			return null;
		}
		Object value = resource.getMetadata().get(key);
		return value == null ? null : value.toString();
	}
}
