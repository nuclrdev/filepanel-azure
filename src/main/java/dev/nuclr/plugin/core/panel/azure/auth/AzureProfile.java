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

import java.io.Serializable;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import lombok.Data;

/**
 * A saved Azure Blob Storage connection profile: one storage account the panel knows how to reach,
 * and how to authenticate against it.
 *
 * <p>Persisted to {@code ~/.nuclr/azure/profiles.json} by {@link AzureProfileStore}. The
 * <b>account key or SAS token is deliberately not a field of this class</b> - it is prompted for and
 * held in memory for the session (see {@link SecretCache}), the same rule the Net panel applies to
 * SSH passwords. Everything here is either public (an account name, a tenant, an endpoint) or a
 * pointer to credentials that live somewhere else entirely (an Azure CLI sign-in), which is what
 * keeps the profile file safe to sync.
 *
 * <p>A profile may opt into {@link #isRememberSecret() remembering} its secret so it is asked for
 * once rather than once per session. Even then the secret is not written here: it goes to
 * {@link SecretStore}, which keeps it in the OS credential store. This class carries the preference,
 * never the key.
 *
 * <p>The four authentication modes cover how people actually reach Blob Storage: a Microsoft Entra
 * sign-in, the account key, a shared access signature someone handed over, and the ambient
 * environment on a machine that already has an identity.
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class AzureProfile implements Serializable {

	private static final long serialVersionUID = 1L;

	/** The DNS suffix of the public Azure cloud's blob endpoints. */
	public static final String DEFAULT_ENDPOINT_SUFFIX = "blob.core.windows.net";

	/** How the panel obtains credentials for this profile. */
	public enum AuthMode {

		/**
		 * Microsoft Entra ID: the signed-in Azure CLI account, resolved (and refreshed) through
		 * {@code az}. The only mode with an interactive login, and the only one that works on
		 * accounts where key access is switched off.
		 */
		ENTRA,

		/**
		 * The storage account key, entered at connect time and cached in memory. Requests are signed
		 * with it (Shared Key).
		 */
		ACCOUNT_KEY,

		/**
		 * A shared access signature, entered at connect time and cached in memory. It is appended to
		 * every request and grants only what whoever issued it allowed.
		 */
		SAS_TOKEN,

		/**
		 * Whatever the machine already provides: {@code AZURE_STORAGE_CONNECTION_STRING} and friends,
		 * or the managed identity of the VM or container. Nothing to type.
		 */
		ENVIRONMENT;

		/**
		 * Whether this mode asks the user for a secret, which may then be remembered.
		 *
		 * @return {@code true} for the account key and SAS token modes
		 */
		public boolean usesSecret() {
			return this == ACCOUNT_KEY || this == SAS_TOKEN;
		}
	}

	/** Stable unique profile identifier. */
	private String id = UUID.randomUUID().toString();

	/** Optional display label; falls back to a description of the account when blank. */
	private String name = "";

	/** How to authenticate. */
	private AuthMode authMode = AuthMode.ENTRA;

	/**
	 * The storage account name. Required, except in {@link AuthMode#ENVIRONMENT} where a blank name
	 * is taken from the environment.
	 */
	private String accountName = "";

	/**
	 * Whether the account key or SAS token may be saved on this machine, so it is asked for once
	 * rather than once per session.
	 *
	 * <p>Only the flag lives in this file - it is a preference, not a secret. The secret itself goes
	 * to {@link SecretStore}, which keeps it in the OS credential store, not in any file.
	 */
	private boolean rememberSecret;

	/**
	 * The Microsoft Entra tenant (id or domain) to sign in to for {@link AuthMode#ENTRA}. Blank means
	 * the tenant the Azure CLI is currently signed in to.
	 */
	private String tenant = "";

	/**
	 * Custom blob endpoint: a sovereign cloud ({@code https://acct.blob.core.chinacloudapi.cn}), a
	 * custom domain, or the Azurite emulator ({@code http://127.0.0.1:10000/devstoreaccount1}). Blank
	 * means {@code https://<account>.blob.core.windows.net}.
	 */
	private String endpoint = "";

	/**
	 * Container to open directly instead of listing containers. Needed when the credentials may read
	 * one container but not list the account's, which is what a container-level SAS or role
	 * assignment gives.
	 */
	private String container = "";

	/** Blob name prefix to open inside {@link #container}; blank means the container root. */
	private String prefix = "";

	/** Creates a profile with a fresh id and defaults. */
	public AzureProfile() {
	}

	/**
	 * The label shown for this profile in the panel and menus.
	 *
	 * @return the profile name, or a description of what it points at when unnamed
	 */
	public String displayName() {
		if (name != null && !name.isBlank()) {
			return name;
		}
		return address();
	}

	/**
	 * A short description of where this profile points, used when it has no name of its own.
	 *
	 * @return {@code az://container} for a container-scoped profile, the endpoint for a custom
	 *         endpoint, otherwise the account's blob host name
	 */
	public String address() {
		if (container != null && !container.isBlank()) {
			return "az://" + container.trim() + (prefix == null || prefix.isBlank() ? "" : "/" + prefix.trim());
		}
		if (hasCustomEndpoint()) {
			return endpoint.trim();
		}
		if (accountName == null || accountName.isBlank()) {
			return "Azure Blob Storage";
		}
		return accountName.trim() + "." + DEFAULT_ENDPOINT_SUFFIX;
	}

	/**
	 * The blob name prefix to open, normalised to end with {@code /} (or be empty).
	 *
	 * @return the initial prefix
	 */
	public String effectivePrefix() {
		if (prefix == null || prefix.isBlank()) {
			return "";
		}
		String trimmed = prefix.trim();
		while (trimmed.startsWith("/")) {
			trimmed = trimmed.substring(1);
		}
		return trimmed.isEmpty() || trimmed.endsWith("/") ? trimmed : trimmed + "/";
	}

	/**
	 * Whether this profile names its own endpoint rather than the public cloud's.
	 *
	 * @return {@code true} when a custom endpoint is set
	 */
	public boolean hasCustomEndpoint() {
		return endpoint != null && !endpoint.isBlank();
	}

	/**
	 * Whether this profile opens one container directly instead of listing the account's containers.
	 *
	 * @return {@code true} when a container is pinned
	 */
	public boolean isContainerScoped() {
		return container != null && !container.isBlank();
	}

	/**
	 * A short description of how this profile authenticates, shown as a column in the profile list.
	 *
	 * @return the human-readable authentication description
	 */
	public String describeAuth() {
		return switch (authMode == null ? AuthMode.ENTRA : authMode) {
			case ENTRA -> tenant == null || tenant.isBlank() ? "Microsoft Entra ID" : "Microsoft Entra ID: " + tenant.trim();
			case ACCOUNT_KEY -> "Account key";
			case SAS_TOKEN -> "SAS token";
			case ENVIRONMENT -> "Environment / managed identity";
		};
	}
}
