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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Just enough of the Blob Storage REST API for the plugin to run against: List Containers,
 * List Blobs with delimiter and paging, Get Blob Properties, Get Blob, Put Blob, Put Block and
 * Put Block List, Copy Blob and Delete Blob. Blobs live in memory; signatures are not checked.
 */
public final class FakeAzure implements AutoCloseable {

	public static final Instant MODIFIED = Instant.parse("2026-10-03T10:00:00Z");

	private static final String HTTP_DATE =
			DateTimeFormatter.RFC_1123_DATE_TIME.format(MODIFIED.atZone(ZoneOffset.UTC));

	/** container -> blob name -> content */
	public final Map<String, NavigableMap<String, byte[]>> containers = new ConcurrentHashMap<>();
	/** container/name of every blob that carries the folder marker metadata. */
	public final Set<String> folderMarkers = ConcurrentHashMap.newKeySet();
	/** Every blob the server was asked to copy from, as /container/name. */
	public final List<String> copies = new CopyOnWriteArrayList<>();
	/** Every request that stored content, as container/name. */
	public final List<String> uploads = new CopyOnWriteArrayList<>();
	/** Every request received, as METHOD path?query. */
	public final List<String> requests = new CopyOnWriteArrayList<>();
	/** The Authorization header of every request, {@code ""} when there was none. */
	public final List<String> authorizations = new CopyOnWriteArrayList<>();

	/** container/name -> block id -> content, until the block list is committed. */
	private final Map<String, Map<String, byte[]>> blocks = new ConcurrentHashMap<>();

	private final HttpServer server;

	public FakeAzure() throws IOException {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", this::handle);
		server.start();
	}

	public String endpoint() {
		return "http://127.0.0.1:" + server.getAddress().getPort();
	}

	public FakeAzure container(String name) {
		containers.computeIfAbsent(name, n -> new ConcurrentSkipListMap<>());
		return this;
	}

	public FakeAzure put(String container, String key, String content) {
		return put(container, key, content.getBytes(StandardCharsets.UTF_8));
	}

	public FakeAzure put(String container, String key, byte[] content) {
		container(container);
		containers.get(container).put(key, content);
		return this;
	}

	/** A folder the way Azure's own tools leave one: an empty blob marked hdi_isfolder. */
	public FakeAzure folder(String container, String name) {
		put(container, name, new byte[0]);
		folderMarkers.add(container + "/" + name);
		return this;
	}

	public String text(String container, String key) {
		byte[] content = containers.getOrDefault(container, new ConcurrentSkipListMap<>()).get(key);
		return content == null ? null : new String(content, StandardCharsets.UTF_8);
	}

	public boolean has(String container, String key) {
		return containers.getOrDefault(container, new ConcurrentSkipListMap<>()).containsKey(key);
	}

	@Override
	public void close() {
		server.stop(0);
	}

	private void handle(HttpExchange exchange) throws IOException {
		try (exchange) {
			String path = exchange.getRequestURI().getPath();
			String method = exchange.getRequestMethod();
			String rawQuery = exchange.getRequestURI().getRawQuery();
			Map<String, String> query = query(rawQuery);
			requests.add(method + " " + path + (rawQuery == null ? "" : "?" + rawQuery));
			String authorization = exchange.getRequestHeaders().getFirst("Authorization");
			authorizations.add(authorization == null ? "" : authorization);

			if (path.equals("/")) {
				listContainers(exchange);
				return;
			}
			String rest = path.substring(1);
			int slash = rest.indexOf('/');
			String container = slash < 0 ? rest : rest.substring(0, slash);
			String key = slash < 0 ? "" : rest.substring(slash + 1);
			NavigableMap<String, byte[]> objects = containers.get(container);
			if (objects == null) {
				error(exchange, 404, "ContainerNotFound", container, !method.equals("HEAD"));
				return;
			}
			if (key.isEmpty()) {
				listBlobs(exchange, container, objects, query);
				return;
			}
			switch (method) {
				case "HEAD" -> head(exchange, container, key, objects.get(key));
				case "GET" -> get(exchange, objects.get(key), key);
				case "PUT" -> put(exchange, container, key, query);
				case "DELETE" -> delete(exchange, container, key);
				default -> error(exchange, 405, "UnsupportedHttpVerb", method, true);
			}
		}
	}

