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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Covers the credentials read from the environment and the Azure CLI's token output, without
 * running the CLI or reaching a token endpoint.
 */
class EnvironmentAndCliTest {

	private static final String KEY = ConnectionString.DEVELOPMENT_KEY;

	private static AzureCredentials settings(String profileAccount, Map<String, String> env) {
		return EnvironmentCredentials.fromStorageSettings(profileAccount, env::get);
	}

	@Test
	@DisplayName("A connection string in the environment supplies the key")
	void connectionStringFromTheEnvironment() {

		AzureCredentials credentials = settings("acct",
				Map.of("AZURE_STORAGE_CONNECTION_STRING", "AccountName=acct;AccountKey=" + KEY));

		assertEquals(AzureCredentials.Kind.SHARED_KEY, credentials.kind());
		assertEquals("acct", credentials.accountName());
		assertEquals(KEY, credentials.secret());
	}

	@Test
	@DisplayName("A profile without an account name takes the one in the connection string")
	void accountFromTheConnectionString() {
		AzureCredentials credentials = settings("",
				Map.of("AZURE_STORAGE_CONNECTION_STRING", "AccountName=fromenv;AccountKey=" + KEY));
		assertEquals("fromenv", credentials.accountName());
	}

	@Test
	@DisplayName("A connection string for another account is not pointed at the profile's")
	void connectionStringForAnotherAccount() {
		assertNull(settings("acct", Map.of("AZURE_STORAGE_CONNECTION_STRING", "AccountName=other;AccountKey=" + KEY)));
	}

	@Test
	@DisplayName("The emulator shortcut carries the emulator's endpoint")
	void developmentStorage() {
		AzureCredentials credentials = settings(null, Map.of("AZURE_STORAGE_CONNECTION_STRING", "UseDevelopmentStorage=true"));
		assertEquals("devstoreaccount1", credentials.accountName());
		assertEquals("http://127.0.0.1:10000/devstoreaccount1", credentials.endpoint());
	}

	@Test
	@DisplayName("The account and key variables work together, key before SAS")
	void accountAndKeyVariables() {

		AzureCredentials key = settings(null, Map.of("AZURE_STORAGE_ACCOUNT", "acct", "AZURE_STORAGE_KEY", KEY,
				"AZURE_STORAGE_SAS_TOKEN", "sv=1&sig=x"));
		assertEquals(AzureCredentials.Kind.SHARED_KEY, key.kind());
		assertEquals("acct", key.accountName());

		AzureCredentials sas = settings("acct", Map.of("AZURE_STORAGE_ACCOUNT", "ACCT", "AZURE_STORAGE_SAS_TOKEN", "?sv=1&sig=x"));
		assertEquals(AzureCredentials.Kind.SAS, sas.kind());
		assertEquals("sv=1&sig=x", sas.secret());
	}

	@Test
	@DisplayName("A key for another account, or with no account at all, is not used")
	void keyForAnotherAccount() {
		assertNull(settings("acct", Map.of("AZURE_STORAGE_ACCOUNT", "other", "AZURE_STORAGE_KEY", KEY)));
		assertNull(settings(null, Map.of("AZURE_STORAGE_KEY", KEY)));
		assertNull(settings("acct", Map.of()));
	}

	@Test
	@DisplayName("A token document gives a bearer token and when it expires")
	void parsesATokenDocument() {

		AzureCredentials absolute = EnvironmentCredentials.parseToken("acct",
				"{\"access_token\":\"tok\",\"expires_on\":\"1900000000\",\"token_type\":\"Bearer\"}");
		assertEquals(AzureCredentials.Kind.BEARER, absolute.kind());
		assertEquals("tok", absolute.secret());
		assertEquals(Instant.ofEpochSecond(1_900_000_000L), absolute.expiresAt());

		AzureCredentials relative = EnvironmentCredentials.parseToken("acct", "{\"access_token\":\"tok\",\"expires_in\":3600}");
		assertTrue(relative.expiresAt().isAfter(Instant.now().plusSeconds(3000)));

		assertNull(EnvironmentCredentials.parseToken("acct", "{\"error\":\"invalid_client\"}"));
		assertNull(EnvironmentCredentials.parseToken("acct", "<html>"));
	}

	@Test
	@DisplayName("The Azure CLI's token output is read, with its epoch expiry")
	void parsesCliOutput() throws Exception {

		AzureCredentials credentials = AzureCli.parseToken("acct", "{\n  \"accessToken\": \"eyJ0.tok\",\n"
				+ "  \"expiresOn\": \"2030-01-01 10:00:00.000000\",\n  \"expires_on\": 1900000000,\n"
				+ "  \"subscription\": \"s\",\n  \"tenant\": \"t\",\n  \"tokenType\": \"Bearer\"\n}");

		assertEquals(AzureCredentials.Kind.BEARER, credentials.kind());
		assertEquals("eyJ0.tok", credentials.secret());
		assertEquals("acct", credentials.accountName());
		assertEquals(Instant.ofEpochSecond(1_900_000_000L), credentials.expiresAt());
	}

	@Test
	@DisplayName("Older CLI output with only a local-time expiry still gives an expiry")
	void parsesOlderCliOutput() throws Exception {
		AzureCredentials credentials = AzureCli.parseToken("acct",
				"{\"accessToken\":\"tok\",\"expiresOn\":\"2030-01-01 10:00:00.000000\"}");
		assertNotNull(credentials.expiresAt());
		assertTrue(credentials.isUsable());
	}

	@Test
	@DisplayName("CLI output without a token is an error")
	void cliOutputWithoutAToken() {
		assertThrows(IOException.class, () -> AzureCli.parseToken("acct", "{}"));
		assertThrows(IOException.class, () -> AzureCli.parseToken("acct", "not json"));
	}

	@Test
	@DisplayName("A CLI that is signed out asks for a sign-in; anything else reports itself")
	void classifiesCliFailures() {

		assertInstanceOf(AzureCli.LoginRequiredException.class,
				AzureCli.classify(null, "ERROR: Please run 'az login' to setup account."));
		assertInstanceOf(AzureCli.LoginRequiredException.class, AzureCli.classify("contoso.com",
				"ERROR: AADSTS70043: The refresh token has expired or is invalid due to sign-in frequency checks."));

		IOException other = AzureCli.classify(null, "ERROR: The command failed with an unexpected error.\nmore");
		assertTrue(!(other instanceof AzureCli.LoginRequiredException));
		assertTrue(other.getMessage().contains("unexpected error"), other.getMessage());
	}
}
