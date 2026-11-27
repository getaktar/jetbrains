# Aktar for JetBrains IDEs

Paste a screenshot into a Markdown file and get a link from **your own** S3, Cloudflare R2, Backblaze B2, DigitalOcean Spaces or MinIO bucket. No image host in between, no files committed to the repository, links that keep working without the plugin.

Works in IntelliJ IDEA, WebStorm, PyCharm, GoLand, PhpStorm, RubyMine, CLion, Rider, RustRover, DataGrip, Android Studio and the other IDEs built on the IntelliJ Platform, 2024.3 and later. It only uses platform APIs.

![Pasting a screenshot into a Markdown file: Aktar asks whether to upload it to your bucket](docs/paste.png)

## What it does

- **Paste and drop:** paste a screenshot or files copied in Finder, Explorer or your file manager, or drop files on an editor, and choose **Upload to your bucket with Aktar**. Markdown gets `![name](https://…)`, HTML (and Vue, Svelte, Astro, PHP and similar) gets `<img>`, anything else the bare URL. Text and copies made inside the IDE paste as before. In **Settings | Tools | Aktar** you can make uploading the default, or turn it off and leave pastes and drops to the IDE.
- **Upload from the Project view:** right-click files (or an editor tab) and choose **Upload with Aktar**. The links are copied.
- **Share code as a link:** select code, right-click, **Share Selection as a Link**. It goes up as a UTF-8 text file (`main.ts` becomes `main.ts.txt`) and the link is copied, handy for issues, chats and reviews.
- **Recent uploads:** **Tools | Aktar | Recent Uploads** copies any of the last 30 links again.
- **Status bar:** shows where uploads go; click it to choose another destination.
- **Same naming as the Aktar apps:** path templates, `{short}` codes that never replace another file, and the location removed from photos.

## Setup

Pick one, from the status bar item or **Tools | Aktar | Set Up**:

1. **Connect to the Aktar app** (Aktar for Mac 0.18, Windows 0.11 or Linux 0.15 and later): the IDE uses the app's destinations and never sees the keys. Uploads show up in Aktar's history and run its image processing and hooks. If you already ran `aktar login` for the [Aktar CLI](https://www.npmjs.com/package/@getaktar/cli), the plugin offers that connection; otherwise paste the token from Aktar's **Settings > Integrations**. Before the token is sent, the app has to prove it holds it (an HMAC of a random nonce), so a program squatting the port gets nothing.
2. **Add from a transfer link:** in Aktar on your Mac, PC or phone, open a destination and choose **Share**, then paste the `aktar://import#…` link and type the 12-character code.
3. **Add manually:** endpoint (or Cloudflare account ID), bucket, public URL and keys. The plugin uploads and deletes a test file before saving, and warns when the public URL doesn't open.

## Keys

Keys you add are kept in the IDE's password safe: by default the macOS Keychain or the Secret Service on Linux, and an encrypted KeePass database on Windows, or whatever you chose under **Settings | Appearance & Behavior | System Settings | Passwords**. So is the Aktar app token. They're never written to settings files: destinations themselves (names, endpoints, buckets, public URLs) are in `aktar.xml` in the IDE's configuration folder, which Settings Sync doesn't carry. Destinations used through the Aktar app have no keys in the IDE at all.

## Settings

**Settings | Tools | Aktar**:

| Setting | Default | |
|---|---|---|
| Path template | empty | Where uploads with keys on this computer go, for example `docs/{workspace}/{year}/{short}.{ext}`. Empty uses the destination's own path. Uploads through the Aktar app always use the app's path. |
| Remove the location from photos | on | GPS data is taken out of JPEG and PNG files before upload, without re-encoding them. |
| Copy the link after uploading | on | After an upload from the Project view or a shared selection. Pasted and dropped files always go into the document. |
| Files and images pasted or dropped into an editor | Ask each time | Or **Upload with Aktar**, or **Leave to the IDE**. |

Template variables: `{workspace}` (the content root's name) `{document}` `{documentFolder}` `{year}` `{month}` `{day}` `{date}` `{time}` `{short}` `{filename}` `{ext}` `{uuid}` `{random}` `{sha256}`.

## Network use

The plugin connects only to the storage endpoints and public URLs of the destinations you add (through the IDE's proxy settings), and to the Aktar app on `127.0.0.1` when you connect it (never through a proxy). It collects no data and sends no telemetry.

## About Aktar

[Aktar](https://getaktar.com) is a free uploader for your own bucket on macOS, Windows, Linux, iOS and Android, with a CLI, an MCP server, a Raycast extension, an Obsidian plugin and a VS Code extension.

## Development

Requirements: a JDK 17 or later to run Gradle. The JDK the platform needs (21) is found on the machine or downloaded by Gradle.

```bash
./gradlew test           # unit tests, the S3 tests against a throwaway MinIO, headless platform tests
./gradlew buildPlugin    # build/distributions/aktar-jetbrains-<version>.zip
./gradlew verifyPlugin   # JetBrains Plugin Verifier against the recommended IDEs
./gradlew runIde         # an IDE with the plugin, to try it by hand
```

The build compiles against IntelliJ IDEA Community 2024.3 (`sinceBuild` 243), the oldest version the plugin supports. Two optional Gradle properties avoid downloading IDEs:

- `-Paktar.localPlatform=/path/to/IDE.app` builds and tests against an installed IDE instead.
- `-Paktar.verifyIdes=/path/one,/path/two` runs the Plugin Verifier against installed IDEs instead of the recommended ones.

The S3 tests start a MinIO server on a free port when the `minio` binary is on the `PATH` (they're skipped otherwise) and keep its data in a temporary folder under `TMPDIR`.

Most of `src/main/kotlin/com/getaktar/jetbrains/core`, `s3` and `upload` is a port of the TypeScript code the other Aktar apps share (SigV4, endpoint parsing, public URLs, content types, object keys and `{short}` codes, EXIF location removal, transfer links) and has to behave the same: the tests use the same transfer test vectors and the AWS presigning example.

### Publishing

`./gradlew publishPlugin` uploads the built plugin to the JetBrains Marketplace with a token from the `PUBLISH_TOKEN` environment variable. The very first version has to be uploaded by hand on the Marketplace.
