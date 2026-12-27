# azure.copy - Copy a blob

Copies one blob, possibly to another container, profile, storage account or
endpoint. The content goes from Azure to Azure through Commander and never through
you, so this is the way to move data, secrets included, without reading it.

- Within one profile Azure copies the blob itself (`serverSide: true`), whatever its
  size. Between profiles Commander downloads it to a temporary file and uploads it;
  the target is untouched until the upload.
- An existing blob at `toKey` is never replaced silently: without
  `overwrite: true` the call fails and nothing is copied; with it, the user is asked
  to approve.
- One blob per call. To copy a folder, list it with `azure.list` and
  `recursive: true`, then copy each entry of type `blob`.
- Defaults: `toProfile` is `fromProfile`; `toContainer` is `toProfile`'s own container
  when it has one, else `fromContainer`.

Example: `{ "fromProfile": "prod", "fromContainer": "nuclr-backups", "fromKey": "db/2026-10-03.sql.gz", "toProfile": "archive", "toContainer": "cold-archive", "toKey": "db/2026-10-03.sql.gz" }`
