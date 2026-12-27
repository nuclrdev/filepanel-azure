# azure.list - List blobs in a container

Lists one page of blobs under a prefix.

- Blob names are full paths such as `logs/2026/10/app.log`. By default the listing
  groups deeper blobs into `folder` entries (keys ending in `/`), like a file
  browser. List a folder by passing its key as the next `prefix`.
- `recursive: true` lists every blob below the prefix instead - the way to find
  files deep in a tree. Folders that exist in their own right (empty ones, and every
  directory of an account with a hierarchical namespace) still appear as `folder`
  entries.
- A prefix is matched literally from the start of the name: `logs/2026` also matches
  `logs/2026-old/...`. End it with `/` to mean a folder.
- At most `limit` entries per page (1000 at most). When `truncated` is true, call
  again with `continuationToken` set to `nextContinuationToken`.
- Without `container`, a profile tied to a container lists that container, starting at its
  own prefix.

Example: `{ "profile": "prod-assets", "container": "nuclr-logs", "prefix": "web/2026/10/" }`
