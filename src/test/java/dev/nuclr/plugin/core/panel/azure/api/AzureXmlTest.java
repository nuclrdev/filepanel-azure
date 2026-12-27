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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import javax.xml.stream.XMLStreamException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Covers reading the Blob Storage documents: listings with every shape a folder takes, container
 * listings, error bodies and the user delegation key, and the two bodies the plugin writes.
 */
class AzureXmlTest {

	private static final String DATE = "Sat, 03 Oct 2026 10:00:00 GMT";

	private static final long DATE_MILLIS = Instant.parse("2026-10-03T10:00:00Z").toEpochMilli();

	private static AzureXml.ListPage list(String blobs, String prefix) throws XMLStreamException {
		String xml = "\uFEFF<?xml version=\"1.0\" encoding=\"utf-8\"?>"
				+ "<EnumerationResults ServiceEndpoint=\"https://acct.blob.core.windows.net/\" ContainerName=\"docs\">"
				+ "<Prefix>" + prefix + "</Prefix><Delimiter>/</Delimiter><MaxResults>1000</MaxResults>" + blobs
				+ "</EnumerationResults>";
		return AzureXml.parseListBlobs(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)), prefix);
	}

	private static String blob(String name, long size, String extra) {
		return "<Blob><Name>" + name + "</Name><Properties><Creation-Time>" + DATE + "</Creation-Time><Last-Modified>"
				+ DATE + "</Last-Modified><Etag>0x8DCA1B2C3D4E5F6</Etag><Content-Length>" + size
				+ "</Content-Length><Content-Type>text/plain</Content-Type><BlobType>BlockBlob</BlobType>"
				+ "<AccessTier>Cool</AccessTier><AccessTierInferred>true</AccessTierInferred>"
				+ "<LeaseStatus>unlocked</LeaseStatus></Properties>" + extra + "</Blob>";
	}

	private static List<String> keys(AzureXml.ListPage page) {
		return page.entries().stream().map(AzureObjectEntry::key).toList();
	}

	@Test
	@DisplayName("A listing splits blobs from the folders beneath them")
	void parsesBlobsAndFolders() throws Exception {

		AzureXml.ListPage page = list("<Blobs>" + blob("reports/q1.pdf", 2048, "<Metadata />")
				+ "<BlobPrefix><Name>reports/2026/</Name></BlobPrefix></Blobs><NextMarker />", "reports/");

		assertEquals(2, page.entries().size());
		AzureObjectEntry file = page.entries().get(0);
		assertEquals("reports/q1.pdf", file.key());
		assertEquals("q1.pdf", file.name());
		assertFalse(file.folder());
		assertEquals(2048, file.size());
		assertEquals(DATE_MILLIS, file.lastModified());
		assertEquals("Cool", file.accessTier());
		assertEquals("0x8DCA1B2C3D4E5F6", file.etag());

		AzureObjectEntry folder = page.entries().get(1);
		assertTrue(folder.folder());
		assertEquals("reports/2026/", folder.key());
		assertFalse(page.hasMore());
		assertNull(page.nextContinuationToken());
	}

	@Test
	@DisplayName("A folder marker and the prefix it stands for are one folder")
	void markerAndPrefixAreOneFolder() throws Exception {

		// What Storage Explorer and azcopy leave behind: an empty blob "logs" marked hdi_isfolder,
		// next to the "logs/" prefix of the blobs inside it.
		AzureXml.ListPage page = list("<Blobs>"
				+ blob("logs", 0, "<Metadata><hdi_isfolder>true</hdi_isfolder></Metadata>")
				+ "<BlobPrefix><Name>logs/</Name></BlobPrefix></Blobs>", "");

		assertEquals(List.of("logs/"), keys(page));
		assertTrue(page.entries().get(0).folder());
	}

	@Test
	@DisplayName("An empty folder, known only by its marker, is still a folder")
	void markerAloneIsAFolder() throws Exception {
		AzureXml.ListPage page = list("<Blobs>"
				+ blob("a/empty", 0, "<Metadata><Hdi_IsFolder>true</Hdi_IsFolder></Metadata>") + "</Blobs>", "a/");
		assertEquals(List.of("a/empty/"), keys(page));
	}

	@Test
	@DisplayName("A real directory on a hierarchical account is a folder")
	void directoryResourceIsAFolder() throws Exception {
		AzureXml.ListPage page = list("<Blobs><Blob><Name>data</Name><Properties><Content-Length>0</Content-Length>"
				+ "<ResourceType>directory</ResourceType></Properties></Blob></Blobs>", "");
		assertEquals(List.of("data/"), keys(page));
	}

	@Test
	@DisplayName("A zero-byte name ending in a slash is shown as a folder, not an empty file")
	void placeholderBecomesAFolder() throws Exception {
		AzureXml.ListPage page = list("<Blobs>" + blob("a/b/", 0, "") + blob("a/c.txt", 1, "") + "</Blobs>", "a/");
		assertEquals(List.of("a/b/", "a/c.txt"), keys(page));
		assertTrue(page.entries().get(0).folder());
	}

	@Test
	@DisplayName("A folder's own placeholder is not listed inside itself")
	void ownPlaceholderIsSkipped() throws Exception {
		AzureXml.ListPage page = list("<Blobs>" + blob("a/", 0, "") + blob("a/c.txt", 1, "") + "</Blobs>", "a/");
		assertEquals(List.of("a/c.txt"), keys(page));
	}

	@Test
	@DisplayName("A blob that is false about being a folder is a file")
	void falseMarkerIsAFile() throws Exception {
		AzureXml.ListPage page = list("<Blobs>"
				+ blob("notes", 12, "<Metadata><hdi_isfolder>false</hdi_isfolder></Metadata>") + "</Blobs>", "");
		assertFalse(page.entries().get(0).folder());
	}

	@Test
	@DisplayName("Metadata named like listing elements does not disturb the blob")
	void metadataCannotImpersonateFields() throws Exception {

		AzureXml.ListPage page = list("<Blobs>" + blob("a.txt", 7,
				"<Metadata><Name>other.txt</Name><NextMarker>zzz</NextMarker><AccessTier>Archive</AccessTier></Metadata>")
				+ "</Blobs><NextMarker />", "");

		AzureObjectEntry entry = page.entries().get(0);
		assertEquals("a.txt", entry.key());
		assertEquals("Cool", entry.accessTier());
		assertFalse(page.hasMore());
	}

	@Test
	@DisplayName("A truncated listing reports its marker")
	void markerIsRead() throws Exception {
		AzureXml.ListPage page = list("<Blobs>" + blob("a.txt", 1, "")
				+ "</Blobs><NextMarker>2!76!MDAwMDA5IWIudHh0</NextMarker>", "");
		assertTrue(page.hasMore());
		assertEquals("2!76!MDAwMDA5IWIudHh0", page.nextContinuationToken());
	}

	@Test
	@DisplayName("Names with characters XML escapes come back whole")
	void unescapesNames() throws Exception {
		AzureXml.ListPage page = list("<Blobs>" + blob("a &amp; b &lt;1&gt;.txt", 1, "") + "</Blobs>", "");
		assertEquals("a & b <1>.txt", page.entries().get(0).key());
	}

	@Test
	@DisplayName("An unparseable timestamp does not break a listing")
	void badTimestampIsTolerated() throws Exception {
		AzureXml.ListPage page = list("<Blobs><Blob><Name>a.txt</Name><Properties><Last-Modified>yesterday"
				+ "</Last-Modified><Content-Length>3</Content-Length></Properties></Blob></Blobs>", "");
		assertEquals(-1, page.entries().get(0).lastModified());
		assertEquals(3, page.entries().get(0).size());
	}

	@Test
	@DisplayName("A document that is not XML is an error, not an empty folder")
	void malformedListing() {
		assertThrows(XMLStreamException.class, () -> AzureXml.parseListBlobs(
				new ByteArrayInputStream("<html><body>proxy sign-in".getBytes(StandardCharsets.UTF_8)), ""));
	}

	@Test
	@DisplayName("Container listings carry names and dates, and their marker")
	void parsesContainers() throws Exception {

		String xml = "\uFEFF<?xml version=\"1.0\" encoding=\"utf-8\"?><EnumerationResults ServiceEndpoint=\"https://a/\">"
				+ "<Containers><Container><Name>assets</Name><Properties><Last-Modified>" + DATE + "</Last-Modified>"
				+ "<Etag>\"0x1\"</Etag><LeaseStatus>unlocked</LeaseStatus></Properties>"
				+ "<Metadata><Name>impostor</Name></Metadata></Container>"
				+ "<Container><Name>logs</Name><Properties /></Container></Containers>"
				+ "<NextMarker>/acct/more</NextMarker></EnumerationResults>";

		AzureXml.ContainerPage page =
				AzureXml.parseListContainers(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));

		assertEquals(List.of("assets", "logs"), page.containers().stream().map(AzureContainerEntry::name).toList());
		assertEquals(DATE_MILLIS, page.containers().get(0).modified());
		assertEquals(-1, page.containers().get(1).modified());
		assertEquals("/acct/more", page.nextMarker());
	}

	@Test
	@DisplayName("An error document yields its code and the first line of its message")
	void parsesErrorDocument() {

		AzureXml.ErrorDocument error = AzureXml.parseError(("\uFEFF<?xml version=\"1.0\" encoding=\"utf-8\"?><Error>"
				+ "<Code>AuthorizationPermissionMismatch</Code><Message>This request is not authorized to perform "
				+ "this operation using this permission.\nRequestId:4f2f0a2e-001e-0042-1a2b-3c4d5e000000\n"
				+ "Time:2026-12-27T10:00:00.0000000Z</Message></Error>").getBytes(StandardCharsets.UTF_8));

		assertNotNull(error);
		assertEquals("AuthorizationPermissionMismatch", error.code());
		assertEquals("This request is not authorized to perform this operation using this permission.", error.message());
	}

	@Test
	@DisplayName("A body that is not an error document reads as no error")
	void nonErrorBodiesAreNotErrors() {
		assertNull(AzureXml.parseError(null));
		assertNull(AzureXml.parseError(new byte[0]));
		assertNull(AzureXml.parseError("<html>Bad gateway</html>".getBytes(StandardCharsets.UTF_8)));
		assertNull(AzureXml.parseError("<Error><Code>".getBytes(StandardCharsets.UTF_8)));
	}

	@Test
	@DisplayName("A user delegation key is read whole")
	void parsesUserDelegationKey() {

		Sas.UserDelegationKey key = AzureXml.parseUserDelegationKey(("\uFEFF<?xml version=\"1.0\" encoding=\"utf-8\"?>"
				+ "<UserDelegationKey><SignedOid>oid-1</SignedOid><SignedTid>tid-1</SignedTid>"
				+ "<SignedStart>2026-12-27T09:00:00Z</SignedStart><SignedExpiry>2026-12-29T09:00:00Z</SignedExpiry>"
				+ "<SignedService>b</SignedService><SignedVersion>2021-08-06</SignedVersion>"
				+ "<Value>c2VjcmV0</Value></UserDelegationKey>").getBytes(StandardCharsets.UTF_8));

		assertEquals(new Sas.UserDelegationKey("oid-1", "tid-1", "2026-12-27T09:00:00Z", "2026-12-29T09:00:00Z",
				"b", "2021-08-06", "c2VjcmV0"), key);
		assertNull(AzureXml.parseUserDelegationKey("<UserDelegationKey />".getBytes(StandardCharsets.UTF_8)));
		assertNull(AzureXml.parseUserDelegationKey(new byte[0]));
	}

	@Test
	@DisplayName("The block list names every block, in order")
	void buildsBlockList() {
		assertEquals("<?xml version=\"1.0\" encoding=\"utf-8\"?><BlockList><Latest>MDAwMDAwMDA=</Latest>"
				+ "<Latest>MDAwMDAwMDE=</Latest></BlockList>",
				new String(AzureXml.blockListBody(List.of("MDAwMDAwMDA=", "MDAwMDAwMDE=")), StandardCharsets.UTF_8));
	}

	@Test
	@DisplayName("The delegation key request states its window in whole seconds")
	void buildsKeyInfo() {
		assertEquals("<?xml version=\"1.0\" encoding=\"utf-8\"?><KeyInfo><Start>2026-12-27T10:00:00Z</Start>"
				+ "<Expiry>2026-12-28T10:00:00Z</Expiry></KeyInfo>",
				new String(AzureXml.keyInfoBody(Instant.parse("2026-12-27T10:00:00.750Z"),
						Instant.parse("2026-12-28T10:00:00Z")), StandardCharsets.UTF_8));
	}

	@Test
	@DisplayName("Names and prefixes reduce to their last segment")
	void lastSegment() {
		assertEquals("c.txt", AzureObjectEntry.lastSegment("a/b/c.txt"));
		assertEquals("b", AzureObjectEntry.lastSegment("a/b/"));
		assertEquals("top", AzureObjectEntry.lastSegment("top"));
		assertEquals("", AzureObjectEntry.lastSegment(""));
	}
}
