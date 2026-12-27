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

import static dev.nuclr.plugin.core.panel.azure.Messages.tr;

import java.awt.Component;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Window;
import java.net.URI;
import java.util.Locale;

import javax.swing.BorderFactory;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JRadioButton;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.UIManager;

import dev.nuclr.plugin.core.panel.azure.auth.AzureCli;
import dev.nuclr.plugin.core.panel.azure.auth.AzureProfile;
import dev.nuclr.plugin.core.panel.azure.auth.ConnectionString;
import dev.nuclr.plugin.core.panel.azure.auth.SecretStore;

/**
 * The create and edit dialog for one {@link AzureProfile}.
 *
 * <p>Its job is to make the four ways of reaching Blob Storage look like four choices rather than
 * four products. Picking an authentication mode enables only the fields that mode needs and greys
 * out the rest, so a user who signs in with Microsoft Entra never sees a key box and a user pasting
 * a key never wonders what a tenant is.
 *
 * <p>The account key or SAS token can be typed here for convenience, but it is handed back to the
 * caller rather than becoming part of the saved profile - see {@link AzureProfile}. By default it is
 * cached in memory for the session; ticking "remember" instead saves it to {@link SecretStore}, the
 * OS credential store, so the profile file stays safe to sync either way.
 *
 * <p>What the portal's copy buttons give is taken as it comes: a whole connection string or a SAS
 * URL pasted into the secret box fills in the account, and the endpoint or container it names.
 */
public final class ProfileDialog extends JDialog {

	private static final long serialVersionUID = 1L;

	private static final int NAME_MAX_LENGTH = 60;

	/**
	 * Where each authentication mode is set up and documented.
	 *
	 * <p>Every mode needs something arranged outside this dialog - a role assigned, a key copied, a
	 * signature issued, an identity attached - so each one carries the page that explains it.
	 */
	private static final String STORAGE_ACCOUNTS_PORTAL =
			"https://portal.azure.com/#browse/Microsoft.Storage%2FStorageAccounts";
	private static final String ENTRA_DOCS =
			"https://learn.microsoft.com/azure/storage/blobs/assign-azure-role-data-access";
	private static final String ACCOUNT_KEY_DOCS =
			"https://learn.microsoft.com/azure/storage/common/storage-account-keys-manage";
	private static final String SAS_DOCS =
			"https://learn.microsoft.com/azure/storage/common/storage-sas-overview";
	private static final String ENVIRONMENT_DOCS =
			"https://learn.microsoft.com/azure/storage/common/storage-configure-connection-string";

	/**
	 * The edited profile plus any secret typed alongside it.
	 *
	 * @param profile        the profile to save
	 * @param secret         the account key or SAS token entered, or {@code null} if none was
	 * @param rememberSecret whether the secret should be saved on this machine
	 */
	public record Result(AzureProfile profile, String secret, boolean rememberSecret) {}

	private final JTextField nameField = new JTextField(26);
	private final JTextField accountField = new JTextField(26);

	private final JRadioButton entraAuth = new JRadioButton(tr("profile.auth.entra"), true);
	private final JRadioButton accountKeyAuth = new JRadioButton(tr("profile.auth.account.key"));
	private final JRadioButton sasAuth = new JRadioButton(tr("profile.auth.sas"));
	private final JRadioButton environmentAuth = new JRadioButton(tr("profile.auth.environment"));

	private final JTextField tenantField = new JTextField(26);
	private final JPasswordField secretField = new JPasswordField(26);
	private final JCheckBox rememberSecretField =
			new JCheckBox(tr("profile.remember.secret"));

	private final JTextField endpointField = new JTextField(26);
	private final JTextField containerField = new JTextField(26);
	private final JTextField prefixField = new JTextField(26);

	private final JLabel authNote = new JLabel(" ");

	private transient Result result;