	private void listContainers(HttpExchange exchange) throws IOException {
		var xml = new StringBuilder("\uFEFF<?xml version=\"1.0\" encoding=\"utf-8\"?><EnumerationResults><Containers>");
		for (String name : new TreeSet<>(containers.keySet())) {
			xml.append("<Container><Name>").append(escape(name)).append("</Name><Properties><Last-Modified>")
					.append(HTTP_DATE).append("</Last-Modified><Etag>\"0x1\"</Etag></Properties></Container>");
		}
		xml.append("</Containers><NextMarker /></EnumerationResults>");
		send(exchange, 200, xml.toString());
	}

	private void listBlobs(HttpExchange exchange, String container, NavigableMap<String, byte[]> objects,
			Map<String, String> query) throws IOException {
		String prefix = query.getOrDefault("prefix", "");
		String delimiter = query.get("delimiter");
		int maxResults = Integer.parseInt(query.getOrDefault("maxresults", "5000"));
		int start = Integer.parseInt(query.getOrDefault("marker", "0"));

		// Blobs and prefixes in name order, as the service returns them.
		var entries = new ArrayList<String[]>();
		String lastPrefix = null;
		for (var object : objects.tailMap(prefix, true).entrySet()) {
			String key = object.getKey();
			if (!key.startsWith(prefix)) {
				break;
			}
			int cut = delimiter == null ? -1 : key.indexOf(delimiter, prefix.length());
			if (cut >= 0) {
				String common = key.substring(0, cut + delimiter.length());
				if (!common.equals(lastPrefix)) {
					entries.add(new String[] { "prefix", common });
					lastPrefix = common;
				}
			} else {
				entries.add(new String[] { "blob", key, String.valueOf(object.getValue().length) });
			}
		}

		int end = Math.min(entries.size(), start + maxResults);
		var xml = new StringBuilder("\uFEFF<?xml version=\"1.0\" encoding=\"utf-8\"?><EnumerationResults ContainerName=\"")
				.append(escape(container)).append("\"><Prefix>").append(escape(prefix)).append("</Prefix><Blobs>");
		for (String[] entry : entries.subList(start, end)) {
			if (entry[0].equals("prefix")) {
				xml.append("<BlobPrefix><Name>").append(escape(entry[1])).append("</Name></BlobPrefix>");
			} else {
				xml.append("<Blob><Name>").append(escape(entry[1])).append("</Name><Properties><Last-Modified>")
						.append(HTTP_DATE).append("</Last-Modified><Etag>0x8DCetag</Etag><Content-Length>")
						.append(entry[2]).append("</Content-Length><BlobType>BlockBlob</BlobType>")
						.append("<AccessTier>Hot</AccessTier></Properties>");
				if (folderMarkers.contains(container + "/" + entry[1])) {
					xml.append("<Metadata><hdi_isfolder>true</hdi_isfolder></Metadata>");
				} else {
					xml.append("<Metadata />");
				}
				xml.append("</Blob>");
			}
		}
		xml.append("</Blobs>");
		if (end < entries.size()) {
			xml.append("<NextMarker>").append(end).append("</NextMarker>");
		} else {
			xml.append("<NextMarker />");
		}
		xml.append("</EnumerationResults>");
		send(exchange, 200, xml.toString());
	}

	private void head(HttpExchange exchange, String container, String key, byte[] content) throws IOException {
		if (content == null) {
			exchange.getResponseHeaders().set("x-ms-error-code", "BlobNotFound");
			exchange.sendResponseHeaders(404, -1);
			return;
		}
		exchange.getResponseHeaders().set("Content-Length", String.valueOf(content.length));
		exchange.getResponseHeaders().set("Last-Modified", HTTP_DATE);
		exchange.getResponseHeaders().set("ETag", "\"0x8DCetag\"");
		exchange.getResponseHeaders().set("x-ms-access-tier", "Hot");
		if (folderMarkers.contains(container + "/" + key)) {
			exchange.getResponseHeaders().set("x-ms-meta-hdi_isfolder", "true");
		}
		exchange.sendResponseHeaders(200, -1);
	}

	private void get(HttpExchange exchange, byte[] content, String key) throws IOException {
		if (content == null) {
			error(exchange, 404, "BlobNotFound", key, true);
			return;
		}
		exchange.sendResponseHeaders(200, content.length == 0 ? -1 : content.length);
		exchange.getResponseBody().write(content);
	}

