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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * Thin bridge to the Azure CLI, used for the one credential source that cannot be produced by
 * typing something in: a Microsoft Entra sign-in.
 *
 * <p>{@code az account get-access-token} does all of that work - it refreshes the token from the
 * CLI's own cache while the sign-in is still good, honours conditional access and multi-factor
 * prompts, and prints an access token for the storage service as JSON. That is a far better deal
 * than running a second sign-in inside the plugin, and it keeps a single source of truth for a
 * login the user has probably already done in their terminal.
 *
 * <p>The CLI is only ever consulted for profiles in {@link AzureProfile.AuthMode#ENTRA} mode, so
 * users without it installed are unaffected. When it is needed and missing, or the sign-in has
 * lapsed, the failure is classified so the panel can say something useful rather than "command
 * failed".
 */
@Slf4j
public final class AzureCli {

	/** The resource every Azure Storage data-plane token is issued for, in every cloud. */
	static final String STORAGE_RESOURCE = "https://storage.azure.com/";

	private static final ObjectMapper MAPPER = new ObjectMapper();

	/** Long enough for a token refresh round trip, short enough not to hang the panel. */
	private static final long TIMEOUT_SECONDS = 60;

	/** How long the interactive browser sign-in may take before we stop waiting on it. */
	private static final long LOGIN_TIMEOUT_SECONDS = 300;

	/** A tenant id or domain: nothing a shell could read as anything else. */
	private static final Pattern TENANT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9.-]{0,252}");

	/** The local-time form older CLI versions report the expiry in. */
	private static final DateTimeFormatter EXPIRES_ON = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

	/** Raised when the Azure CLI is not installed or not on the PATH. */
	public static final class NotFoundException extends IOException {
		private static final long serialVersionUID = 1L;

		NotFoundException(String message) {
			super(message);
		}
	}

	/** Raised when the CLI has no signed-in account, or its sign-in has expired. */
	public static final class LoginRequiredException extends IOException {
		private static final long serialVersionUID = 1L;

		private final String tenant;

		LoginRequiredException(String tenant, String message) {
			super(message);
			this.tenant = tenant;
		}

		/**
		 * The tenant that needs signing in to.
		 *
		 * @return the tenant, or {@code null} for the CLI's default
		 */
		public String tenant() {
			return tenant;
		}
	}

	private AzureCli() {}

	/**
	 * Whether the Azure CLI can be found, so callers can warn before a sign-in that cannot work.
	 *
	 * @return {@code true} when an {@code az} executable is on the PATH
	 */
	public static boolean isAvailable() {
		try {
			executable();
			return true;
		} catch (NotFoundException e) {
			return false;
		}
	}

	/**
	 * Ask the Azure CLI for a storage access token for the signed-in account.
	 *
	 * @param accountName the storage account the token will be used against
	 * @param tenant      the tenant to get the token from; {@code null} or blank means the CLI's current one
	 * @return bearer credentials carrying the token and its expiry
	 * @throws NotFoundException      if the Azure CLI is not installed
	 * @throws LoginRequiredException if nobody is signed in, or the sign-in has expired
	 * @throws IOException            if the CLI failed for any other reason
	 */
	public static AzureCredentials accessToken(String accountName, String tenant) throws IOException {

		var command = new ArrayList<String>();
		command.add(executable());
		command.add("account");
		command.add("get-access-token");
		command.add("--resource");
		command.add(STORAGE_RESOURCE);
		command.add("--output");
		command.add("json");
		addTenant(command, tenant);

		Result result = run(command, TIMEOUT_SECONDS);
		if (result.exitCode() != 0) {
			throw classify(tenant, result);
		}
		return parseToken(accountName, result.stdout());
	}

	/** Read the JSON {@code az account get-access-token} prints. */
	static AzureCredentials parseToken(String accountName, String stdout) throws IOException {
		try {
			JsonNode json = MAPPER.readTree(stdout);
			String token = text(json, "accessToken");
			if (token == null) {
				throw new IOException("The Azure CLI returned no access token.");
			}
			return AzureCredentials.bearer(accountName, token, parseExpiry(json));
		} catch (RuntimeException e) {
			throw new IOException("Could not read the Azure CLI token output: " + e.getMessage(), e);
		}
	}

	/**
	 * Run an interactive {@code az login}, which opens the user's browser to sign in.
	 *
	 * <p>Blocks until the sign-in completes or times out, so callers must be off the event dispatch
	 * thread. On success a token is then available through {@link #accessToken}.
	 *
	 * @param tenant the tenant to sign in to; {@code null} or blank means the account's default
	 * @throws NotFoundException if the Azure CLI is not installed
	 * @throws IOException       if the sign-in failed or timed out
	 */
	public static void login(String tenant) throws IOException {

		var command = new ArrayList<String>();
		command.add(executable());
		command.add("login");
		// Someone granted a data role on one storage account, and nothing else, has no
		// subscription to list. Without this the CLI calls that a failed sign-in.
		command.add("--allow-no-subscriptions");
		command.add("--output");
		command.add("none");
		addTenant(command, tenant);

		Result result = run(command, LOGIN_TIMEOUT_SECONDS);
		if (result.exitCode() != 0) {
			throw new IOException("az login failed: " + firstLine(result.stderr()));
		}
		log.info("Completed az login{}", tenant == null || tenant.isBlank() ? "" : " for tenant " + tenant.trim());
	}

	private static void addTenant(List<String> command, String tenant) throws IOException {
		if (tenant == null || tenant.isBlank()) {
			return;
		}
		String trimmed = tenant.trim();
		if (!TENANT.matcher(trimmed).matches()) {
			throw new IOException("'" + trimmed + "' is not a tenant id or domain.");
		}
		command.add("--tenant");
		command.add(trimmed);
	}

	// -------------------------------------------------------------------------
	// Process plumbing
	// -------------------------------------------------------------------------

	private record Result(int exitCode, String stdout, String stderr) {}

	private static Result run(List<String> command, long timeoutSeconds) throws IOException {

		Process process;
		try {
			process = new ProcessBuilder(command).start();
		} catch (IOException e) {
			throw new NotFoundException("Could not start the Azure CLI: " + e.getMessage());
		}

		// Drain both pipes concurrently: a full stderr buffer would otherwise deadlock the process.
		var stdout = new AtomicReference<>("");
		var stderr = new AtomicReference<>("");
		Thread outDrain = Thread.ofVirtual().start(() -> stdout.set(read(process.getInputStream())));
		Thread errDrain = Thread.ofVirtual().start(() -> stderr.set(read(process.getErrorStream())));

		try {
			process.getOutputStream().close();
			if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
				// az is a script that starts Python: take the children down with it.
				process.descendants().forEach(ProcessHandle::destroyForcibly);
				process.destroyForcibly();
				throw new IOException("The Azure CLI did not respond within " + timeoutSeconds + " seconds");
			}
			outDrain.join();
			errDrain.join();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			process.descendants().forEach(ProcessHandle::destroyForcibly);
			process.destroyForcibly();
			throw new IOException("Interrupted while waiting for the Azure CLI", e);
		}

		return new Result(process.exitValue(), stdout.get(), stderr.get());
	}

	private static String read(java.io.InputStream stream) {
		try (stream) {
			return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			return "";
		}
	}

	/**
	 * Turn a non-zero CLI exit into the most specific failure we can. A missing or expired sign-in
	 * is worth telling apart from everything else, because the fix is one command the panel can
	 * offer to run for the user.
	 */
	static IOException classify(String tenant, String stderr) {
		String detail = stderr == null ? "" : stderr.toLowerCase(Locale.ROOT);
		boolean loginNeeded = detail.contains("az login")
				|| detail.contains("aadsts")
				|| detail.contains("no subscription found")
				|| detail.contains("interaction_required")
				|| detail.contains("refresh token");
		if (loginNeeded) {
			return new LoginRequiredException(tenant == null || tenant.isBlank() ? null : tenant.trim(),
					"The Azure CLI is not signed in, or its sign-in has expired.");
		}
		return new IOException("az account get-access-token failed: " + firstLine(stderr));
	}

	private static IOException classify(String tenant, Result result) {
		return classify(tenant, result.stderr());
	}

	/**
	 * Locate the {@code az} executable: the PATH first, then the usual install locations, since a
	 * desktop application does not always inherit the shell PATH a terminal would have.
	 */
	static String executable() throws NotFoundException {

		String override = System.getProperty("nuclr.azure.azCli");
		if (override != null && !override.isBlank()) {
			return override;
		}

		boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
		// On Windows the CLI is a batch script, not an executable.
		String name = windows ? "az.cmd" : "az";

		String path = System.getenv("PATH");
		if (path != null) {
			for (String directory : path.split(java.io.File.pathSeparator)) {
				if (directory.isBlank()) {
					continue;
				}
				try {
					Path candidate = Path.of(directory.trim(), name);
					if (Files.isRegularFile(candidate)) {
						return candidate.toString();
					}
				} catch (RuntimeException e) {
					// A PATH entry that is not a valid path is not where the CLI lives.
				}
			}
		}

		List<String> fallbacks = windows
				? List.of("C:\\Program Files\\Microsoft SDKs\\Azure\\CLI2\\wbin\\az.cmd",
						"C:\\Program Files (x86)\\Microsoft SDKs\\Azure\\CLI2\\wbin\\az.cmd")
				: List.of("/usr/local/bin/az", "/usr/bin/az", "/opt/homebrew/bin/az");
		for (String fallback : fallbacks) {
			if (Files.isRegularFile(Path.of(fallback))) {
				return fallback;
			}
		}

		throw new NotFoundException("The Azure CLI was not found on the PATH.");
	}

	/**
	 * The token's expiry: {@code expires_on} (epoch seconds) from current CLI versions, else the
	 * older {@code expiresOn}, which is local time.
	 */
	private static Instant parseExpiry(JsonNode json) {
		String epoch = text(json, "expires_on");
		if (epoch != null) {
			try {
				return Instant.ofEpochSecond(Long.parseLong(epoch.trim()));
			} catch (NumberFormatException e) {
				log.debug("Unrecognised Azure CLI expires_on [{}]", epoch);
			}
		}
		String local = text(json, "expiresOn");
		if (local != null) {
			try {
				String seconds = local.trim();
				int dot = seconds.indexOf('.');
				if (dot > 0) {
					seconds = seconds.substring(0, dot);
				}
				return LocalDateTime.parse(seconds, EXPIRES_ON).atZone(ZoneId.systemDefault()).toInstant();
			} catch (RuntimeException e) {
				log.debug("Unrecognised Azure CLI expiresOn [{}]", local);
			}
		}
		// An expiry we cannot read must not make the token immortal: Entra tokens last about an
		// hour, so re-ask well inside that.
		return Instant.now().plusSeconds(10 * 60);
	}

	private static String text(JsonNode node, String field) {
		if (node == null) {
			return null;
		}
		String text = node.path(field).asText("");
		return text.isBlank() ? null : text;
	}

	private static String firstLine(String text) {
		if (text == null || text.isBlank()) {
			return "no output";
		}
		String stripped = text.strip();
		int newline = stripped.indexOf('\n');
		String line = (newline < 0 ? stripped : stripped.substring(0, newline)).strip();
		return line.length() <= 300 ? line : line.substring(0, 300) + "...";
	}
}
