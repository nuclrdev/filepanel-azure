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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Pins the two signatures the plugin computes itself: Shared Key request signing and the shared
 * access signature behind a share link. A signature that is one newline out is refused by the
 * service with no hint as to which field moved, so the strings are compared whole, and the HMACs
 * against values computed independently.
 */
class SigningTest {

	/** The storage emulator's published development key. */
	private static final String KEY =
			"Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";

	@Test
	@DisplayName("The string to sign matches the example in the Blob Storage documentation")
	void sharedKeyStringToSign() {

		var query = new LinkedHashMap<String, String>();
		query.put("timeout", "20");
		query.put("restype", "container");
		query.put("comp", "metadata");
		var headers = new LinkedHashMap<String, String>();
		headers.put("x-ms-version", "2015-02-21");
		headers.put("x-ms-date", "Fri, 26 Jun 2015 23:39:12 GMT");

		String toSign = SharedKey.stringToSign("myaccount", "GET", "/mycontainer", query, headers, 0);

		assertEquals("GET\n\n\n\n\n\n\n\n\n\n\n\nx-ms-date:Fri, 26 Jun 2015 23:39:12 GMT\nx-ms-version:2015-02-21\n"
				+ "/myaccount/mycontainer\ncomp:metadata\nrestype:container\ntimeout:20", toSign);
		assertEquals("SharedKey myaccount:1u9lui2jDxj0+fpbHjQ5m5NnastJRSYM+PSmfi8TXx4=",
				SharedKey.authorization("myaccount", KEY, "GET", "/mycontainer", query, headers, 0));
	}

	@Test
	@DisplayName("An upload signs its length, type and conditions in their fixed places")
	void sharedKeySignsStandardHeaders() {

		var headers = new LinkedHashMap<String, String>();
		headers.put("Content-Type", "text/plain");
		headers.put("If-None-Match", "*");
		headers.put("x-ms-blob-type", "BlockBlob");
		headers.put("X-Ms-Date", "Sun, 27 Dec 2026 10:00:00 GMT");
		headers.put("x-ms-meta-hdi_isfolder", " true ");

		String toSign = SharedKey.stringToSign("acct", "put", "/c/a%20b.txt", Map.of(), headers, 5);

		assertEquals("PUT\n\n\n5\n\ntext/plain\n\n\n\n*\n\n\n"
				+ "x-ms-blob-type:BlockBlob\nx-ms-date:Sun, 27 Dec 2026 10:00:00 GMT\nx-ms-meta-hdi_isfolder:true\n"
				+ "/acct/c/a%20b.txt", toSign);
	}

	@Test
	@DisplayName("A request with no body signs an empty length, not a zero")
	void sharedKeyEmptyLength() {
		String toSign = SharedKey.stringToSign("acct", "PUT", "/c/empty", Map.of(), Map.of(), 0);
		assertTrue(toSign.startsWith("PUT\n\n\n\n\n"), toSign);
	}

	@Test
	@DisplayName("The account root and the emulator's doubled account name are both addressed")
	void sharedKeyCanonicalResource() {
		assertTrue(SharedKey.stringToSign("acct", "GET", "", Map.of("comp", "list"), Map.of(), 0)
				.endsWith("\n/acct/\ncomp:list"));
		assertTrue(SharedKey.stringToSign("devstoreaccount1", "GET", "/devstoreaccount1/c", Map.of(), Map.of(), 0)
				.endsWith("\n/devstoreaccount1/devstoreaccount1/c"));
	}

	@Test
	@DisplayName("A share link signed with the account key is a read-only SAS for that one blob")
	void serviceSas() {

		String sas = Sas.forBlob("acct", KEY, "reports", "2026/q4 report.pdf",
				Instant.parse("2026-12-27T10:00:00.900Z"), Instant.parse("2026-12-28T10:00:00Z"), true);

		assertEquals("sv=2021-08-06&st=2026-12-27T10%3A00%3A00Z&se=2026-12-28T10%3A00%3A00Z&sr=b&sp=r&spr=https"
				+ "&sig=t6KtIGUxI4jn6CKxkZ8tUP55lDNYfFA%2FXGBmTWGX60A%3D", sas);
	}

	@Test
	@DisplayName("A link to a plain-http endpoint does not demand https")
	void serviceSasOverHttp() {
		String sas = Sas.forBlob("acct", KEY, "c", "a.txt",
				Instant.parse("2026-12-27T10:00:00Z"), Instant.parse("2026-12-28T10:00:00Z"), false);
		assertFalse(sas.contains("spr="), sas);
	}

	@Test
	@DisplayName("A share link signed with a user delegation key names the key it was signed with")
	void userDelegationSas() {

		var key = new Sas.UserDelegationKey("oid-1", "tid-1", "2026-12-27T09:00:00Z", "2026-12-29T09:00:00Z",
				"b", "2021-08-06", "c2VjcmV0LWRlbGVnYXRpb24ta2V5");

		String sas = Sas.forBlob("acct", key, "reports", "a.txt",
				Instant.parse("2026-12-27T10:00:00Z"), Instant.parse("2026-12-28T10:00:00Z"), true);

		assertEquals("sv=2021-08-06&st=2026-12-27T10%3A00%3A00Z&se=2026-12-28T10%3A00%3A00Z&sr=b&sp=r&spr=https"
				+ "&skoid=oid-1&sktid=tid-1&skt=2026-12-27T09%3A00%3A00Z&ske=2026-12-29T09%3A00%3A00Z&sks=b"
				+ "&skv=2021-08-06&sig=QsURXoFHKYxq0phMFSS%2BPxWGo6N%2Bb2PBYo3cQYCrRyY%3D", sas);
		assertFalse(key.toString().contains("c2VjcmV0"), "a delegation key never prints its value");
	}
}
