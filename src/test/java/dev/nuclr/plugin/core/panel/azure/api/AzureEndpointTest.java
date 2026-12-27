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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.nuclr.plugin.core.panel.azure.auth.AzureCredentials;
import dev.nuclr.plugin.core.panel.azure.auth.AzureProfile;

/**
 * Covers request addressing: which host a call goes to, how names are encoded into the URL, and
 * where a SAS token travels.
 */
class AzureEndpointTest {

	private static final AzureCredentials KEY = AzureCredentials.sharedKey("MyAccount", "a2V5");

	private AzureProfile profile;

	@BeforeEach
	void reset() {
		profile = new AzureProfile();
		profile.setAccountName("MyAccount");
	}

	@Test
	@DisplayName("The account is the host, the container and blob the path")
	void publicCloudAddressing() {

		AzureEndpoint.Target target = new AzureEndpoint(profile).target(KEY, "photos", "2026/cat.jpg", Map.of());

		assertEquals("https://myaccount.blob.core.windows.net/photos/2026/cat.jpg", target.uri().toString());
		assertEquals("/photos/2026/cat.jpg", target.rawPath());
	}

	@Test
	@DisplayName("With no container the request addresses the account")
	void accountRoot() {
		AzureEndpoint.Target target = new AzureEndpoint(profile).target(KEY, null, null, Map.of("comp", "list"));
		assertEquals("https://myaccount.blob.core.windows.net/?comp=list", target.uri().toString());
		assertEquals("/", target.rawPath());
	}

	@Test
	@DisplayName("Blob names are percent-encoded, slashes kept")
	void encodesBlobNames() {

		AzureEndpoint.Target target = new AzureEndpoint(profile)
				.target(KEY, "docs", "Q4 report+final/r\u00e9sum\u00e9 #1?.pdf", Map.of());

		assertEquals("/docs/Q4%20report%2Bfinal/r%C3%A9sum%C3%A9%20%231%3F.pdf", target.rawPath());
	}

	@Test
	@DisplayName("Query parameters are encoded and sorted")
	void encodesTheQuery() {

		var query = new LinkedHashMap<String, String>();
		query.put("restype", "container");
		query.put("prefix", "a b/c&d");
		query.put("comp", "list");

		AzureEndpoint.Target target = new AzureEndpoint(profile).target(KEY, "docs", null, query);

		assertEquals("https://myaccount.blob.core.windows.net/docs?comp=list&prefix=a%20b%2Fc%26d&restype=container",
				target.uri().toString());
	}

	@Test
	@DisplayName("A SAS token rides on every request, untouched")
	void appendsTheSas() {

		AzureCredentials sas = AzureCredentials.sas("myaccount", "?sv=2021-08-06&sr=c&sig=a%2Bb%3D");
		var endpoint = new AzureEndpoint(profile);

		assertEquals("https://myaccount.blob.core.windows.net/docs/a.txt?sv=2021-08-06&sr=c&sig=a%2Bb%3D",
				endpoint.target(sas, "docs", "a.txt", Map.of()).uri().toString());
		assertEquals("https://myaccount.blob.core.windows.net/docs?comp=list&sv=2021-08-06&sr=c&sig=a%2Bb%3D",
				endpoint.target(sas, "docs", null, Map.of("comp", "list")).uri().toString());
	}

	@Test
	@DisplayName("A custom endpoint replaces the host, and may carry the account in its path")
	void customEndpoint() {

		profile.setEndpoint("http://127.0.0.1:10000/devstoreaccount1/");
		AzureEndpoint.Target target = new AzureEndpoint(profile).target(KEY, "docs", "a.txt", Map.of());

		assertEquals("http://127.0.0.1:10000/devstoreaccount1/docs/a.txt", target.uri().toString());
		assertEquals("/devstoreaccount1/docs/a.txt", target.rawPath());
	}

	@Test
	@DisplayName("An endpoint that came with the credentials wins over the profile's")
	void credentialEndpointWins() {
		profile.setEndpoint("https://profile.example");
		AzureCredentials elsewhere = KEY.at("myaccount", "https://myaccount.blob.core.chinacloudapi.cn");
		assertEquals("https://myaccount.blob.core.chinacloudapi.cn", new AzureEndpoint(profile).baseUrl(elsewhere));
	}

	@Test
	@DisplayName("An endpoint is tidied: scheme added, trailing slashes and a pasted SAS removed")
	void normalisesEndpoints() {
		assertEquals("https://acct.blob.core.windows.net", AzureEndpoint.normaliseEndpoint(" acct.blob.core.windows.net/ "));
		assertEquals("http://localhost:10000/dev", AzureEndpoint.normaliseEndpoint("http://localhost:10000/dev//"));
		assertEquals("https://acct.blob.core.windows.net/c",
				AzureEndpoint.normaliseEndpoint("https://acct.blob.core.windows.net/c?sv=1&sig=secret"));
	}

	@Test
	@DisplayName("The address copied to the clipboard needs no credentials to build")
	void profileUrl() {
		var endpoint = new AzureEndpoint(profile);
		assertEquals("https://myaccount.blob.core.windows.net/docs/a%20b.txt", endpoint.profileUrl("docs", "a b.txt"));
		assertEquals("https://myaccount.blob.core.windows.net/docs", endpoint.profileUrl("docs", null));
		profile.setAccountName("");
		assertNull(endpoint.profileUrl("docs", "a.txt"));
	}

	@Test
	@DisplayName("A sign-in token only travels over TLS, or to this machine")
	void tokensNeedTls() {

		var endpoint = new AzureEndpoint(profile);
		assertTrue(endpoint.isSafeForTokens(KEY));

		profile.setEndpoint("http://127.0.0.1:10000/devstoreaccount1");
		assertTrue(endpoint.isSafeForTokens(KEY));
		profile.setEndpoint("http://localhost:10000");
		assertTrue(endpoint.isSafeForTokens(KEY));

		profile.setEndpoint("http://storage.internal.example");
		assertFalse(endpoint.isSafeForTokens(KEY));
	}
}
