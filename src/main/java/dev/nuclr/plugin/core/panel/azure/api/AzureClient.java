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

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import javax.xml.stream.XMLStreamException;

import dev.nuclr.plugin.core.panel.azure.AzureError;
import dev.nuclr.plugin.core.panel.azure.auth.AzureCli;
import dev.nuclr.plugin.core.panel.azure.auth.AzureCredentials;
import dev.nuclr.plugin.core.panel.azure.auth.AzureProfile;
import dev.nuclr.plugin.core.panel.azure.auth.CredentialsResolver;
import lombok.extern.slf4j.Slf4j;

/**
 * The Blob Storage REST client behind the panel: listing, transfer, copy and delete, spoken directly
 * to the service over HTTPS.
 *
 * <p>One instance serves one {@link AzureProfile}. It owns nothing expensive - the {@link HttpClient}
 * is shared process-wide so connections and TLS sessions are pooled across panels and operations,
 * which is what makes a second quick view of a neighbouring blob feel instant.
 *
 * <p>A request is authorised in whichever way the profile's credentials call for: signed with the
 * account key ({@link SharedKey}), sent with a Microsoft Entra bearer token, or carrying a shared
 * access signature in its query. One retry is built into every call, because it is routine rather
 * than exceptional: a token can expire mid-session and a key can be rotated, so a rejection makes
 * the client drop the cached credentials, resolve fresh ones, and try once more - the user only
 * sees a prompt when re-resolution actually needs one.
 *
 * <p>Bodies are streamed in both directions, so a blob of any size transfers without being held in
 * memory. Uploads above {@value #BLOCK_THRESHOLD_BYTES} bytes are sent as blocks and then committed,
 * which keeps each request small enough to retry and is the only way past the single-request limit.
 */
@Slf4j
public final class AzureClient {

