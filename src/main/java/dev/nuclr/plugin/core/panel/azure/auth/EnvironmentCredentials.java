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

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.function.UnaryOperator;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * The ambient credential sources: environment variables, and the identity attached to the machine
 * the commander is running on.
 *
 * <p>This is what makes the "Environment / managed identity" profile mode work - a user on an Azure
 * VM or in a container with a managed identity can open the panel and browse straight away, with
 * nothing typed. The order is the one the Azure tools use, most explicit first:
 *
 * <ol>
 *   <li>{@code AZURE_STORAGE_CONNECTION_STRING};</li>
 *   <li>{@code AZURE_STORAGE_ACCOUNT} with {@code AZURE_STORAGE_KEY} or
 *       {@code AZURE_STORAGE_SAS_TOKEN};</li>
 *   <li>a service principal in {@code AZURE_TENANT_ID}, {@code AZURE_CLIENT_ID} and
 *       {@code AZURE_CLIENT_SECRET}, the way a CI runner is usually set up;</li>
 *   <li>the managed identity: the App Service or Container Apps endpoint when the environment names
 *       one, otherwise the VM's instance metadata service.</li>
 * </ol>
 *
 * <p>Every network lookup here has a short timeout: off Azure the metadata address simply does not
 * answer, and the panel must not hang waiting to discover that.
 */
@Slf4j
public final class EnvironmentCredentials {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	/** The link-local metadata address; unreachable anywhere but an Azure VM. */
	private static final String IMDS_TOKEN_URL = "http://169.254.169.254/metadata/identity/oauth2/token";

	/** Short, because the common case off Azure is no answer at all. */
	private static final Duration IMDS_TIMEOUT = Duration.ofSeconds(2);

	private static final Duration TOKEN_TIMEOUT = Duration.ofSeconds(15);

	private static final HttpClient HTTP = HttpClient.newBuilder()
			.connectTimeout(IMDS_TIMEOUT)
			.build();

	private EnvironmentCredentials() {}

	/**
	 * Resolve credentials from the ambient environment.
	 *
	 * @param profileAccount the account the profile names, or blank to take it from the environment
	 * @return the credentials found, or {@code null} when the environment provides none
	 * @throws IOException when the environment has credentials but no storage account to use them on
	 */
	public static AzureCredentials resolve(String profileAccount) throws IOException {
		return resolve(profileAccount, System::getenv);
	}

	/**
	 * Resolve credentials from an explicit set of variables, as tests do.
	 *
	 * @param profileAccount the account the profile names, or blank to take it from the environment
	 * @param env            looks up one variable; {@code null} when unset
	 * @return the credentials found, or {@code null} when the environment provides none
	 * @throws IOException when the environment has credentials but no storage account to use them on
	 */
	static AzureCredentials resolve(String profileAccount, UnaryOperator<String> env) throws IOException {

		AzureCredentials fromSettings = fromStorageSettings(profileAccount, env);
		if (fromSettings != null) {
			return fromSettings;
		}

		String account = firstNonBlank(profileAccount, env.apply("AZURE_STORAGE_ACCOUNT"));

		AzureCredentials token = fromServicePrincipal(account, env);
		if (token == null) {
			token = fromManagedIdentity(account, env);
		}
		if (token == null) {
			return null;
		}
		if (account == null) {
			throw new IOException("The environment has an Azure identity but names no storage account. "
					+ "Set the account name in the profile, or AZURE_STORAGE_ACCOUNT.");
		}
		return token;
	}

	/** The connection string, or the account name with a key or SAS token beside it. */
	static AzureCredentials fromStorageSettings(String profileAccount, UnaryOperator<String> env) {

		ConnectionString connection = ConnectionString.parse(env.apply("AZURE_STORAGE_CONNECTION_STRING"));
		if (connection != null) {
			String account = firstNonBlank(profileAccount, connection.accountName());
			// A connection string for another account must not be pointed at the profile's.
			boolean sameAccount = connection.accountName() == null || connection.accountName().equalsIgnoreCase(account);
			if (account != null && sameAccount) {
				if (connection.accountKey() != null) {
					log.info("Using the account key in AZURE_STORAGE_CONNECTION_STRING for {}", account);
					return AzureCredentials.sharedKey(account, connection.accountKey())
							.at(account, connection.customBlobEndpoint());
				}
				if (connection.sasToken() != null) {
					log.info("Using the SAS in AZURE_STORAGE_CONNECTION_STRING for {}", account);
					return AzureCredentials.sas(account, connection.sasToken())
							.at(account, connection.customBlobEndpoint());
				}
			}
		}

		String environmentAccount = blankToNull(env.apply("AZURE_STORAGE_ACCOUNT"));
		String account = firstNonBlank(profileAccount, environmentAccount);
		if (account == null || (environmentAccount != null && !environmentAccount.equalsIgnoreCase(account))) {
			return null;
		}
		String key = blankToNull(env.apply("AZURE_STORAGE_KEY"));
		if (key != null) {
			log.info("Using AZURE_STORAGE_KEY for {}", account);
			return AzureCredentials.sharedKey(account, key);
		}
		String sas = blankToNull(env.apply("AZURE_STORAGE_SAS_TOKEN"));
		if (sas != null) {
			log.info("Using AZURE_STORAGE_SAS_TOKEN for {}", account);
			return AzureCredentials.sas(account, sas);
		}
		return null;
	}

