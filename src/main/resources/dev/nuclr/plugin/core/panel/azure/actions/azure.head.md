# azure.head - Get a blob's details

Returns a blob's size, last modification time, access tier and ETag without
downloading any of it. Use it to check a blob exists, or how large it is before
reading it.

- `key` is the full blob name inside the container, e.g. `reports/2026/q3.csv`; a
  leading `/` is ignored.
- A blob that does not exist fails with a message saying so. Folders (keys ending in
  `/`) are not blobs; use `azure.list` for them.
- A blob in the `Archive` tier has details but cannot be read until the user
  rehydrates it.
