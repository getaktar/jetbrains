# Changelog

## 0.1.3

### Changed

- **Several files at once:** three files go up side by side instead of one after another. Links keep the order the files were given in, and files with the same name still get names of their own.

## 0.1.2

### Added

- **A token of its own:** newer Aktar apps can give each plugin its own token, which can be revoked without touching the others. The plugin now takes those tokens (`akt_...`) and names its token by its id when it checks that the app is Aktar, so an app with several tokens proves itself with this one. Older apps ignore the id and work as before.

## 0.1.1

- Destinations from the Aktar app that aren't S3 buckets are labelled as what they are: Custom Uploader, WebDAV or SFTP, and with Aktar for Mac 0.28 / desktop 0.22 also FTP, FTPS, SCP, Nextcloud, GitHub, Immich, pCloud, Local Folder and Imgur.
- The app's destination capabilities are read (older apps: by kind). A destination whose links the app makes itself (a Nextcloud share link, pCloud, Immich, a Custom Uploader), or that isn't S3, is only ever used through the app: the plugin never makes a link from its key, even with keys on this computer.

## 0.1.0

- Paste a screenshot or files copied in your file manager, or drop files on an editor, and upload them to your own S3, Cloudflare R2, Backblaze B2, DigitalOcean Spaces or MinIO bucket. Markdown gets an image or file link, HTML an img or a tag, anything else the bare URL.
- Upload files from the Project view or an editor tab; the links are copied.
- Share the selection (or the whole file) as a UTF-8 text link.
- Recent uploads, and a status bar widget that shows and changes where uploads go.
- Destinations from the Aktar app on this computer (the IDE never sees the keys), from a transfer link and its 12-character code, or entered by hand after a test upload. Keys are kept in the IDE's password safe.
- Path templates, {short} codes that never replace another file, and photo locations removed before upload, the same as the other Aktar apps.