	/** The client-credentials grant for a service principal named in the environment. */
	private static AzureCredentials fromServicePrincipal(String account, UnaryOperator<String> env) {

		String tenant = blankToNull(env.apply("AZURE_TENANT_ID"));
		String clientId = blankToNull(env.apply("AZURE_CLIENT_ID"));
		String clientSecret = blankToNull(env.apply("AZURE_CLIENT_SECRET"));
		if (tenant == null || clientId == null || clientSecret == null) {
			return null;
		}

		String authority = firstNonBlank(env.apply("AZURE_AUTHORITY_HOST"), "https://login.microsoftonline.com");
		while (authority.endsWith("/")) {
			authority = authority.substring(0, authority.length() - 1);
		}
		String form = "grant_type=client_credentials"
				+ "&client_id=" + encode(clientId)
				+ "&client_secret=" + encode(clientSecret)
				+ "&scope=" + encode(AzureCli.STORAGE_RESOURCE + ".default");

		try {
			HttpRequest request = HttpRequest.newBuilder(URI.create(authority + "/" + encode(tenant) + "/oauth2/v2.0/token"))
					.timeout(TOKEN_TIMEOUT)
					.header("Content-Type", "application/x-www-form-urlencoded")
					.POST(HttpRequest.BodyPublishers.ofString(form))
					.build();
			HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
			if (response.statusCode() != 200) {
				log.warn("The service principal in the environment was refused a storage token (HTTP {})",
						response.statusCode());
				return null;
			}
			AzureCredentials credentials = parseToken(account, response.body());
			if (credentials != null) {
				log.info("Using the service principal {} from the environment", clientId);
			}
			return credentials;
		} catch (IOException | RuntimeException e) {
			log.warn("Could not get a storage token for the service principal in the environment: {}", e.getMessage());
			return null;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return null;
		}
	}

	/** App Service / Container Apps identity endpoint when present, else the VM metadata service. */
	private static AzureCredentials fromManagedIdentity(String account, UnaryOperator<String> env) {

		String resource = encode(AzureCli.STORAGE_RESOURCE);
		String clientId = blankToNull(env.apply("AZURE_CLIENT_ID"));
		String client = clientId == null ? "" : "&client_id=" + encode(clientId);

		String identityEndpoint = blankToNull(env.apply("IDENTITY_ENDPOINT"));
		String identityHeader = blankToNull(env.apply("IDENTITY_HEADER"));

		HttpRequest request;
		try {
			if (identityEndpoint != null && identityHeader != null) {
				request = HttpRequest.newBuilder(URI.create(identityEndpoint
								+ (identityEndpoint.contains("?") ? "&" : "?")
								+ "api-version=2019-08-01&resource=" + resource + client))
						.timeout(TOKEN_TIMEOUT)
						.header("X-IDENTITY-HEADER", identityHeader)
						.GET()
						.build();
			} else {
				request = HttpRequest.newBuilder(URI.create(IMDS_TOKEN_URL
								+ "?api-version=2018-02-01&resource=" + resource + client))
						.timeout(IMDS_TIMEOUT)
						.header("Metadata", "true")
						.GET()
						.build();
			}
			HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
			if (response.statusCode() != 200) {
				log.debug("The managed identity endpoint returned HTTP {}", response.statusCode());
				return null;
			}
			AzureCredentials credentials = parseToken(account, response.body());
			if (credentials != null) {
				log.info("Using the machine's managed identity for Azure Storage");
			}
			return credentials;
		} catch (IOException | RuntimeException e) {
			log.debug("Managed identity endpoint unreachable: {}", e.getMessage());
			return null;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return null;
		}
	}

	/**
	 * Read a token response. The identity endpoints report {@code expires_on} in epoch seconds and
	 * the token endpoint {@code expires_in} in seconds from now.
	 */
	static AzureCredentials parseToken(String account, String body) {
		try {
			JsonNode json = MAPPER.readTree(body);
			String token = json.path("access_token").asText("");
			if (token.isBlank()) {
				return null;
			}
			Instant expires = null;
			String expiresOn = json.path("expires_on").asText("");
			String expiresIn = json.path("expires_in").asText("");
			if (!expiresOn.isBlank()) {
				expires = Instant.ofEpochSecond(Long.parseLong(expiresOn.trim()));
			} else if (!expiresIn.isBlank()) {
				expires = Instant.now().plusSeconds(Long.parseLong(expiresIn.trim()));
			}
			if (expires == null) {
				expires = Instant.now().plusSeconds(10 * 60);
			}
			return AzureCredentials.bearer(account, token, expires);
		} catch (RuntimeException e) {
			log.debug("Could not parse a token document: {}", e.getMessage());
			return null;
		}
	}

	private static String encode(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}

	private static String firstNonBlank(String first, String second) {
		String value = blankToNull(first);
		return value != null ? value : blankToNull(second);
	}

	private static String blankToNull(String value) {
		return value == null || value.isBlank() ? null : value.trim();
	}
}
