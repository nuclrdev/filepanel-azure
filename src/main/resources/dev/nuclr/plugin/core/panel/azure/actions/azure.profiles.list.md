# azure.profiles.list - List saved Azure profiles

Lists the Azure Blob Storage connection profiles the user has saved in Commander's
Azure panel. Call it first: every other `azure.*` action names its profile by the
`id` or `name` returned here.

- Only saved profiles can be used. To reach a new storage account or endpoint, ask
  the user to add a profile in Commander, under Configs → Connections.
- One profile is one storage account (`account`). A profile may also be tied to one
  container (and prefix). For such a profile, `container` can be left out of the other
  actions and means that container.
- `endpoint` is set for a sovereign cloud, a custom domain or the Azurite emulator;
  `null` means `<account>.blob.core.windows.net`.
- `auth` says how the profile signs in: `entra` (the user's Microsoft Entra sign-in,
  through the Azure CLI), `account-key`, `sas-token` or `environment`.
- Credentials are resolved on first use. If a key, token or sign-in is needed and
  not there, **the user** is asked in Commander - never you. Account keys, SAS
  tokens and access tokens are never returned.
- "Access denied" with an `entra` profile usually means the user's identity has no
  data role on the account (Storage Blob Data Reader or Contributor). Only the user
  or their administrator can grant it.
