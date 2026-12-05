# Changelog

## Unreleased

- Destinations from the Aktar app that aren't S3 buckets are labelled as what they are: Custom Uploader, WebDAV or SFTP.

## 0.1.0

- Paste a screenshot or files copied in your file manager, or drop files on an editor, and upload them to your own S3, Cloudflare R2, Backblaze B2, DigitalOcean Spaces or MinIO bucket. Markdown gets an image or file link, HTML an img or a tag, anything else the bare URL.
- Upload files from the Project view or an editor tab; the links are copied.
- Share the selection (or the whole file) as a UTF-8 text link.
- Recent uploads, and a status bar widget that shows and changes where uploads go.
- Destinations from the Aktar app on this computer (the IDE never sees the keys), from a transfer link and its 12-character code, or entered by hand after a test upload. Keys are kept in the IDE's password safe.
- Path templates, {short} codes that never replace another file, and photo locations removed before upload, the same as the other Aktar apps.