	/** Shared across every profile and panel: pooled connections, warm TLS. */
	private static final HttpClient HTTP = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(15))
			.followRedirects(HttpClient.Redirect.NEVER)
			.build();

	/** The REST API version every request asks for. */
	static final String API_VERSION = "2021-08-06";

	private static final DateTimeFormatter HTTP_DATE =
			DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC);

	private static final Duration LIST_TIMEOUT = Duration.ofSeconds(60);

	private static final Duration TRANSFER_TIMEOUT = Duration.ofMinutes(30);

	private static final Duration SHORT_TIMEOUT = Duration.ofSeconds(30);

	private static final int BUFFER_BYTES = 256 * 1024;

	/** Uploads larger than this, or of unknown length, are sent as blocks rather than a single PUT. */
	static final long BLOCK_THRESHOLD_BYTES = 64L * 1024 * 1024;

	/** Block size for block uploads; grown when the blob would need more than 50,000 blocks. */
	static final long BLOCK_BYTES = 16L * 1024 * 1024;

	/** Blob Storage permits at most this many blocks in one blob. */
	private static final int MAX_BLOCKS = 50_000;

	/** How many blobs one listing page requests. */
	private static final int PAGE_SIZE = 1000;

	/** How many container pages are followed before the listing is cut short. */
	private static final int MAX_CONTAINER_PAGES = 20;

	/** How many keys {@link #deleteObjects} takes at once. */
	public static final int DELETE_BATCH_SIZE = 256;

	/** How many deletes of one batch are in flight together. */
	private static final int DELETE_PARALLELISM = 16;

	/** How long a link's start is backdated, so a reader whose clock runs slow is not refused. */
	private static final long CLOCK_SKEW_SECONDS = 5 * 60;

	private final AzureProfile profile;

	private final CredentialsResolver resolver;

	private final AzureEndpoint endpoint;

	/** The last user delegation key, reused while it covers the links being issued. */
	private volatile CachedDelegationKey delegationKey;

	private record CachedDelegationKey(Sas.UserDelegationKey key, Instant start, Instant expiry) {}

	/**
	 * Create a client for one profile.
	 *
	 * @param profile  the connection profile
	 * @param resolver the credential resolver to authenticate through
	 */
	public AzureClient(AzureProfile profile, CredentialsResolver resolver) {
		this.profile = profile;
		this.resolver = resolver;
		this.endpoint = new AzureEndpoint(profile);
	}

	/**
	 * The profile this client serves.
	 *
	 * @return the profile
	 */
	public AzureProfile profile() {
		return profile;
	}

	/** Receives running byte counts during a transfer; {@code total} is {@code -1} when unknown. */
	@FunctionalInterface
	public interface ProgressListener {

		/**
		 * Report transfer progress.
		 *
		 * @param transferred bytes moved so far
		 * @param total       the expected total, or {@code -1} when it is not known
		 */
		void onBytes(long transferred, long total);
	}

	/** Supplies a fresh stream of the content to upload, re-opened for each attempt. */
	@FunctionalInterface
	public interface BodySource {

		/**
		 * Open the content.
		 *
		 * @return a fresh stream positioned at the start
		 * @throws IOException if the content cannot be opened
		 */
		InputStream open() throws IOException;
	}

	// -------------------------------------------------------------------------
	// Listing
	// -------------------------------------------------------------------------

	/**
	 * List the containers these credentials can see.
	 *
	 * @return the containers, or an error - commonly {@link AzureError.AccessDenied} for credentials
	 *         that may read one container but not list the account's
	 */
	public AzureResult<List<AzureContainerEntry>> listContainers() {

		var containers = new ArrayList<AzureContainerEntry>();
		String marker = null;

		for (int page = 0; page < MAX_CONTAINER_PAGES; page++) {
			var query = new LinkedHashMap<String, String>();
			query.put("comp", "list");
			if (marker != null) {
				query.put("marker", marker);
			}

			AzureResult<Response> response = execute(
					new Call("GET", null, null, query, Map.of(), Body.empty(), LIST_TIMEOUT), null);
			if (!response.isOk()) {
				return response.propagate();
			}
			try {
				AzureXml.ContainerPage parsed =
						AzureXml.parseListContainers(new ByteArrayInputStream(response.orNull().body()));
				containers.addAll(parsed.containers());
				marker = parsed.nextMarker();
			} catch (XMLStreamException e) {
				return AzureResult.err(new AzureError.RequestFailed(200, "MalformedResponse", e.getMessage()));
			}
			if (marker == null) {
				break;
			}
		}
		return AzureResult.ok(List.copyOf(containers));
	}

	/**
	 * List one page of the immediate children of a prefix.
	 *
	 * <p>Uses a {@code /} delimiter, so the result is the blobs directly under {@code prefix} plus
	 * one folder entry per deeper path - the shape a file panel wants, rather than every blob in the
	 * subtree.
	 *
	 * @param container         the container to list
	 * @param prefix            the name prefix, ending in {@code /}, or {@code ""} for the container root
	 * @param continuationToken the marker from the previous page, or {@code null} for the first page
	 * @return the page of entries and any marker for the page after it
	 */
	public AzureResult<AzureXml.ListPage> listObjects(String container, String prefix, String continuationToken) {
		return listObjects(container, prefix, continuationToken, "/", PAGE_SIZE);
	}

	/**
	 * List one page of blobs, with control over the delimiter - the recursive form (no delimiter) is
	 * what the find and folder-size walks use.
	 *
	 * @param container         the container to list
	 * @param prefix            the name prefix to list under
	 * @param continuationToken the marker from the previous page, or {@code null} for the first page
	 * @param delimiter         {@code "/"} to collapse deeper blobs into folders, or {@code null} to
	 *                          return every blob in the subtree
	 * @param maxKeys           how many blobs to request in this page
	 * @return the page of entries and any marker for the page after it
	 */
	public AzureResult<AzureXml.ListPage> listObjects(String container, String prefix, String continuationToken,
			String delimiter, int maxKeys) {

		String listed = prefix == null ? "" : prefix;

		var query = new LinkedHashMap<String, String>();
		query.put("restype", "container");
		query.put("comp", "list");
		// Metadata is what tells a folder marker from an empty file.
		query.put("include", "metadata");
		query.put("maxresults", String.valueOf(maxKeys));
		if (!listed.isEmpty()) {
			query.put("prefix", listed);
		}
		if (delimiter != null && !delimiter.isEmpty()) {
			query.put("delimiter", delimiter);
		}
		if (continuationToken != null && !continuationToken.isBlank()) {
			query.put("marker", continuationToken);
		}

		AzureResult<Response> response = execute(
				new Call("GET", container, null, query, Map.of(), Body.empty(), LIST_TIMEOUT), null);
		if (!response.isOk()) {
			return response.propagate();
		}

		try {
			return AzureResult.ok(AzureXml.parseListBlobs(
					new ByteArrayInputStream(response.orNull().body()), listed));
		} catch (XMLStreamException e) {
			return AzureResult.err(new AzureError.RequestFailed(200, "MalformedResponse", e.getMessage()));
		}
	}

	/**
	 * Properties of one blob, without fetching it.
	 *
	 * @param container the container
	 * @param key       the blob name
	 * @return the blob's size, last-modified time and tier, or an error
	 */
	public AzureResult<AzureObjectEntry> headObject(String container, String key) {

		AzureResult<Response> response = execute(
				new Call("HEAD", container, key, Map.of(), Map.of(), Body.empty(), SHORT_TIMEOUT), null);
		if (!response.isOk()) {
			return response.propagate();
		}

		Response head = response.orNull();
		if (isFolderMarker(head)) {
			return AzureResult.ok(AzureObjectEntry.folder(key.endsWith("/") ? key : key + "/"));
		}
		return AzureResult.ok(AzureObjectEntry.object(key, head.headerAsLong("content-length", -1),
				AzureXml.parseHttpDate(head.header("last-modified")),
				head.header("x-ms-access-tier"), AzureXml.unquote(head.header("etag"))));
	}

	private static boolean isFolderMarker(Response head) {
		return "true".equalsIgnoreCase(head.header("x-ms-meta-" + AzureXml.FOLDER_METADATA));
	}

	// -------------------------------------------------------------------------
	// Download
	// -------------------------------------------------------------------------

	/**
	 * Download a blob to a local file, overwriting it.
	 *
	 * <p>Streams straight to disk so a blob of any size can be fetched, reporting progress as it
	 * goes and stopping promptly when {@code cancelled} turns true. A cancelled download leaves a
	 * partial file behind, which the caller is expected to discard.
	 *
	 * @param container   the container
	 * @param key         the blob name
	 * @param destination the local file to write
	 * @param listener    receives byte progress, or {@code null}
	 * @param cancelled   polled between buffers, or {@code null}
	 * @return the number of bytes written, or an error
	 */
	public AzureResult<Long> downloadToFile(String container, String key, Path destination,
			ProgressListener listener, BooleanSupplier cancelled) {

		var call = new Call("GET", container, key, Map.of(), Map.of(), Body.empty(), TRANSFER_TIMEOUT);
		return executeStreaming(call, (status, headers, stream) -> {
			long total = headers.firstValueAsLong("content-length").orElse(-1L);
			long written = streamToFile(stream, destination, total, listener, cancelled);
			if (written < 0) {
				return AzureResult.err(new AzureError.Cancelled());
			}
			return AzureResult.ok(written);
		});
	}

	/**
	 * Open a blob for reading.
	 *
	 * <p>The caller owns the returned stream and must close it - until then the underlying
	 * connection is held out of the pool.
	 *
	 * @param container the container
	 * @param key       the blob name
	 * @return the blob's content, or an error
	 */
	public AzureResult<InputStream> openObject(String container, String key) {
		var call = new Call("GET", container, key, Map.of(), Map.of(), Body.empty(), TRANSFER_TIMEOUT);
		return executeStreaming(call, (status, headers, stream) -> AzureResult.ok(stream));
	}

	// -------------------------------------------------------------------------
	// Shared links
	// -------------------------------------------------------------------------

	/**
	 * A link anyone can open, until it expires.
	 *
	 * @param uri     the link
	 * @param expires when it stops working
	 */
	public record SasLink(URI uri, Instant expires) {}

	/**
	 * Issue a read-only link to one blob: its URL with a shared access signature.
	 *
	 * <p>With an account key nothing is sent to the service. With a Microsoft Entra sign-in the
	 * service is first asked for a user delegation key to sign with, which needs the "Storage Blob
	 * Delegator" permission (part of the Storage Blob Data roles) and limits the link to seven days.
	 * A profile that itself signs in with a SAS has nothing to sign a new one with.
	 *
	 * @param container the container
	 * @param key       the blob name
	 * @param expires   how long the link lasts
	 * @return the link, or an error when it cannot be issued
	 */
	public AzureResult<SasLink> sasLink(String container, String key, Duration expires) {

		AzureResult<AzureCredentials> resolved = credentials();
		if (!resolved.isOk()) {
			return resolved.propagate();
		}
		AzureCredentials credentials = resolved.orNull();

		long seconds = Math.max(1, Math.min(Sas.MAX_USER_DELEGATION_SECONDS, expires.toSeconds()));
		Instant now = Instant.now();
		Instant start = now.minusSeconds(CLOCK_SKEW_SECONDS);
		Instant expiry = now.plusSeconds(seconds);
		boolean https = endpoint.baseUrl(credentials).toLowerCase(Locale.ROOT).startsWith("https://");

		String sas;
		switch (credentials.kind()) {
			case SHARED_KEY -> sas = Sas.forBlob(credentials.accountName(), credentials.secret(),
					container, key, start, expiry, https);
			case BEARER -> {
				AzureResult<CachedDelegationKey> delegation = delegationKey(start, expiry);
				if (!delegation.isOk()) {
					return delegation.propagate();
				}
				CachedDelegationKey cached = delegation.orNull();
				// A reused key may have started later than this link would: stay inside its window.
				Instant linkStart = start.isBefore(cached.start()) ? cached.start() : start;
				sas = Sas.forBlob(credentials.accountName(), cached.key(), container, key, linkStart, expiry, https);
			}
			default -> {
				return AzureResult.err(new AzureError.CredentialsUnavailable(
						"This profile signs in with a SAS token, which cannot issue links. "
								+ "Use a profile with the account key or a Microsoft Entra sign-in to share."));
			}
		}

		URI uri = URI.create(endpoint.resourceUrl(credentials, container, key) + '?' + sas);
		return AzureResult.ok(new SasLink(uri, expiry));
	}

	/** A user delegation key covering {@code start} to {@code expiry}, from the cache when it does. */
	private AzureResult<CachedDelegationKey> delegationKey(Instant start, Instant expiry) {

		CachedDelegationKey cached = delegationKey;
		if (cached != null && !expiry.isAfter(cached.expiry()) && Instant.now().isBefore(cached.expiry())) {
			return AzureResult.ok(cached);
		}

		var query = new LinkedHashMap<String, String>();
		query.put("restype", "service");
		query.put("comp", "userdelegationkey");
		var headers = new LinkedHashMap<String, String>();
		headers.put("Content-Type", "application/xml");

		AzureResult<Response> response = execute(new Call("POST", null, null, query, headers,
				Body.bytes(AzureXml.keyInfoBody(start, expiry), null), SHORT_TIMEOUT), null);
		if (!response.isOk()) {
			return response.propagate();
		}
		Sas.UserDelegationKey key = AzureXml.parseUserDelegationKey(response.orNull().body());
		if (key == null) {
			return AzureResult.err(new AzureError.RequestFailed(200, "MalformedResponse",
					"The endpoint did not return a user delegation key."));
		}
		var fresh = new CachedDelegationKey(key, start, expiry);
		delegationKey = fresh;
		return AzureResult.ok(fresh);
	}

	// -------------------------------------------------------------------------
	// Upload
	// -------------------------------------------------------------------------

	/**
	 * Upload content to a blob, choosing a single request or a block upload by size.
	 *
	 * @param container the destination container
	 * @param key       the destination blob name
	 * @param body      supplies the content; may be re-opened if the request is retried
	 * @param size      the content length in bytes, or {@code -1} when unknown
	 * @param listener  receives byte progress, or {@code null}
	 * @param cancelled polled during the transfer, or {@code null}
	 * @return the uploaded byte count, or an error
	 */
	public AzureResult<Long> upload(String container, String key, BodySource body, long size,
			ProgressListener listener, BooleanSupplier cancelled) {

		// A single PUT must state its length up front, so content of unknown length goes as blocks.
		if (size < 0 || size > BLOCK_THRESHOLD_BYTES) {
			return uploadBlocks(container, key, body, size, listener, cancelled);
		}
		return uploadSingle(container, key, body, size, listener, cancelled);
	}

	/** One PUT carrying the whole blob. */
	private AzureResult<Long> uploadSingle(String container, String key, BodySource body, long size,
			ProgressListener listener, BooleanSupplier cancelled) {

		var headers = new LinkedHashMap<String, String>();
		headers.put("Content-Type", contentType(key));
		headers.put("x-ms-blob-type", "BlockBlob");

		var call = new Call("PUT", container, key, Map.of(), headers,
				Body.streamed(body, size, listener, cancelled), TRANSFER_TIMEOUT);
		AzureResult<Response> response = execute(call, cancelled);
		return response.isOk() ? AzureResult.ok(size) : response.propagate();
	}

	/**
	 * A block upload: send the blocks, then commit the list of them. Nothing is visible in the
	 * container until the commit, and blocks of an upload that fails or is cancelled part-way are
	 * discarded by the service after a week, so there is nothing to clean up here.
	 */
	private AzureResult<Long> uploadBlocks(String container, String key, BodySource body, long size,
			ProgressListener listener, BooleanSupplier cancelled) {

		long blockSize = blockSizeFor(size);
		log.info("Started block upload of az://{}/{} ({} bytes, {} byte blocks)", container, key, size, blockSize);

		var blockIds = new ArrayList<String>();
		long uploaded = 0;

		try (InputStream source = body.open()) {
			while (size < 0 || uploaded < size) {

				if (isCancelled(cancelled)) {
					return AzureResult.err(new AzureError.Cancelled());
				}
				if (blockIds.size() >= MAX_BLOCKS) {
					return AzureResult.err(new AzureError.RequestFailed(0, "TooManyBlocks",
							"The content is too large to upload as one blob."));
				}

				long wanted = size < 0 ? blockSize : Math.min(blockSize, size - uploaded);
				byte[] block = source.readNBytes((int) wanted);
				if (block.length == 0) {
					break; // the end of the source
				}

				// Block ids must all be the same length within one blob.
				String blockId = Base64.getEncoder().encodeToString(
						String.format(Locale.ROOT, "%08d", blockIds.size()).getBytes(StandardCharsets.US_ASCII));
				var blockQuery = new LinkedHashMap<String, String>();
				blockQuery.put("comp", "block");
				blockQuery.put("blockid", blockId);

				long alreadyUploaded = uploaded;
				ProgressListener blockListener = listener == null ? null
						: (transferred, ignored) -> listener.onBytes(alreadyUploaded + transferred, size);

				AzureResult<Response> blockResponse = execute(new Call("PUT", container, key, blockQuery, Map.of(),
						Body.bytes(block, blockListener), TRANSFER_TIMEOUT), cancelled);
				if (!blockResponse.isOk()) {
					return blockResponse.propagate();
				}

				blockIds.add(blockId);
				uploaded += block.length;
				if (listener != null) {
					listener.onBytes(uploaded, size);
				}
			}
		} catch (IOException e) {
			return AzureResult.err(new AzureError.Network("Could not read the source file: " + e.getMessage()));
		}

		// A source that ended early must not become a blob: committing what arrived would leave a
		// truncated file that looks like a finished upload. Uncommitted blocks are discarded by
		// the service.
		if (size >= 0 && uploaded != size) {
			return AzureResult.err(new AzureError.Network("The source ended after " + uploaded + " of " + size
					+ " bytes, so nothing was saved."));
		}

		var commitQuery = new LinkedHashMap<String, String>();
		commitQuery.put("comp", "blocklist");
		var commitHeaders = new LinkedHashMap<String, String>();
		commitHeaders.put("Content-Type", "application/xml");
		commitHeaders.put("x-ms-blob-content-type", contentType(key));

		AzureResult<Response> committed = execute(new Call("PUT", container, key, commitQuery, commitHeaders,
				Body.bytes(AzureXml.blockListBody(blockIds), null), TRANSFER_TIMEOUT), cancelled);
		if (!committed.isOk()) {
			return committed.propagate();
		}

		log.info("Completed block upload of az://{}/{}: {} block(s), {} bytes", container, key, blockIds.size(), uploaded);
		return AzureResult.ok(uploaded);
	}

	/** Block size, grown from the default only when the blob would otherwise need too many blocks. */
	static long blockSizeFor(long size) {
		long blockSize = BLOCK_BYTES;
		while (size / blockSize > MAX_BLOCKS - 1) {
			blockSize *= 2;
		}
		return blockSize;
	}

	// -------------------------------------------------------------------------
	// Copy, delete, folders
	// -------------------------------------------------------------------------

	/**
	 * Copy a blob inside the storage account, without moving its bytes through this machine.
	 *
	 * <p>Only valid within one account; the panel falls back to a download-and-upload across
	 * profiles. The service may finish a large copy after it has answered, so this waits for it.
	 *
	 * <p>A source name ending in {@code /} is a folder. It has no bytes to copy, so the folder is
	 * made at the destination instead.
	 *
	 * @param sourceContainer      the container to copy from
	 * @param sourceKey            the blob to copy from
	 * @param destinationContainer the container to copy to
	 * @param destinationKey       the blob to copy to
	 * @return success, or an error
	 */
	public AzureResult<Void> copyObject(String sourceContainer, String sourceKey,
			String destinationContainer, String destinationKey) {

		if (sourceKey != null && sourceKey.endsWith("/")) {
			return createFolder(destinationContainer, destinationKey);
		}

		AzureResult<AzureCredentials> resolved = credentials();
		if (!resolved.isOk()) {
			return resolved.propagate();
		}
		AzureCredentials credentials = resolved.orNull();

		// The source is named by URL. A key or token authorises reading it within the same account;
		// a SAS has to travel with the URL.
		String source = endpoint.resourceUrl(credentials, sourceContainer, sourceKey);
		if (credentials.kind() == AzureCredentials.Kind.SAS) {
			source += '?' + credentials.secret();
		}
		var headers = new LinkedHashMap<String, String>();
		headers.put("x-ms-copy-source", source);

		AzureResult<Response> response = execute(new Call("PUT", destinationContainer, destinationKey,
				Map.of(), headers, Body.empty(), TRANSFER_TIMEOUT), null);
		if (!response.isOk()) {
			if (response.errorOrNull() instanceof AzureError.NoSuchKey) {
				// The 404 is about the source; the destination did not exist either way.
				return AzureResult.err(new AzureError.NoSuchKey(sourceKey));
			}
			return response.propagate();
		}

		String status = response.orNull().header("x-ms-copy-status");
		Instant deadline = Instant.now().plus(TRANSFER_TIMEOUT);
		while ("pending".equalsIgnoreCase(status)) {
			if (Instant.now().isAfter(deadline)) {
				return AzureResult.err(new AzureError.RequestFailed(0, "CopyTimedOut",
						"The copy is still running in the storage account."));
			}
			try {
				Thread.sleep(1000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return AzureResult.err(new AzureError.Cancelled());
			}
			AzureResult<Response> head = execute(new Call("HEAD", destinationContainer, destinationKey,
					Map.of(), Map.of(), Body.empty(), SHORT_TIMEOUT), null);
			if (!head.isOk()) {
				return head.propagate();
			}
			status = head.orNull().header("x-ms-copy-status");
			if (status != null && !"pending".equalsIgnoreCase(status) && !"success".equalsIgnoreCase(status)) {
				return AzureResult.err(new AzureError.RequestFailed(0, "CopyFailed",
						head.orNull().header("x-ms-copy-status-description")));
			}
		}
		if (status != null && !"success".equalsIgnoreCase(status)) {
			return AzureResult.err(new AzureError.RequestFailed(0, "CopyFailed", status));
		}
		return AzureResult.ok(null);
	}

	/**
	 * Delete one blob, with its snapshots. A blob that is already gone counts as success - the
	 * caller wanted it absent, and it is.
	 *
	 * <p>A name ending in {@code /} is a folder, and deleting it removes whatever keeps that folder
	 * alive once it is empty: the placeholder of that exact name, and the marker blob or directory
	 * named without the slash. A plain blob that merely shares the folder's name is left alone.
	 *
	 * @param container the container
	 * @param key       the blob name
	 * @return success, or an error
	 */
	public AzureResult<Void> deleteObject(String container, String key) {

		if (key != null && key.endsWith("/") && key.length() > 1) {
			String marker = key.substring(0, key.length() - 1);
			AzureResult<Response> head = execute(
					new Call("HEAD", container, marker, Map.of(), Map.of(), Body.empty(), SHORT_TIMEOUT), null);
			if (head.isOk() && isFolderMarker(head.orNull())) {
				AzureResult<Void> removed = deleteBlob(container, marker);
				if (!removed.isOk()) {
					return removed;
				}
			} else if (!head.isOk() && !(head.errorOrNull() instanceof AzureError.NoSuchKey)) {
				return head.propagate();
			}
		}
		return deleteBlob(container, key);
	}

	private AzureResult<Void> deleteBlob(String container, String key) {
		var headers = new LinkedHashMap<String, String>();
		headers.put("x-ms-delete-snapshots", "include");
		AzureResult<Response> response = execute(
				new Call("DELETE", container, key, Map.of(), headers, Body.empty(), SHORT_TIMEOUT), null);
		if (!response.isOk() && response.errorOrNull() instanceof AzureError.NoSuchKey) {
			return AzureResult.ok(null);
		}
		return response.isOk() ? AzureResult.ok(null) : response.propagate();
	}

	/**
	 * Delete up to {@value #DELETE_BATCH_SIZE} blobs.
	 *
	 * <p>Blobs go a few at a time in parallel, which is far quicker than one after another when
	 * emptying a folder. Folders (names ending in {@code /}) go last and deepest first, because on an
	 * account with real directories one cannot be removed while anything is left inside it.
	 *
	 * @param container the container
	 * @param keys      the blob names to delete; at most {@value #DELETE_BATCH_SIZE}
	 * @return success, or the first error
	 */
	public AzureResult<Void> deleteObjects(String container, List<String> keys) {

		if (keys == null || keys.isEmpty()) {
			return AzureResult.ok(null);
		}
		if (keys.size() > DELETE_BATCH_SIZE) {
			return AzureResult.err(new AzureError.RequestFailed(0, "TooManyKeys",
					"A delete request carries at most " + DELETE_BATCH_SIZE + " keys."));
		}

		var blobs = new ArrayList<String>();
		var folders = new ArrayList<String>();
		for (String key : keys) {
			(key.endsWith("/") ? folders : blobs).add(key);
		}

		var failure = new AtomicReference<AzureError>();
		var permits = new Semaphore(DELETE_PARALLELISM);
		var workers = new ArrayList<Thread>();
		for (String key : blobs) {
			try {
				permits.acquire();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				failure.compareAndSet(null, new AzureError.Cancelled());
				break;
			}
			if (failure.get() != null) {
				permits.release();
				break;
			}
			workers.add(Thread.ofVirtual().start(() -> {
				try {
					AzureResult<Void> result = deleteBlob(container, key);
					if (!result.isOk()) {
						failure.compareAndSet(null, result.errorOrNull());
					}
				} finally {
					permits.release();
				}
			}));
		}
		for (Thread worker : workers) {
			try {
				worker.join();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				failure.compareAndSet(null, new AzureError.Cancelled());
			}
		}
		if (failure.get() != null) {
			return AzureResult.err(failure.get());
		}

		folders.sort(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.reverseOrder()));
		for (String folder : folders) {
			AzureResult<Void> result = deleteObject(container, folder);
			if (!result.isOk()) {
				return result;
			}
		}
		return AzureResult.ok(null);
	}

	/**
	 * Create a folder: an empty blob named after it and marked {@code hdi_isfolder}, the marker
	 * Azure's own tools write and read. On an account with a hierarchical namespace the same request
	 * creates a real directory.
	 *
	 * <p>The marker has the folder's name without the trailing slash, so it is only written when no
	 * blob of that name exists: an existing file must not be replaced by an empty marker.
	 *
	 * @param container the container
	 * @param folderKey the folder name, ending in {@code /}
	 * @return success, or an error
	 */
	public AzureResult<Void> createFolder(String container, String folderKey) {

		String marker = folderKey.endsWith("/") ? folderKey.substring(0, folderKey.length() - 1) : folderKey;

		var headers = new LinkedHashMap<String, String>();
		headers.put("x-ms-blob-type", "BlockBlob");
		headers.put("x-ms-meta-" + AzureXml.FOLDER_METADATA, "true");
		headers.put("If-None-Match", "*");

		AzureResult<Response> response = execute(new Call("PUT", container, marker, Map.of(), headers,
				Body.empty(), SHORT_TIMEOUT), null);
		if (response.isOk()) {
			return AzureResult.ok(null);
		}
		if (response.errorOrNull() instanceof AzureError.RequestFailed failed && failed.status() == 409) {
			// Something of that name is there. A folder already made is what was asked for; a file
			// in the way is not.
			AzureResult<Response> head = execute(
					new Call("HEAD", container, marker, Map.of(), Map.of(), Body.empty(), SHORT_TIMEOUT), null);
			if (head.isOk() && isFolderMarker(head.orNull())) {
				return AzureResult.ok(null);
			}
			return AzureResult.err(new AzureError.RequestFailed(409, "BlobAlreadyExists",
					"A blob named " + marker + " already exists."));
		}
		return response.propagate();
	}

	// -------------------------------------------------------------------------
	// Request execution
	// -------------------------------------------------------------------------

	/** One request to make: everything needed to build, authorise and send it. */
	private record Call(String method, String container, String key, Map<String, String> query,
			Map<String, String> headers, Body body, Duration timeout) {}

	/** The request body: nothing, a byte array, or a stream that may be re-opened for a retry. */
	private record Body(byte[] bytes, BodySource source, long size,
			ProgressListener listener, BooleanSupplier cancelled) {

		static Body empty() {
			return new Body(null, null, 0, null, null);
		}

		static Body bytes(byte[] value, ProgressListener listener) {
			return new Body(value, null, value.length, listener, null);
		}

		static Body streamed(BodySource source, long size, ProgressListener listener, BooleanSupplier cancelled) {
			return new Body(null, source, size, listener, cancelled);
		}

		boolean isStreamed() {
			return source != null;
		}

		/**
		 * Whether this body carries nothing at all. An empty source file is a legitimate blob to
		 * create, so a streamed body of length zero counts.
		 */
		boolean isEmpty() {
			if (source != null) {
				return size == 0;
			}
			return bytes == null || bytes.length == 0;
		}

		/** The number of bytes the request will carry. */
		long length() {
			if (isEmpty()) {
				return 0;
			}
			return source != null ? size : bytes.length;
		}
	}

	/** A completed response with its body already read into memory. */
	private record Response(int status, HttpHeadersView headers, byte[] body) {

		String header(String name) {
			return headers.first(name);
		}

		long headerAsLong(String name, long fallback) {
			String value = header(name);
			if (value == null || value.isBlank()) {
				return fallback;
			}
			try {
				return Long.parseLong(value.trim());
			} catch (NumberFormatException e) {
				return fallback;
			}
		}
	}

	/** Minimal case-insensitive view over response headers. */
	private record HttpHeadersView(java.net.http.HttpHeaders raw) {

		String first(String name) {
			return raw.firstValue(name).orElse(null);
		}
	}

	/** Consumes a streaming response body. */
	@FunctionalInterface
	private interface StreamConsumer<T> {

		AzureResult<T> accept(int status, java.net.http.HttpHeaders headers, InputStream body) throws IOException;
	}

	/**
	 * Send a request whose response body is small enough to hold in memory, retrying once for
	 * rejected credentials.
	 */
	private AzureResult<Response> execute(Call call, BooleanSupplier cancelled) {

		boolean credentialsRetried = false;

		while (true) {

			if (isCancelled(cancelled)) {
				return AzureResult.err(new AzureError.Cancelled());
			}

			AzureResult<Prepared> request = buildRequest(call);
			if (!request.isOk()) {
				return request.propagate();
			}

			HttpResponse<byte[]> response;
			try {
				response = HTTP.send(request.orNull().request(), HttpResponse.BodyHandlers.ofByteArray());
			} catch (IOException e) {
				if (isCancelled(cancelled) || isCancellation(e)) {
					return AzureResult.err(new AzureError.Cancelled());
				}
				return AzureResult.err(new AzureError.Network(e.getMessage()));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return AzureResult.err(new AzureError.Network("Interrupted while waiting for Azure."));
			}

			int status = response.statusCode();
			var headers = new HttpHeadersView(response.headers());

			if (status >= 200 && status < 300) {
				return AzureResult.ok(new Response(status, headers, response.body()));
			}

			AzureError error = classifyResponse(call, request.orNull().kind(), status, headers, response.body());
			if (!credentialsRetried && error instanceof AzureError.NotAuthorized) {
				credentialsRetried = true;
				resolver.rejected(profile);
				log.info("Azure rejected the credentials for {}; resolving fresh ones and retrying",
						profile.displayName());
				continue;
			}
			return AzureResult.err(error);
		}
	}

	/**
	 * Send a request and hand its body to {@code consumer} as a stream. Shares the retry rule of
	 * {@link #execute}, but the consumer sees the body only on a successful status - a failure body
	 * is read into memory and classified instead.
	 */
	private <T> AzureResult<T> executeStreaming(Call call, StreamConsumer<T> consumer) {

		boolean credentialsRetried = false;

		while (true) {

			AzureResult<Prepared> request = buildRequest(call);
			if (!request.isOk()) {
				return request.propagate();
			}

			HttpResponse<InputStream> response;
			try {
				response = HTTP.send(request.orNull().request(), HttpResponse.BodyHandlers.ofInputStream());
			} catch (IOException e) {
				return AzureResult.err(new AzureError.Network(e.getMessage()));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return AzureResult.err(new AzureError.Network("Interrupted while waiting for Azure."));
			}

			int status = response.statusCode();
			var headers = new HttpHeadersView(response.headers());

			if (status >= 200 && status < 300) {
				try {
					return consumer.accept(status, response.headers(), response.body());
				} catch (IOException e) {
					return AzureResult.err(new AzureError.Network(e.getMessage()));
				}
			}

			byte[] failureBody = drain(response.body());

			AzureError error = classifyResponse(call, request.orNull().kind(), status, headers, failureBody);
			if (!credentialsRetried && error instanceof AzureError.NotAuthorized) {
				credentialsRetried = true;
				resolver.rejected(profile);
				continue;
			}
			return AzureResult.err(error);
		}
	}

	/** Resolve the profile's credentials, turning a failure into an error fit to show. */
	private AzureResult<AzureCredentials> credentials() {
		try {
			return AzureResult.ok(resolver.resolve(profile));
		} catch (AzureCli.LoginRequiredException e) {
			return AzureResult.err(new AzureError.CredentialsUnavailable(e.getMessage()
					+ " Run 'az login' or use the panel's Sign in action."));
		} catch (AzureCli.NotFoundException e) {
			return AzureResult.err(new AzureError.CredentialsUnavailable(e.getMessage()
					+ " Microsoft Entra sign-in needs the Azure CLI: install it, or switch this profile"
					+ " to another authentication mode."));
		} catch (IOException e) {
			return AzureResult.err(new AzureError.CredentialsUnavailable(e.getMessage()));
		}
	}

	/** A request ready to send, and how it was authorised. */
	private record Prepared(HttpRequest request, AzureCredentials.Kind kind) {}

	/** Resolve credentials, authorise, and assemble the outgoing request. */
	private AzureResult<Prepared> buildRequest(Call call) {

		AzureResult<AzureCredentials> resolved = credentials();
		if (!resolved.isOk()) {
			return resolved.propagate();
		}
		AzureCredentials credentials = resolved.orNull();

		AzureEndpoint.Target target;
		try {
			target = endpoint.target(credentials, call.container(), call.key(), call.query());
		} catch (IllegalArgumentException e) {
			return AzureResult.err(new AzureError.Network("The endpoint address is not valid: " + e.getMessage()));
		}

		var headers = new LinkedHashMap<String, String>();
		headers.put("x-ms-date", HTTP_DATE.format(Instant.now()));
		headers.put("x-ms-version", API_VERSION);
		headers.putAll(call.headers());

		switch (credentials.kind()) {
			case SHARED_KEY -> {
				try {
					headers.put("Authorization", SharedKey.authorization(credentials.accountName(),
							credentials.secret(), call.method(), target.rawPath(), call.query(), headers,
							call.body().length()));
				} catch (IllegalArgumentException e) {
					return AzureResult.err(new AzureError.NotAuthorized("The account key is not valid base64."));
				}
			}
			case BEARER -> {
				if (!endpoint.isSafeForTokens(credentials)) {
					return AzureResult.err(new AzureError.CredentialsUnavailable(
							"A sign-in token is not sent over plain HTTP. Use an https:// endpoint."));
				}
				headers.put("Authorization", "Bearer " + credentials.secret());
			}
			case SAS -> { /* the signature is already in the URL */ }
		}

		HttpRequest.Builder builder = HttpRequest.newBuilder(target.uri()).timeout(call.timeout());
		for (Map.Entry<String, String> header : headers.entrySet()) {
			builder.header(header.getKey(), header.getValue());
		}

		HttpRequest.BodyPublisher publisher;
		if (call.body().isEmpty()) {
			// An empty file is still a real blob and still needs its PUT. There is nothing to
			// open and nothing to count, and fromPublisher rejects a zero content length.
			publisher = HttpRequest.BodyPublishers.noBody();
		} else if (call.body().isStreamed()) {
			InputStream stream;
			try {
				stream = counting(call.body());
			} catch (IOException e) {
				return AzureResult.err(new AzureError.Network("Could not open the source content: " + e.getMessage()));
			}
			// A fixed Content-Length rather than chunking: the service requires it, and the
			// Shared Key signature covers it.
			publisher = HttpRequest.BodyPublishers.fromPublisher(
					HttpRequest.BodyPublishers.ofInputStream(() -> stream), call.body().size());
		} else {
			publisher = HttpRequest.BodyPublishers.ofByteArray(call.body().bytes());
		}

		builder.method(call.method(), publisher);
		return AzureResult.ok(new Prepared(builder.build(), credentials.kind()));
	}

	/** Turn a failure response into the most specific {@link AzureError} its status and body support. */
	private AzureError classifyResponse(Call call, AzureCredentials.Kind kind, int status,
			HttpHeadersView headers, byte[] body) {

		AzureXml.ErrorDocument document = AzureXml.parseError(body);
		String code = document == null ? null : document.code();
		String message = document == null ? null : document.message();

		// HEAD answers carry no body; the code still comes in a header.
		if (code == null) {
			code = headers.first("x-ms-error-code");
		}

		return classify(status, code, message, call.container(), call.key(), kind);
	}

	/**
	 * Map a storage error code to a panel error.
	 *
	 * <p>The split that matters: codes about the <em>credentials</em> mean re-authenticating could
	 * help, so they become {@link AzureError.NotAuthorized} and trigger a retry; codes about
	 * <em>permission</em> mean the credentials are fine but may not do this, and retrying would
	 * achieve nothing but a second prompt.
	 */
	static AzureError classify(int status, String code, String message, String container, String key,
			AzureCredentials.Kind kind) {

		String normalised = code == null ? "" : code.trim();

		// A wrong key or a bad signature. The service calls it AuthenticationFailed; the emulator
		// and some gateways report the same sentence under an authorization code.
		if (message != null && message.toLowerCase(Locale.ROOT).contains("failed to authenticate the request")) {
			return new AzureError.NotAuthorized(message);
		}

		return switch (normalised) {
			case "AuthenticationFailed", "InvalidAuthenticationInfo", "ExpiredAuthenticationToken",
					"NoAuthenticationInformation", "InvalidAuthorizationHeader" ->
					new AzureError.NotAuthorized(message);
			case "AuthorizationPermissionMismatch" -> new AzureError.AccessDenied(kind == AzureCredentials.Kind.BEARER
					? "this identity has no data role on the storage account. It needs a role such as"
							+ " Storage Blob Data Reader or Storage Blob Data Contributor; Owner alone does not"
							+ " grant access to blobs."
					: message);
			case "KeyBasedAuthenticationNotPermitted" -> new AzureError.AccessDenied(
					"key access is switched off on this storage account. Use a profile with Microsoft Entra sign-in.");
			case "AuthorizationFailure", "AuthorizationProtocolMismatch", "AuthorizationResourceTypeMismatch",
					"AuthorizationServiceMismatch", "AuthorizationSourceIPMismatch", "InsufficientAccountPermissions",
					"PublicAccessNotPermitted", "AccountIsDisabled" -> new AzureError.AccessDenied(message);
			case "ContainerNotFound" -> new AzureError.NoSuchContainer(container);
			case "BlobNotFound" -> new AzureError.NoSuchKey(key);
			default -> switch (status) {
				case 401 -> new AzureError.NotAuthorized(message);
				case 403 -> new AzureError.AccessDenied(message);
				case 404 -> key != null ? new AzureError.NoSuchKey(key) : new AzureError.NoSuchContainer(container);
				default -> new AzureError.RequestFailed(status, normalised.isEmpty() ? null : normalised, message);
			};
		};
	}

	// -------------------------------------------------------------------------
	// Streaming helpers
	// -------------------------------------------------------------------------

	/**
	 * Copy a response body to a file. Returns the byte count, or {@code -1} when it stopped early
	 * because the operation was cancelled.
	 */
	private static long streamToFile(InputStream body, Path destination, long total,
			ProgressListener listener, BooleanSupplier cancelled) throws IOException {

		try (InputStream in = body;
				OutputStream out = Files.newOutputStream(destination, StandardOpenOption.CREATE,
						StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {

			byte[] buffer = new byte[BUFFER_BYTES];
			long transferred = 0;
			int read;
			while ((read = in.read(buffer)) >= 0) {
				if (isCancelled(cancelled)) {
					return -1;
				}
				out.write(buffer, 0, read);
				transferred += read;
				if (listener != null) {
					listener.onBytes(transferred, total);
				}
			}
			return transferred;
		}
	}

	/** Raised from an upload's body stream to abort the request when the user cancels. */
	private static final class CancelledUpload extends IOException {
		private static final long serialVersionUID = 1L;
	}

	/** Wrap the upload source so each read reports progress and a cancel aborts the request. */
	private static InputStream counting(Body body) throws IOException {

		InputStream in = body.source().open();
		ProgressListener listener = body.listener();
		BooleanSupplier cancelled = body.cancelled();
		long total = body.size();

		return new FilterInputStream(in) {

			private long transferred;

			@Override
			public int read() throws IOException {
				checkCancelled();
				int value = super.read();
				if (value >= 0) {
					transferred++;
					report();
				}
				return value;
			}

			@Override
			public int read(byte[] buffer, int offset, int length) throws IOException {
				checkCancelled();
				int read = super.read(buffer, offset, length);
				if (read > 0) {
					transferred += read;
					report();
				}
				return read;
			}

			private void checkCancelled() throws IOException {
				if (isCancelled(cancelled)) {
					throw new CancelledUpload();
				}
			}

			private void report() {
				if (listener != null) {
					listener.onBytes(transferred, total);
				}
			}
		};
	}

	private static boolean isCancellation(Throwable thrown) {
		for (Throwable cause = thrown; cause != null; cause = cause.getCause()) {
			if (cause instanceof CancelledUpload) {
				return true;
			}
		}
		return false;
	}

	private static boolean isCancelled(BooleanSupplier cancelled) {
		return cancelled != null && cancelled.getAsBoolean();
	}

	/** Read and close a failure body, bounded so a hostile endpoint cannot make us hold much. */
	private static byte[] drain(InputStream body) {
		try (InputStream in = body) {
			return in.readNBytes(64 * 1024);
		} catch (IOException e) {
			return new byte[0];
		}
	}

	/**
	 * A content type guessed from the key's extension, so a downloaded blob opens in the right
	 * application and a shared link shows in the browser instead of downloading.
	 */
	static String contentType(String key) {

		String name = key == null ? "" : key.toLowerCase(Locale.ROOT);
		int dot = name.lastIndexOf('.');
		String extension = dot < 0 ? "" : name.substring(dot + 1);

		return switch (extension) {
			case "txt", "log", "md" -> "text/plain; charset=utf-8";
			case "html", "htm" -> "text/html; charset=utf-8";
			case "css" -> "text/css; charset=utf-8";
			case "csv" -> "text/csv; charset=utf-8";
			case "js", "mjs" -> "text/javascript; charset=utf-8";
			case "json" -> "application/json";
			case "xml" -> "application/xml";
			case "yaml", "yml" -> "application/yaml";
			case "pdf" -> "application/pdf";
			case "zip" -> "application/zip";
			case "gz", "tgz" -> "application/gzip";
			case "tar" -> "application/x-tar";
			case "png" -> "image/png";
			case "jpg", "jpeg" -> "image/jpeg";
			case "gif" -> "image/gif";
			case "webp" -> "image/webp";
			case "svg" -> "image/svg+xml";
			case "mp4" -> "video/mp4";
			case "mp3" -> "audio/mpeg";
			default -> "application/octet-stream";
		};
	}
}
