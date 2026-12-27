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
package dev.nuclr.plugin.core.panel.azure.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.nuclr.plugin.core.panel.azure.auth.AzureProfile;

/** Covers what the profile dialog fills in from a pasted connection string or SAS URL. */
class PastedSettingsTest {

	private static final String KEY =
			"Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";

	@Test
	@DisplayName("A connection string fills in the account it names")
	void connectionStringNamesTheAccount() {

		var profile = new AzureProfile();
		ProfileDialog.adoptPastedSettings(profile,
				"DefaultEndpointsProtocol=https;AccountName=corpdata;AccountKey=" + KEY + ";EndpointSuffix=core.windows.net");

		assertEquals("corpdata", profile.getAccountName());
		assertEquals("", profile.getEndpoint(), "the public cloud needs no endpoint");
	}

	@Test
	@DisplayName("The emulator shortcut fills in the emulator's account and address")
	void developmentStorage() {

		var profile = new AzureProfile();
		ProfileDialog.adoptPastedSettings(profile, "UseDevelopmentStorage=true");

		assertEquals("devstoreaccount1", profile.getAccountName());
		assertEquals("http://127.0.0.1:10000/devstoreaccount1", profile.getEndpoint());
	}

	@Test
	@DisplayName("A SAS URL fills in the account and the container it was issued for")
	void sasUrlNamesAccountAndContainer() {

		var profile = new AzureProfile();
		ProfileDialog.adoptPastedSettings(profile,
				"https://corpdata.blob.core.windows.net/reports?sv=2021-08-06&sr=c&sp=rl&sig=abc");

		assertEquals("corpdata", profile.getAccountName());
		assertEquals("reports", profile.getContainer());
	}

	@Test
	@DisplayName("What the user typed is never overwritten")
	void typedValuesWin() {

		var profile = new AzureProfile();
		profile.setAccountName("typed");
		profile.setContainer("mine");
		ProfileDialog.adoptPastedSettings(profile,
				"https://corpdata.blob.core.windows.net/reports/2026/a.txt?sv=2021-08-06&sig=abc");

		assertEquals("typed", profile.getAccountName());
		assertEquals("mine", profile.getContainer());
	}

	@Test
	@DisplayName("A bare key or token changes nothing")
	void plainSecretsChangeNothing() {

		var profile = new AzureProfile();
		ProfileDialog.adoptPastedSettings(profile, KEY);
		ProfileDialog.adoptPastedSettings(profile, "sv=2021-08-06&sr=c&sig=abc");
		ProfileDialog.adoptPastedSettings(profile, "https://example.com/reports?sig=abc");

		assertEquals("", profile.getAccountName());
		assertEquals("", profile.getContainer());
		assertEquals("", profile.getEndpoint());
	}
}