	private void put(HttpExchange exchange, String container, String key, Map<String, String> query)
			throws IOException {
		String id = container + "/" + key;
		String comp = query.get("comp");

		if ("block".equals(comp)) {
			blocks.computeIfAbsent(id, k -> new ConcurrentHashMap<>())
					.put(query.get("blockid"), exchange.getRequestBody().readAllBytes());
			exchange.sendResponseHeaders(201, -1);
			return;
		}
		if ("blocklist".equals(comp)) {
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			Map<String, byte[]> staged = blocks.getOrDefault(id, Map.of());
			var content = new java.io.ByteArrayOutputStream();
			int at = 0;
			while ((at = body.indexOf("<Latest>", at)) >= 0) {
				int close = body.indexOf("</Latest>", at);
				byte[] block = staged.get(body.substring(at + 8, close));
				if (block == null) {
					error(exchange, 400, "InvalidBlockList", key, true);
					return;
				}
				content.write(block);
				at = close;
			}
			blocks.remove(id);
			containers.get(container).put(key, content.toByteArray());
			folderMarkers.remove(id);
			uploads.add(id);
			exchange.sendResponseHeaders(201, -1);
			return;
		}

		String copySource = exchange.getRequestHeaders().getFirst("x-ms-copy-source");
		if (copySource != null) {
			String sourcePath = URI.create(copySource).getPath();
			copies.add(sourcePath);
			String rest = sourcePath.substring(1);
			int slash = rest.indexOf('/');
			String sourceContainer = rest.substring(0, slash);
			String sourceKey = rest.substring(slash + 1);
			byte[] content = containers.getOrDefault(sourceContainer, new ConcurrentSkipListMap<>()).get(sourceKey);
			if (content == null) {
				error(exchange, 404, "BlobNotFound", sourcePath, true);
				return;
			}
			containers.get(container).put(key, content);
			exchange.getResponseHeaders().set("x-ms-copy-status", "success");
			exchange.sendResponseHeaders(202, -1);
			return;
		}

		if (!"BlockBlob".equals(exchange.getRequestHeaders().getFirst("x-ms-blob-type"))) {
			error(exchange, 400, "MissingRequiredHeader", "x-ms-blob-type", true);
			return;
		}
		if ("*".equals(exchange.getRequestHeaders().getFirst("If-None-Match"))
				&& containers.get(container).containsKey(key)) {
			error(exchange, 409, "BlobAlreadyExists", key, true);
			return;
		}
		containers.get(container).put(key, exchange.getRequestBody().readAllBytes());
		if ("true".equals(exchange.getRequestHeaders().getFirst("x-ms-meta-hdi_isfolder"))) {
			folderMarkers.add(id);
		} else {
			folderMarkers.remove(id);
			uploads.add(id);
		}
		exchange.getResponseHeaders().set("ETag", "\"0x8DCetag\"");
		exchange.sendResponseHeaders(201, -1);
	}

	private void delete(HttpExchange exchange, String container, String key) throws IOException {
		if (containers.get(container).remove(key) == null) {
			error(exchange, 404, "BlobNotFound", key, true);
			return;
		}
		folderMarkers.remove(container + "/" + key);
		exchange.sendResponseHeaders(202, -1);
	}

	private static void error(HttpExchange exchange, int status, String code, String resource, boolean body)
			throws IOException {
		exchange.getResponseHeaders().set("x-ms-error-code", code);
		if (!body) {
			exchange.sendResponseHeaders(status, -1);
			return;
		}
		send(exchange, status, "\uFEFF<?xml version=\"1.0\" encoding=\"utf-8\"?><Error><Code>" + code
				+ "</Code><Message>" + escape(resource) + "\nRequestId:1\nTime:2026-10-03T10:00:00Z</Message></Error>");
	}

	private static void send(HttpExchange exchange, int status, String xml) throws IOException {
		byte[] bytes = xml.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", "application/xml");
		exchange.sendResponseHeaders(status, bytes.length);
		exchange.getResponseBody().write(bytes);
	}

	private static Map<String, String> query(String raw) {
		var query = new HashMap<String, String>();
		if (raw == null || raw.isEmpty()) {
			return query;
		}
		for (String pair : raw.split("&")) {
			int eq = pair.indexOf('=');
			String name = eq < 0 ? pair : pair.substring(0, eq);
			String value = eq < 0 ? "" : pair.substring(eq + 1);
			query.put(URLDecoder.decode(name, StandardCharsets.UTF_8),
					URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8));
		}
		return query;
	}

	private static String escape(String text) {
		return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
	}
}