	/**
	 * Build the dialog, seeded from an existing profile or from the defaults of a fresh one.
	 *
	 * @param owner   the owning window
	 * @param title   the dialog title
	 * @param profile the profile to edit; a new {@link AzureProfile} for "New profile"
	 */
	public ProfileDialog(Window owner, String title, AzureProfile profile) {
		super(owner, title, ModalityType.APPLICATION_MODAL);

		nameField.setText(profile.getName());
		accountField.setText(profile.getAccountName());
		tenantField.setText(profile.getTenant());
		rememberSecretField.setSelected(profile.isRememberSecret());
		endpointField.setText(profile.getEndpoint());
		containerField.setText(profile.getContainer());
		prefixField.setText(profile.getPrefix());

		var group = new ButtonGroup();
		group.add(entraAuth);
		group.add(accountKeyAuth);
		group.add(sasAuth);
		group.add(environmentAuth);
		switch (profile.getAuthMode() == null ? AzureProfile.AuthMode.ENTRA : profile.getAuthMode()) {
			case ENTRA -> entraAuth.setSelected(true);
			case ACCOUNT_KEY -> accountKeyAuth.setSelected(true);
			case SAS_TOKEN -> sasAuth.setSelected(true);
			case ENVIRONMENT -> environmentAuth.setSelected(true);
		}

		setLayout(new GridBagLayout());
		var constraints = new GridBagConstraints();
		constraints.insets = new Insets(4, 6, 4, 6);
		constraints.anchor = GridBagConstraints.WEST;
		constraints.fill = GridBagConstraints.HORIZONTAL;
		int row = 0;

		row = addRow(constraints, row, tr("profile.label.name"), nameField);
		row = addRow(constraints, row, tr("profile.label.account"), accountField);
		row = addSeparator(constraints, row, tr("profile.section.authentication"));

		var authPanel = new JPanel(new GridBagLayout());
		var authConstraints = new GridBagConstraints();
		authConstraints.anchor = GridBagConstraints.WEST;
		addAuthRow(authPanel, authConstraints, 0, entraAuth,
				Dialogs.link(tr("profile.link.docs"), ENTRA_DOCS));
		addAuthRow(authPanel, authConstraints, 1, accountKeyAuth,
				Dialogs.link(tr("profile.link.portal"), STORAGE_ACCOUNTS_PORTAL),
				Dialogs.link(tr("profile.link.docs"), ACCOUNT_KEY_DOCS));
		addAuthRow(authPanel, authConstraints, 2, sasAuth,
				Dialogs.link(tr("profile.link.docs"), SAS_DOCS));
		addAuthRow(authPanel, authConstraints, 3, environmentAuth,
				Dialogs.link(tr("profile.link.docs"), ENVIRONMENT_DOCS));
		row = addWide(constraints, row, authPanel);

		authNote.setFont(authNote.getFont().deriveFont(authNote.getFont().getSize2D() - 1f));
		row = addWide(constraints, row, authNote);

		row = addRow(constraints, row, tr("profile.label.tenant"), tenantField);
		row = addRow(constraints, row, tr("profile.label.secret"), secretField);
		row = addWide(constraints, row, rememberSecretField);

		row = addSeparator(constraints, row, tr("profile.section.endpoint"));
		row = addRow(constraints, row, tr("profile.label.endpoint.url"), endpointField);

		row = addSeparator(constraints, row, tr("profile.section.starting.location"));
		row = addRow(constraints, row, tr("profile.label.container"), containerField);
		row = addRow(constraints, row, tr("profile.label.prefix"), prefixField);

		rememberSecretField.addActionListener(event -> updateAuthEnablement());
		entraAuth.addActionListener(event -> updateAuthEnablement());
		accountKeyAuth.addActionListener(event -> updateAuthEnablement());
		sasAuth.addActionListener(event -> updateAuthEnablement());
		environmentAuth.addActionListener(event -> updateAuthEnablement());
		updateAuthEnablement();

		var okButton = new JButton(tr("common.ok"));
		var cancelButton = new JButton(tr("common.cancel"));
		okButton.addActionListener(event -> submit(profile));
		cancelButton.addActionListener(event -> dispose());
		getRootPane().setDefaultButton(okButton);

		// Right-aligned, following the platform's own affirmative/dismiss ordering where the
		// look-and-feel declares one - the same key JOptionPane consults for Yes/No order.
		var buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
		if (UIManager.getBoolean("OptionPane.isYesLast")) {
			buttons.add(cancelButton);
			buttons.add(okButton);
		} else {
			buttons.add(okButton);
			buttons.add(cancelButton);
		}
		addWide(constraints, row, buttons);

		getRootPane().registerKeyboardAction(event -> dispose(),
				KeyStroke.getKeyStroke("ESCAPE"), JComponent.WHEN_IN_FOCUSED_WINDOW);
		getRootPane().setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

		pack();
		setMinimumSize(getSize());
		setLocationRelativeTo(owner);
	}

