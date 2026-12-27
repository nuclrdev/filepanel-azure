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

import static dev.nuclr.plugin.core.panel.azure.Messages.tr;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import dev.nuclr.plugin.core.panel.azure.AzureError;
import dev.nuclr.plugin.core.panel.azure.api.AzureClient;
import dev.nuclr.plugin.core.panel.azure.api.AzureResult;
import dev.nuclr.plugin.core.panel.azure.auth.AzureProfile;
import dev.nuclr.platform.plugin.NuclrResource;

/**
 * Azure as one of Commander's share destinations: the files go into a container of the user's, under a
 * folder of their own, and each gets a read-only link (a shared access signature) that works until it expires. Nothing is
 * made public; the container's own settings stay as they are.
 */
public final class AzureShare {

	/** Commander's Share action, run on the template once its secret check is done. */
	public static final String SHARE_FILES = "share.files";
	/** Commander's share popup asks what sharing the selection here would mean. */
	public static final String SHARE_DESCRIBE = "share.describe";
	/** {@link #SHARE_FILES} data: the window to open over. */
	public static final String OWNER_KEY = "owner";

	static final String DESCRIPTION_KEY = "share.description";
	static final String DETAILS_KEY = "share.details";
	static final String WARNING_KEY = "share.warning";
	static final String UNAVAILABLE_KEY = "share.unavailable";

	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);
	private static final String ALPHABET = "abcdefghijkmnpqrstuvwxyz23456789";
	private static final SecureRandom RANDOM = new SecureRandom();

	/** How long a link lasts; a link signed after a Microsoft Entra sign-in cannot outlive seven days. */
	public enum Expiry {
		HOUR(Duration.ofHours(1)), DAY(Duration.ofDays(1)), WEEK(Duration.ofDays(7));

		private final Duration duration;

		Expiry(Duration duration) {
			this.duration = duration;
		}

		public Duration duration() {
			return duration;
		}

		/** The words for it, as the user picks it. */
		public String label() {
			return tr("share.expiry." + name().toLowerCase(java.util.Locale.ROOT));
		}
	}

	/** One file to upload. */
	public record Item(String name, long size, AzureClient.BodySource body) {
	}

	/** One shared file and its link. */
	public record Link(String name, URI uri) {
	}

	/**
	 * What was shared.
	 *
	 * @param links one per file
	 */
	public record Shared(List<Link> links) {

		/** The links, one per line, as they go on the clipboard. */
		public String text() {
			var out = new StringBuilder();
			for (var link : links) {
				out.append(link.uri()).append(System.lineSeparator());
			}
			return out.toString().strip();
		}
	}

	/** Byte progress over the whole share. */
	public interface Progress {
		void update(String name, long done, long total);
	}

	private AzureShare() {
	}

	/**
	 * What sharing these resources to Azure would mean, for Commander's share popup. Answered from
	 * what is known here, never the network: the popup waits two seconds at most.
	 *
	 * @param resources the selection
	 * @param profiles  how many Azure connections there are
	 */
	public static Map<String, Object> describe(List<NuclrResource> resources, int profiles) {
		var out = new LinkedHashMap<String, Object>();
		out.put(DESCRIPTION_KEY, tr("share.describe.text"));
		out.put(DETAILS_KEY, List.of(tr("share.describe.container"), tr("share.describe.days"), tr("share.describe.stay")));
		if (profiles == 0) {
			out.put(UNAVAILABLE_KEY, tr("share.describe.no.profile"));
			return out;
		}
		int folders = 0;
		int files = 0;
		for (var resource : resources == null ? List.<NuclrResource>of() : resources) {
			if (resource == null) {
				continue;
			}
			if (resource.isFolder()) {
				folders++;
			} else {
				files++;
			}
		}
		if (files == 0 && folders > 0) {
			out.put(UNAVAILABLE_KEY, tr("share.describe.only.folders"));
		} else if (folders > 0) {
			out.put(WARNING_KEY, tr("share.describe.folders", folders));
		}
		return out;
	}

	/** The files of a selection; folders are left out. */
	public static List<Item> items(List<NuclrResource> resources) {
		var out = new ArrayList<Item>();
		var names = new java.util.HashSet<String>();
		for (var resource : resources == null ? List.<NuclrResource>of() : resources) {
			if (resource == null || resource.isFolder()) {
				continue;
			}
			String name = unique(safeName(resource), names);
			long size = size(resource);
			out.add(new Item(name, size, () -> open(resource)));
		}
		return out;
	}

	/**
	 * A folder of this share's own, so nothing already in the container is overwritten: under the
	 * profile's prefix, {@code shared/<day>-<six letters>/}.
	 */
	public static String folder(AzureProfile profile, Instant now) {
		var random = new StringBuilder();
		for (int i = 0; i < 6; i++) {
			random.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
		}
		String prefix = profile == null ? "" : profile.effectivePrefix();
		return prefix + "shared/" + DAY.format(now) + "-" + random + "/";
	}

	/** A folder as the user typed it: no leading slash, one trailing slash, or none at the root. */
	public static String normaliseFolder(String folder) {
		String out = folder == null ? "" : folder.trim().replace('\\', '/');
		while (out.startsWith("/")) {
			out = out.substring(1);
		}
		return out.isEmpty() || out.endsWith("/") ? out : out + "/";
	}

	/**
	 * Upload every item and issue a link to each.
	 *
	 * @return the links, or the first failure; {@link AzureError.Cancelled} when cancelled
	 */
	public static AzureResult<Shared> share(AzureClient client, String container, String folder, List<Item> items,
			Duration expires, Progress progress, BooleanSupplier cancelled) {
		long total = 0;
		for (var item : items) {
			total += Math.max(0, item.size());
		}
		long[] done = { 0 };
		long all = total;
		var links = new ArrayList<Link>();
		for (var item : items) {
			if (cancelled.getAsBoolean()) {
				return AzureResult.err(new AzureError.Cancelled());
			}
			String key = folder + item.name();
			long before = done[0];
			var uploaded = client.upload(container, key, item.body(), item.size(),
					(transferred, size) -> {
						done[0] = before + transferred;
						progress.update(item.name(), done[0], all);
					}, cancelled);
			if (!uploaded.isOk()) {
				return uploaded.propagate();
			}
			done[0] = before + Math.max(0, item.size());
			var link = client.sasLink(container, key, expires);
			if (!link.isOk()) {
				return link.propagate();
			}
			links.add(new Link(item.name(), link.orNull().uri()));
		}
		return AzureResult.ok(new Shared(List.copyOf(links)));
	}

	private static String safeName(NuclrResource resource) {
		String name = resource.getName();
		if ((name == null || name.isBlank()) && resource.getPath() != null && resource.getPath().getFileName() != null) {
			name = resource.getPath().getFileName().toString();
		}
		if (name == null || name.isBlank()) {
			name = "file";
		}
		// A name is one key segment: no folders of its own.
		return name.replace('\\', '_').replace('/', '_');
	}

	private static String unique(String name, java.util.Set<String> taken) {
		String candidate = name;
		int dot = name.lastIndexOf('.');
		String stem = dot > 0 ? name.substring(0, dot) : name;
		String ext = dot > 0 ? name.substring(dot) : "";
		for (int i = 2; !taken.add(candidate); i++) {
			candidate = stem + " (" + i + ")" + ext;
		}
		return candidate;
	}

	/** The size when it can be known; a resource without a path may say 0 and not mean it. */
	private static long size(NuclrResource resource) {
		if (resource.getPath() != null) {
			try {
				return Files.size(resource.getPath());
			} catch (IOException | UnsupportedOperationException e) {
				return -1;
			}
		}
		return resource.getLength() > 0 ? resource.getLength() : -1;
	}

	private static InputStream open(NuclrResource resource) throws IOException {
		if (resource.getPath() != null) {
			try {
				return Files.newInputStream(resource.getPath());
			} catch (UnsupportedOperationException e) {
				// A path on a file system that cannot be read this way; ask the resource instead.
			}
		}
		try {
			return resource.openInputStream();
		} catch (IOException e) {
			throw e;
		} catch (Exception e) {
			throw new IOException(e.getMessage(), e);
		}
	}
}
