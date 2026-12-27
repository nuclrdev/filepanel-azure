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
package dev.nuclr.plugin.core.panel.azure.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.nuclr.plugin.core.panel.azure.auth.AzureProfile.AuthMode;

/** Covers how whatever was pasted into the secret field is read: key, SAS, SAS URL or connection string. */
class CredentialsInterpretTest {

	private static final String KEY = ConnectionString.DEVELOPMENT_KEY;

	private static final String SAS = "sv=2021-08-06&sr=c&sp=rl&se=2027-01-01T00:00:00Z&sig=abc%2Bdef%3D";

	@Test
	@DisplayName("A base64 account key signs requests")
	void anAccountKey() throws Exception {

		AzureCredentials credentials = CredentialsResolver.interpret("acct", "  " + KEY + "\n", AuthMode.ACCOUNT_KEY);

		assertEquals(AzureCredentials.Kind.SHARED_KEY, credentials.kind());
		assertEquals(KEY, credentials.secret());
		assertEquals("acct", credentials.accountName());
		assertNull(credentials.endpoint());
		assertNull(credentials.expiresAt());
	}

	@Test
	@DisplayName("Text that is not base64 is refused before any request is sent")
	void notAKey() {
		IOException failure = assertThrows(IOException.class,
				() -> CredentialsResolver.interpret("acct", "my password!", AuthMode.ACCOUNT_KEY));
		assertTrue(failure.getMessage().contains("not an account key"), failure.getMessage());
	}

	@Test
	@DisplayName("A SAS token is used as it is, with or without its question mark")
	void aSasToken() throws Exception {
		assertEquals(SAS, CredentialsResolver.interpret("acct", SAS, AuthMode.SAS_TOKEN).secret());
		AzureCredentials withMark = CredentialsResolver.interpret("acct", "?" + SAS, AuthMode.SAS_TOKEN);
		assertEquals(AzureCredentials.Kind.SAS, withMark.kind());
		assertEquals(SAS, withMark.secret());
	}

	@Test
	@DisplayName("A whole SAS URL gives up its token")
	void aSasUrl() throws Exception {
		AzureCredentials credentials = CredentialsResolver.interpret("acct",
				"https://acct.blob.core.windows.net/reports?" + SAS, AuthMode.SAS_TOKEN);
		assertEquals(SAS, credentials.secret());
	}

	@Test
	@DisplayName("A SAS pasted into an account-key profile still works as a SAS")
	void aSasInAKeyProfile() throws Exception {
		assertEquals(AzureCredentials.Kind.SAS, CredentialsResolver.interpret("acct", SAS, AuthMode.ACCOUNT_KEY).kind());
	}

	@Test
	@DisplayName("A SAS profile given something without a signature says so")
	void notASas() {
		IOException failure = assertThrows(IOException.class,
				() -> CredentialsResolver.interpret("acct", KEY, AuthMode.SAS_TOKEN));
		assertTrue(failure.getMessage().contains("sig="), failure.getMessage());
	}

	@Test
	@DisplayName("A connection string with a key becomes that key")
	void aConnectionStringWithAKey() throws Exception {

		AzureCredentials credentials = CredentialsResolver.interpret("acct",
				"DefaultEndpointsProtocol=https;AccountName=acct;AccountKey=" + KEY + ";EndpointSuffix=core.windows.net",
				AuthMode.ACCOUNT_KEY);

		assertEquals(AzureCredentials.Kind.SHARED_KEY, credentials.kind());
		assertEquals(KEY, credentials.secret());
		assertNull(credentials.endpoint(), "the public cloud needs no endpoint of its own");
	}

	@Test
	@DisplayName("A connection string for a sovereign cloud carries its endpoint")
	void aConnectionStringForAnotherCloud() throws Exception {

		AzureCredentials credentials = CredentialsResolver.interpret("acct",
				"DefaultEndpointsProtocol=https;AccountName=acct;AccountKey=" + KEY + ";EndpointSuffix=core.chinacloudapi.cn",
				AuthMode.ACCOUNT_KEY);

		assertEquals("https://acct.blob.core.chinacloudapi.cn", credentials.endpoint());
	}

	@Test
	@DisplayName("A connection string with a SAS becomes that SAS")
	void aConnectionStringWithASas() throws Exception {

		AzureCredentials credentials = CredentialsResolver.interpret("acct",
				"BlobEndpoint=https://acct.blob.core.windows.net/;SharedAccessSignature=" + SAS, AuthMode.SAS_TOKEN);

		assertEquals(AzureCredentials.Kind.SAS, credentials.kind());
		assertEquals(SAS, credentials.secret());
		assertEquals("https://acct.blob.core.windows.net/", credentials.endpoint());
	}

	@Test
	@DisplayName("A connection string for a different account is refused")
	void aConnectionStringForAnotherAccount() {
		IOException failure = assertThrows(IOException.class, () -> CredentialsResolver.interpret("acct",
				"AccountName=other;AccountKey=" + KEY, AuthMode.ACCOUNT_KEY));
		assertTrue(failure.getMessage().contains("other"), failure.getMessage());
	}

	@Test
	@DisplayName("A connection string with nothing to sign with is refused")
	void aConnectionStringWithoutASecret() {
		assertThrows(IOException.class,
				() -> CredentialsResolver.interpret("acct", "AccountName=acct;EndpointSuffix=core.windows.net",
						AuthMode.ACCOUNT_KEY));
	}

	@Test
	@DisplayName("Credentials never print their secret")
	void credentialsDoNotLeakTheSecret() throws Exception {
		AzureCredentials credentials = CredentialsResolver.interpret("acct", KEY, AuthMode.ACCOUNT_KEY);
		assertFalse(credentials.toString().contains(KEY));
		assertFalse(AzureCredentials.bearer("acct", "eyJ0eXAi.token", null).toString().contains("eyJ0eXAi"));
	}
}
