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

import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

import lombok.extern.slf4j.Slf4j;

/**
 * Readers and writers for the handful of XML documents the Blob Storage REST API exchanges.
 *
 * <p>Pull-parsed with the JDK's own StAX rather than a mapping library, which keeps the plugin
 * dependency-free and lets a listing of thousands of blobs stream through in constant memory.
 * External entity resolution and DTD support are switched off on the factory: these documents come
 * off the network, and an XML parser that fetches whatever a document tells it to is an easy way to
 * turn a hostile endpoint into a file read on the user's machine.
 */
@Slf4j
public final class AzureXml {

	/** The metadata key Azure's own tools put on the blob that stands for a directory. */
	static final String FOLDER_METADATA = "hdi_isfolder";

	private static final XMLInputFactory FACTORY = createFactory();

	private AzureXml() {}

	private static XMLInputFactory createFactory() {
		XMLInputFactory factory = XMLInputFactory.newInstance();
		factory.setProperty(XMLInputFactory.SUPPORT_DTD, Boolean.FALSE);
		factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, Boolean.FALSE);
		factory.setProperty(XMLInputFactory.IS_COALESCING, Boolean.TRUE);
		return factory;
	}

	/**
	 * One page of a container listing.
	 *
	 * @param entries               the blobs and folders on this page, in listing order
	 * @param nextContinuationToken the marker to pass to fetch the next page, or {@code null} when done
	 */
	public record ListPage(List<AzureObjectEntry> entries, String nextContinuationToken) {

		/**
		 * Whether more pages remain.
		 *
		 * @return {@code true} when a marker was returned
		 */
		public boolean hasMore() {
			return nextContinuationToken != null && !nextContinuationToken.isBlank();
		}
	}

	/**
	 * One page of an account's containers.
	 *
	 * @param containers the containers on this page
	 * @param nextMarker the marker to pass to fetch the next page, or {@code null} when done
	 */
	public record ContainerPage(List<AzureContainerEntry> containers, String nextMarker) {}

	/**
	 * An error document, the body of a failed request.
	 *
	 * @param code    the storage error code, such as {@code BlobNotFound}
	 * @param message the human-readable message
	 */
	public record ErrorDocument(String code, String message) {}

	/**
	 * Parse one page of a {@code List Blobs} response.
	 *
	 * <p>Blob Storage has no directories unless the account has a hierarchical namespace, so a folder
	 * can reach this parser in three shapes, and all three become one folder entry:
	 *
	 * <ul>
	 *   <li>a {@code BlobPrefix}: what a delimiter listing reports for everything deeper;</li>
	 *   <li>a blob carrying {@code hdi_isfolder} metadata, or reported as a directory: the marker
	 *       Azure's own tools write for a folder, and what a real directory looks like through this
	 *       API. Its name has no trailing slash, so it is listed beside the prefix it stands for;</li>
	 *   <li>a zero-byte blob whose name ends in {@code /}: the placeholder other tools write.</li>
	 * </ul>
	 *
	 * <p>The blob whose name is the listing prefix itself is skipped: showing a folder's own marker
	 * as a file inside it would be nonsense.
	 *
	 * @param body   the response body
	 * @param prefix the prefix that was listed, so its own placeholder can be skipped
	 * @return the entries and any marker for the next page
	 * @throws XMLStreamException if the document is not readable XML
	 */
	public static ListPage parseListBlobs(InputStream body, String prefix) throws XMLStreamException {

		var entries = new ArrayList<AzureObjectEntry>();
		var folders = new HashSet<String>();
		String nextMarker = null;

		XMLStreamReader reader = FACTORY.createXMLStreamReader(body);
		try {
			String name = null;
			String tier = null;
			String etag = null;
			long size = -1;
			long lastModified = -1;
			boolean directory = false;
			boolean inBlob = false;
			boolean inBlobPrefix = false;
			boolean inMetadata = false;
			boolean inBlobs = false;

			while (reader.hasNext()) {
				int event = reader.next();
				if (event == XMLStreamConstants.START_ELEMENT) {
					String element = reader.getLocalName();
					if (inMetadata) {
						// Metadata names are the user's own and may be anything, "Name" included.
						if (FOLDER_METADATA.equalsIgnoreCase(element)) {
							directory |= "true".equalsIgnoreCase(text(reader));
						}
						continue;
					}
					switch (element) {
						case "Blobs" -> inBlobs = true;
						case "Blob" -> {
							inBlob = true;
							name = null;
							tier = null;
							etag = null;
							size = -1;
							lastModified = -1;
							directory = false;
						}
						case "BlobPrefix" -> {
							inBlobPrefix = true;
							name = null;
						}
						case "Metadata" -> inMetadata = inBlob;
						case "Name" -> {
							if (inBlob || inBlobPrefix) {
								name = reader.getElementText();
							}
						}
						case "Content-Length" -> size = parseLong(reader.getElementText(), -1);
						case "Last-Modified" -> lastModified = parseHttpDate(reader.getElementText());
						case "AccessTier" -> tier = reader.getElementText();
						case "Etag" -> etag = unquote(reader.getElementText());
						case "ResourceType" -> directory |= "directory".equalsIgnoreCase(text(reader));
						case "NextMarker" -> {
							if (!inBlobs) {
								nextMarker = reader.getElementText();
							}
						}
						default -> { /* every other element is detail the panel does not show */ }
					}
				} else if (event == XMLStreamConstants.END_ELEMENT) {
					switch (reader.getLocalName()) {
						case "Metadata" -> inMetadata = false;
						case "Blobs" -> inBlobs = false;
						case "BlobPrefix" -> {
							inBlobPrefix = false;
							addFolder(entries, folders, name, prefix);
						}
						case "Blob" -> {
							inBlob = false;
							if (name == null || name.isEmpty() || name.equals(prefix)) {
								continue;
							}
							if (directory || name.endsWith("/")) {
								addFolder(entries, folders, name, prefix);
							} else {
								entries.add(AzureObjectEntry.object(name, size, lastModified, tier, etag));
							}
						}
						default -> { /* nothing to close */ }
					}
				}
			}
		} finally {
			closeQuietly(reader);
		}

		return new ListPage(List.copyOf(entries), nextMarker == null || nextMarker.isBlank() ? null : nextMarker);
	}

	/** Add a folder once per page, however many of its three shapes the listing reported. */
	private static void addFolder(List<AzureObjectEntry> entries, HashSet<String> seen, String name, String prefix) {
		if (name == null || name.isEmpty()) {
			return;
		}
		String key = name.endsWith("/") ? name : name + "/";
		if (key.equals(prefix) || !seen.add(key)) {
			return;
		}
		entries.add(AzureObjectEntry.folder(key));
	}

	/**
	 * Parse one page of a {@code List Containers} response.
	 *
	 * @param body the response body
	 * @return the containers, in the order returned, and any marker for the next page
	 * @throws XMLStreamException if the document is not readable XML
	 */
	public static ContainerPage parseListContainers(InputStream body) throws XMLStreamException {

		var containers = new ArrayList<AzureContainerEntry>();
		String nextMarker = null;

		XMLStreamReader reader = FACTORY.createXMLStreamReader(body);
		try {
			String name = null;
			long modified = -1;
			boolean inContainer = false;
			boolean inMetadata = false;

			while (reader.hasNext()) {
				int event = reader.next();
				if (event == XMLStreamConstants.START_ELEMENT) {
					if (inMetadata) {
						continue;
					}
					switch (reader.getLocalName()) {
						case "Container" -> {
							inContainer = true;
							name = null;
							modified = -1;
						}
						case "Metadata" -> inMetadata = inContainer;
						case "Name" -> {
							if (inContainer) {
								name = reader.getElementText();
							}
						}
						case "Last-Modified" -> modified = parseHttpDate(reader.getElementText());
						case "NextMarker" -> {
							if (!inContainer) {
								nextMarker = reader.getElementText();
							}
						}
						default -> { /* leases and access levels are not shown */ }
					}
				} else if (event == XMLStreamConstants.END_ELEMENT) {
					switch (reader.getLocalName()) {
						case "Metadata" -> inMetadata = false;
						case "Container" -> {
							inContainer = false;
							if (name != null && !name.isBlank()) {
								containers.add(new AzureContainerEntry(name, modified));
							}
						}
						default -> { /* nothing to close */ }
					}
				}
			}
		} finally {
			closeQuietly(reader);
		}
		return new ContainerPage(List.copyOf(containers), nextMarker == null || nextMarker.isBlank() ? null : nextMarker);
	}

	/**
	 * Parse a {@code Get User Delegation Key} response.
	 *
	 * @param body the response body
	 * @return the key, or {@code null} when the document does not carry one
	 */
	public static Sas.UserDelegationKey parseUserDelegationKey(byte[] body) {

		if (body == null || body.length == 0) {
			return null;
		}
		String oid = null;
		String tid = null;
		String start = null;
		String expiry = null;
		String service = null;
		String version = null;
		String value = null;
		try {
			XMLStreamReader reader = FACTORY.createXMLStreamReader(new StringReader(decode(body)));
			try {
				while (reader.hasNext()) {
					if (reader.next() == XMLStreamConstants.START_ELEMENT) {
						switch (reader.getLocalName()) {
							case "SignedOid" -> oid = reader.getElementText();
							case "SignedTid" -> tid = reader.getElementText();
							case "SignedStart" -> start = reader.getElementText();
							case "SignedExpiry" -> expiry = reader.getElementText();
							case "SignedService" -> service = reader.getElementText();
							case "SignedVersion" -> version = reader.getElementText();
							case "Value" -> value = reader.getElementText();
							default -> { /* the root element */ }
						}
					}
				}
			} finally {
				closeQuietly(reader);
			}
		} catch (XMLStreamException e) {
			log.debug("Could not parse a user delegation key: {}", e.getMessage());
			return null;
		}
		if (oid == null || tid == null || start == null || expiry == null || value == null) {
			return null;
		}
		return new Sas.UserDelegationKey(oid, tid, start, expiry, service == null ? "b" : service,
				version == null ? Sas.VERSION : version, value);
	}

	/**
	 * Parse an error document, if the body is one.
	 *
	 * @param body the response body, possibly empty or not XML at all
	 * @return the error, or {@code null} when the body is not an error document
	 */
	public static ErrorDocument parseError(byte[] body) {

		if (body == null || body.length == 0) {
			return null;
		}
		String text = decode(body);
		if (!text.contains("<Error")) {
			return null;
		}

		String code = null;
		String message = null;
		try {
			XMLStreamReader reader = FACTORY.createXMLStreamReader(new StringReader(text));
			try {
				while (reader.hasNext()) {
					if (reader.next() == XMLStreamConstants.START_ELEMENT) {
						switch (reader.getLocalName()) {
							case "Code" -> code = reader.getElementText();
							case "Message" -> message = firstLine(reader.getElementText());
							default -> { /* AuthenticationErrorDetail and friends add nothing for the user */ }
						}
					}
				}
			} finally {
				closeQuietly(reader);
			}
		} catch (XMLStreamException e) {
			log.debug("Could not parse an Azure error document: {}", e.getMessage());
			return null;
		}

		return code == null && message == null ? null : new ErrorDocument(code, message);
	}

	/**
	 * Build the {@code Put Block List} request body: the blocks that make up the blob, in order.
	 *
	 * @param blockIds the base64 block ids, in the order the blocks were sent
	 * @return the XML document as UTF-8 bytes
	 */
	public static byte[] blockListBody(List<String> blockIds) {
		var xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?><BlockList>");
		for (String id : blockIds) {
			xml.append("<Latest>").append(escape(id)).append("</Latest>");
		}
		xml.append("</BlockList>");
		return xml.toString().getBytes(StandardCharsets.UTF_8);
	}

	/**
	 * Build the {@code Get User Delegation Key} request body.
	 *
	 * @param start  when the key should become valid
	 * @param expiry when the key should expire, at most seven days on
	 * @return the XML document as UTF-8 bytes
	 */
	public static byte[] keyInfoBody(Instant start, Instant expiry) {
		return ("<?xml version=\"1.0\" encoding=\"utf-8\"?><KeyInfo><Start>" + Sas.format(start) + "</Start><Expiry>"
				+ Sas.format(expiry) + "</Expiry></KeyInfo>").getBytes(StandardCharsets.UTF_8);
	}

	// -------------------------------------------------------------------------
	// Helpers
	// -------------------------------------------------------------------------

	/** The service prefixes its documents with a byte order mark, which a Reader would pass on. */
	private static String decode(byte[] body) {
		String text = new String(body, StandardCharsets.UTF_8);
		return text.startsWith("\uFEFF") ? text.substring(1) : text;
	}

	private static String text(XMLStreamReader reader) throws XMLStreamException {
		String value = reader.getElementText();
		return value == null ? "" : value.trim();
	}

	/** The storage message is followed by a request id and a timestamp on further lines. */
	private static String firstLine(String message) {
		if (message == null) {
			return null;
		}
		String stripped = message.strip();
		int newline = stripped.indexOf('\n');
		return newline < 0 ? stripped : stripped.substring(0, newline).strip();
	}

	/** An RFC 1123 date, as in every Blob Storage header and listing, to epoch milliseconds, or {@code -1}. */
	static long parseHttpDate(String value) {
		if (value == null || value.isBlank()) {
			return -1;
		}
		try {
			return DateTimeFormatter.RFC_1123_DATE_TIME.parse(value.trim(), ZonedDateTime::from)
					.toInstant().toEpochMilli();
		} catch (DateTimeParseException e) {
			log.debug("Unrecognised Azure timestamp [{}]", value);
			return -1;
		}
	}

	private static long parseLong(String value, long fallback) {
		if (value == null || value.isBlank()) {
			return fallback;
		}
		try {
			return Long.parseLong(value.trim());
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	/** Entity tags come back quoted; the quotes are not part of the value. */
	static String unquote(String value) {
		if (value == null) {
			return null;
		}
		String trimmed = value.trim();
		if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
			return trimmed.substring(1, trimmed.length() - 1);
		}
		return trimmed;
	}

	/** Escape the five XML entities. */
	static String escape(String value) {
		if (value == null) {
			return "";
		}
		return value.replace("&", "&amp;")
				.replace("<", "&lt;")
				.replace(">", "&gt;")
				.replace("\"", "&quot;")
				.replace("'", "&apos;");
	}

	private static void closeQuietly(XMLStreamReader reader) {
		try {
			reader.close();
		} catch (XMLStreamException e) {
			log.debug("Could not close an XML reader: {}", e.getMessage());
		}
	}
}