	/**
	 * Show the dialog and return what was entered.
	 *
	 * @param owner   the owning window
	 * @param title   the dialog title
	 * @param profile the profile to seed the form with
	 * @return the result, or {@code null} if cancelled
	 */
	public static Result show(Window owner, String title, AzureProfile profile) {
		final Result[] result = new Result[1];
		Dialogs.onEdtAndWait(() -> {
			var dialog = new ProfileDialog(owner, title, profile);
			dialog.setVisible(true);
			result[0] = dialog.result;
		});
		return result[0];
	}

	// -------------------------------------------------------------------------
	// Form behaviour
	// -------------------------------------------------------------------------

	/** Enable exactly the fields the selected mode uses, and explain what that mode will do. */
	private void updateAuthEnablement() {

		boolean useSecret = accountKeyAuth.isSelected() || sasAuth.isSelected();

		tenantField.setEnabled(entraAuth.isSelected());
		secretField.setEnabled(useSecret);
		rememberSecretField.setEnabled(useSecret);

		if (useSecret) {
			authNote.setText(rememberSecretField.isSelected()
					? tr("profile.note.secret.saved")
					: tr("profile.note.secret.memory"));
		} else if (entraAuth.isSelected()) {
			authNote.setText(AzureCli.isAvailable()
					? tr("profile.note.entra")
					: tr("profile.note.entra.no.cli"));
		} else {
			authNote.setText(tr("profile.note.environment"));
		}
	}

	private void submit(AzureProfile original) {

		AzureProfile.AuthMode mode = selectedMode();

		var profile = new AzureProfile();
		profile.setId(original.getId());
		profile.setName(trimmed(nameField.getText(), NAME_MAX_LENGTH));
		profile.setAuthMode(mode);
		profile.setRememberSecret(mode.usesSecret() && rememberSecretField.isSelected());
		profile.setAccountName(accountField.getText().trim());
		profile.setTenant(mode == AzureProfile.AuthMode.ENTRA ? tenantField.getText().trim() : "");
		profile.setEndpoint(endpointField.getText().trim());
		profile.setContainer(containerField.getText().trim());
		profile.setPrefix(prefixField.getText().trim());

		String secret = null;
		if (mode.usesSecret()) {
			char[] entered = secretField.getPassword();
			if (entered.length > 0) {
				secret = new String(entered).trim();
				adoptPastedSettings(profile, secret);
			}
		}

		if (profile.getAccountName().isBlank() && mode != AzureProfile.AuthMode.ENVIRONMENT) {
			showValidationError(tr("profile.invalid.account"));
			return;
		}
		if (mode == AzureProfile.AuthMode.ENTRA && !AzureCli.isAvailable()) {
			showValidationError(tr("profile.invalid.entra.no.cli"));
			return;
		}
		if (profile.getEndpoint().contains(" ")) {
			showValidationError(tr("profile.invalid.endpoint.spaces"));
			return;
		}

		this.result = new Result(profile, secret, profile.isRememberSecret());
		dispose();
	}

