# azure.read - Read a blob

Downloads the start of a blob and returns it: as text when it is valid UTF-8,
as base64 otherwise (`encoding` says which).

- At most `maxBytes` are returned (256 KB by default, 4 MB at most). `truncated`
  says when the blob is longer; `size` is its full length. Check `size` with
  `azure.head` first for blobs that may be large.
- Compressed blobs (`.gz`, `.zip`, ...) come back as base64 of the compressed bytes.
- To move a blob somewhere else, use `azure.copy` instead of reading and writing
  it: the content then never passes through you.
