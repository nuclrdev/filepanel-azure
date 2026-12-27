# azure.write - Write a blob

Creates a blob with the given content, or replaces an existing one entirely.
`content` is always the whole blob.

- Replacing an existing blob asks **the user** to approve it, showing a unified
  diff when old and new are both text under 1 MB. Declined means nothing was
  written. Writing exactly the content already there writes nothing and returns
  `unchanged: true`.
- Unless the storage account has soft delete or versioning on, a replaced blob's old
  content is gone.
- Use `encoding: "base64"` for binary content.
- The key must not end in `/` (that marks a folder). Folders need not exist first:
  writing `a/b/c.txt` is enough for `a/` and `a/b/` to appear.
- The content type is chosen from the key's extension.

Example: `{ "profile": "prod-assets", "container": "nuclr-config", "key": "web/feature-flags.json", "content": "{\"beta\": true}\n" }`