	/**
	 * Fill in what a pasted connection string or SAS URL already says, where the form left it blank:
	 * the account, a non-default endpoint, the container a SAS URL points at. Nothing typed is
	 * overridden.
	 */
	static void adoptPastedSettings(AzureProfile profile, String secret) {

		if (ConnectionString.looksLikeOne(secret)) {
			ConnectionString connection = ConnectionString.parse(secret);
			if (profile.getAccountName().isBlank() && connection.accountName() != null) {
				profile.setAccountName(connection.accountName());
			}
			if (profile.getEndpoint().isBlank() && connection.customBlobEndpoint() != null) {
				profile.setEndpoint(connection.customBlobEndpoint());
			}
			return;
		}

		String lower = secret.toLowerCase(Locale.ROOT);
		if (!(lower.startsWith("https://") || lower.startsWith("http://")) || !secret.contains("?")) {
			return;
		}
		try {
			URI url = URI.create(secret.substring(0, secret.indexOf('?')));
			String host = url.getHost() == null ? "" : url.getHost();
			String path = url.getPath() == null ? "" : url.getPath();
			String suffix = ".blob.core.windows.net";
			if (!host.toLowerCase(Locale.ROOT).endsWith(suffix)) {
				return;
			}
			if (profile.getAccountName().isBlank()) {
				profile.setAccountName(host.substring(0, host.length() - suffix.length()));
			}
			if (profile.getContainer().isBlank() && path.length() > 1) {
				int slash = path.indexOf('/', 1);
				profile.setContainer(slash < 0 ? path.substring(1) : path.substring(1, slash));
			}
		} catch (IllegalArgumentException e) {
			// Not a URL after all; the resolver will say what is wrong with it.
		}
	}

	private AzureProfile.AuthMode selectedMode() {
		if (accountKeyAuth.isSelected()) {
			return AzureProfile.AuthMode.ACCOUNT_KEY;
		}
		if (sasAuth.isSelected()) {
			return AzureProfile.AuthMode.SAS_TOKEN;
		}
		if (environmentAuth.isSelected()) {
			return AzureProfile.AuthMode.ENVIRONMENT;
		}
		return AzureProfile.AuthMode.ENTRA;
	}

	// -------------------------------------------------------------------------
	// Layout helpers
	// -------------------------------------------------------------------------

	private int addRow(GridBagConstraints constraints, int row, String label, Component field) {
		constraints.gridx = 0;
		constraints.gridy = row;
		constraints.gridwidth = 1;
		constraints.weightx = 0;
		add(new JLabel(label), constraints);
		constraints.gridx = 1;
		constraints.gridwidth = 2;
		constraints.weightx = 1;
		add(field, constraints);
		return row + 1;
	}

	/**
	 * Lay out one authentication choice: the radio button, then the links that lead to where that
	 * mode is set up.
	 *
	 * <p>The links are deliberately not disabled along with the mode's fields - reading up on a mode
	 * is exactly what someone does before choosing it.
	 *
	 * @param panel       the authentication panel
	 * @param constraints the constraints being reused down the panel
	 * @param row         the row to place this choice on
	 * @param radio       the radio button for the mode
	 * @param links       the links to offer beside it
	 */
	private static void addAuthRow(JPanel panel, GridBagConstraints constraints, int row,
			JRadioButton radio, JButton... links) {

		constraints.gridy = row;
		constraints.gridx = 0;
		constraints.weightx = 0;
		panel.add(radio, constraints);

		var linkRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
		linkRow.setOpaque(false);
		for (JButton link : links) {
			linkRow.add(link);
		}

		constraints.gridx = 1;
		constraints.weightx = 1;
		panel.add(linkRow, constraints);
	}

	private int addWide(GridBagConstraints constraints, int row, Component component) {
		constraints.gridx = 0;
		constraints.gridy = row;
		constraints.gridwidth = 3;
		constraints.weightx = 1;
		add(component, constraints);
		return row + 1;
	}

	private int addSeparator(GridBagConstraints constraints, int row, String caption) {
		var label = new JLabel(caption);
		label.setFont(label.getFont().deriveFont(java.awt.Font.BOLD));
		label.setBorder(BorderFactory.createEmptyBorder(8, 0, 0, 0));
		return addWide(constraints, row, label);
	}

	private void showValidationError(String message) {
		JOptionPane.showMessageDialog(this, message, tr("profile.invalid.title"), JOptionPane.ERROR_MESSAGE);
	}

	private static String trimmed(String value, int maxLength) {
		String trimmed = value == null ? "" : value.trim();
		return trimmed.length() <= maxLength ? trimmed : trimmed.substring(0, maxLength);
	}
}
