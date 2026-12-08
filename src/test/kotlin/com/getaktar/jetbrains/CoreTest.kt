package com.getaktar.jetbrains

import com.getaktar.jetbrains.bridge.AppApi
import com.getaktar.jetbrains.bridge.AppCapabilities
import com.getaktar.jetbrains.bridge.AppDestination
import com.getaktar.jetbrains.core.ContentType
import com.getaktar.jetbrains.core.Exif
import com.getaktar.jetbrains.core.Json
import com.getaktar.jetbrains.core.ObjectKey
import com.getaktar.jetbrains.core.ProviderPreset
import com.getaktar.jetbrains.core.PublicUrl
import com.getaktar.jetbrains.core.ShortKeys
import com.getaktar.jetbrains.core.StorageCredentials
import com.getaktar.jetbrains.core.StorageError
import com.getaktar.jetbrains.core.StorageErrorKind
import com.getaktar.jetbrains.core.Transfer
import com.getaktar.jetbrains.core.WorkspaceContext
import com.getaktar.jetbrains.ide.appKindName
import com.getaktar.jetbrains.ide.throughTheApp
import com.getaktar.jetbrains.s3.Endpoint
import com.getaktar.jetbrains.s3.ParsedEndpoint
import com.getaktar.jetbrains.s3.S3Client
import com.getaktar.jetbrains.s3.SigV4
import com.getaktar.jetbrains.s3.Xml
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime

class CoreTest {
    // SigV4

    @Test
    fun `presigned URL matches the AWS documentation example`() {
        // https://docs.aws.amazon.com/AmazonS3/latest/API/sigv4-query-string-auth.html
        val url = SigV4.presignUrl(
            SigV4.PresignTarget("GET", "https", "examplebucket.s3.amazonaws.com", "/test.txt"),
            StorageCredentials("AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"),
            "us-east-1",
            86400,
            Instant.parse("2013-05-24T00:00:00Z"),
        )
        assertTrue(url, url.endsWith("X-Amz-Signature=aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404"))
        assertTrue(url.startsWith("https://examplebucket.s3.amazonaws.com/test.txt?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Credential=AKIAIOSFODNN7EXAMPLE%2F20130524%2Fus-east-1%2Fs3%2Faws4_request"))
    }

    @Test
    fun `header signing matches the AWS GET object example`() {
        // https://docs.aws.amazon.com/AmazonS3/latest/API/sig-v4-header-based-auth.html ("GET Object"), with Range left out
        // of the signed headers as Aktar signs only host and x-amz-*: the signature is checked against an independent
        // computation of the same canonical request instead.
        val headers = SigV4.signRequest(
            SigV4.SignableRequest("GET", "examplebucket.s3.amazonaws.com", "/test.txt", emptyList(), emptyMap(), SigV4.EMPTY_PAYLOAD_HASH),
            StorageCredentials("AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"),
            "us-east-1",
            Instant.parse("2013-05-24T00:00:00Z"),
        )
        assertEquals("20130524T000000Z", headers["x-amz-date"])
        val canonical = listOf(
            "GET", "/test.txt", "",
            "host:examplebucket.s3.amazonaws.com\nx-amz-content-sha256:${SigV4.EMPTY_PAYLOAD_HASH}\nx-amz-date:20130524T000000Z\n",
            "host;x-amz-content-sha256;x-amz-date",
            SigV4.EMPTY_PAYLOAD_HASH,
        ).joinToString("\n")
        val stringToSign = "AWS4-HMAC-SHA256\n20130524T000000Z\n20130524/us-east-1/s3/aws4_request\n${SigV4.sha256Hex(canonical)}"
        var key = SigV4.hmac("AWS4wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY".toByteArray(), "20130524")
        for (part in listOf("us-east-1", "s3", "aws4_request")) key = SigV4.hmac(key, part)
        val expected = com.getaktar.jetbrains.core.Hex.encode(SigV4.hmac(key, stringToSign))
        assertEquals(
            "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request, SignedHeaders=host;x-amz-content-sha256;x-amz-date, Signature=$expected",
            headers["Authorization"],
        )
    }

    @Test
    fun `RFC 3986 and key path encoding`() {
        assertEquals("a%20b%2Fc%21%27%28%29%2A~-_.", SigV4.encodeRfc3986("a b/c!'()*~-_."))
        assertEquals("dir/%C3%A7%C4%9F%20x.png", SigV4.encodeKeyPath("dir/çğ x.png"))
        assertEquals("1B2M2Y8AsgTpgAmY7PhCfg==", SigV4.contentMD5(""))
    }

    // Endpoint, public URL, XML

    @Test
    fun `endpoints are parsed the same way on every platform`() {
        assertEquals(ParsedEndpoint("https", "s3.example.com", ""), Endpoint.parse("s3.example.com"))
        assertEquals(ParsedEndpoint("http", "127.0.0.1:9000", ""), Endpoint.parse(" http://127.0.0.1:9000/ "))
        assertEquals(ParsedEndpoint("https", "x.example.com", "/base"), Endpoint.parse("HTTPS://X.Example.com:443/base//"))
        assertNull(Endpoint.parse("   "))
    }

    @Test
    fun `public URLs match the Mac app`() {
        assertEquals("https://f.example.com/2026/a%20b()!\$&'+,;=@:.png", PublicUrl.resolvePublicURL("f.example.com/", "2026/a b()!\$&'+,;=@:.png"))
        assertEquals("https://f.example.com/%C3%A7%3F%23%25.txt", PublicUrl.resolvePublicURL("https://f.example.com", "ç?#%.txt"))
        assertEquals("files.example.com", PublicUrl.ownDomainHost("https://files.example.com", "https://acc.r2.cloudflarestorage.com"))
        assertNull(PublicUrl.ownDomainHost("https://pub-1.r2.dev", ""))
        assertNull(PublicUrl.ownDomainHost("https://bucket.s3.example.com:9000", "https://s3.example.com"))
    }

    @Test
    fun `S3 errors map to what the user can act on`() {
        assertEquals(StorageErrorKind.AlreadyExists, S3Client.mapError(412, "", "b").detail)
        assertEquals(StorageErrorKind.BucketNotFound("b"), S3Client.mapError(404, "<Error><Code>NoSuchBucket</Code></Error>", "b").detail)
        assertEquals(StorageErrorKind.InvalidCredentials, S3Client.mapError(403, "<Error><Code>SignatureDoesNotMatch</Code></Error>", "b").detail)
        assertEquals(StorageErrorKind.AccessDenied, S3Client.mapError(403, "", "b").detail)
        assertEquals(StorageErrorKind.Network("SlowDown: Please & wait"), S3Client.mapError(503, "<Error><Code>SlowDown</Code><Message>Please &amp; wait</Message></Error>", "b").detail)
        assertEquals(StorageErrorKind.Unknown("HTTP 400"), S3Client.mapError(400, "", "b").detail)
        assertEquals(listOf("a/", "b/"), Xml.blocks("<CommonPrefixes><Prefix>a/</Prefix></CommonPrefixes><CommonPrefixes><Prefix>b/</Prefix></CommonPrefixes>", "CommonPrefixes").flatMap { Xml.values(it, "Prefix") })
        assertEquals("\u00E7<", Xml.value("<Key>&#xE7;&#60;</Key>", "Key"))
    }

    // Transfer

    @Test
    fun `shared transfer vectors open with the code`() {
        val full = Transfer.openTransfer(TransferVectors.FULL, TransferVectors.CODE)
        assertEquals("Screenshots", full.destination.name)
        assertEquals("6F9619FF-8B86-D011-B42D-00C04FC964FF", full.destination.id)
        assertEquals(ProviderPreset.CLOUDFLARE_R2, full.destination.preset)
        assertEquals("shots", full.destination.bucket)
        assertEquals("https://files.example.com", full.destination.publicBaseURL)
        assertEquals(StorageCredentials("EXAMPLEACCESSKEYID000", "example-secret-not-real-0000000000000000"), full.credentials)

        val minimal = Transfer.openTransfer(TransferVectors.MINIMAL, "k7p2 qx9m 4trw")
        assertEquals(ProviderPreset.MINIO, minimal.destination.preset)
        assertEquals(true, minimal.destination.forcePathStyle)
        assertEquals("{uuid}.{ext}", minimal.destination.objectPathTemplate)
        assertEquals("us-east-1", minimal.destination.region)
    }

    private fun assertTransferError(kind: Transfer.ErrorKind, block: () -> Unit) {
        try {
            block()
            fail("expected $kind")
        } catch (error: Transfer.TransferError) {
            assertEquals(kind, error.kind)
        }
    }

    @Test
    fun `transfer errors`() {
        assertTransferError(Transfer.ErrorKind.WRONG_CODE) { Transfer.openTransfer(TransferVectors.FULL, "K7P2QX9M4TRX") }
        assertTransferError(Transfer.ErrorKind.WRONG_CODE) { Transfer.openTransfer(TransferVectors.FULL, "K7P2-QX9M") }
        assertTransferError(Transfer.ErrorKind.NEWER_VERSION) { Transfer.openTransfer(TransferVectors.NEWER_VERSION, TransferVectors.CODE) }
        assertTransferError(Transfer.ErrorKind.NEWER_VERSION) { Transfer.openTransfer(TransferVectors.NEWER_PAYLOAD, TransferVectors.CODE) }
        assertTransferError(Transfer.ErrorKind.NOT_AKTAR) { Transfer.openTransfer("https://example.com", TransferVectors.CODE) }
    }

    @Test
    fun `transfer payloads expire an hour after they were made, with five minutes of clock skew`() {
        fun payload(expiresAt: Double?) = mapOf(
            "v" to 1.0,
            "expiresAt" to expiresAt,
            "destination" to mapOf(
                "id" to "6f9619ff-8b86-d011-b42d-00c04fc964ff", "name" to "N", "preset" to "amazonS3",
                "endpoint" to "https://s3.amazonaws.com", "bucket" to "b", "publicBaseURL" to "https://f.example.com",
            ),
            "credentials" to mapOf("accessKeyId" to "A", "secretAccessKey" to "S", "sessionToken" to ""),
        )
        val ok = Transfer.decodePayload(payload(1000.0), now = 1300)
        assertEquals("6F9619FF-8B86-D011-B42D-00C04FC964FF", ok.destination.id)
        assertEquals("us-east-1", ok.destination.region)
        assertEquals("{year}/{month}/{uuid}.{ext}", ok.destination.objectPathTemplate)
        assertNull(ok.credentials.sessionToken)
        assertTransferError(Transfer.ErrorKind.EXPIRED) { Transfer.decodePayload(payload(1000.0), now = 1301) }
        Transfer.decodePayload(payload(null), now = Long.MAX_VALUE / 2)
        assertTransferError(Transfer.ErrorKind.NOT_AKTAR) { Transfer.decodePayload(payload(null) + ("v" to 0.0)) }
    }

    @Test
    fun `transfer codes are normalized like the apps`() {
        assertEquals("K7P2QX9M4TRW", Transfer.normalizeTransferCode("k7p2-qx9m-4trw"))
        assertEquals("0110ABCDEFGH", Transfer.normalizeTransferCode("OIL0 ABCD EFGH"))
        assertNull(Transfer.normalizeTransferCode("K7P2QX9M4TRU"))
        assertEquals("K7P2-QX9M-4T", Transfer.formatTransferCodeInput("k7p2qx9m4t"))
        assertEquals("", Transfer.formatTransferCodeInput("--"))
        assertTrue(Transfer.looksLikeTransferLink("  AKTAR://import/#abc"))
        assertArrayEquals(byteArrayOf(0xfb.toByte(), 0xff.toByte()), Transfer.base64urlToBytes("-_8"))
        assertNull(Transfer.base64urlToBytes("abcde"))
    }

    // Keys

    @Test
    fun `keys fill the workspace variables and never leave empty segments`() {
        val date = LocalDateTime.of(2026, 10, 15, 9, 5, 7)
        val workspace = WorkspaceContext("my-repo", "README", "docs/guide")
        assertEquals("2026/10/aB3xK9q.jpg", ObjectKey.generateObjectKey(ObjectKey.DEFAULT_KEY_TEMPLATE, "IMG 1.JPG", date, workspace, shortCode = { "aB3xK9q" }))
        assertEquals("my-repo/docs/guide/README-a.png", ObjectKey.generateObjectKey("{workspace}/{documentFolder}/{document}-{filename}.{ext}", "a.png", date, workspace))
        assertEquals("x/a.png", ObjectKey.generateObjectKey("x/{workspace}/{documentFolder}/{filename}.{ext}", "a.png", date, WorkspaceContext("", "", "")))
        assertEquals("etc/a.png", ObjectKey.generateObjectKey("{documentFolder}/{filename}.{ext}", "a.png", date, workspace.copy(documentFolder = "../../etc")))
        assertEquals("README", ObjectKey.generateObjectKey("{filename}.{ext}", "README", date))
        assertEquals("2026-10-15/090507-file", ObjectKey.generateObjectKey("{date}/{time}-{filename}", "../", date))
        assertTrue(Regex("^[0-9a-f]{8}-[0-9a-f-]{27}/[0-9a-f]{8}\\z").matches(ObjectKey.generateObjectKey("{uuid}/{random}", "a", date)))
    }

    @Test
    fun `a hash gives the same short code every time`() {
        val hash = "ff00aa5512c4e0b7d3f1a2b4c6d8e0f1a3b5c7d9e1f3a5b7c9d1e3f5a7b9c1d3"
        val first = ObjectKey.generateObjectKey("{short}.{ext}", "a.png", sha256 = hash)
        assertEquals(first, ObjectKey.generateObjectKey("{short}.{ext}", "a.png", sha256 = hash))
        assertEquals(7, ShortKeys.shortCodeFromHash(hash).length)
        assertTrue(ShortKeys.shortCodeFromHash(hash).all { ShortKeys.SHORT_CODE_ALPHABET.contains(it) })
        // 0xff is skipped, 0x00 -> '0', 0xaa = 170 -> 170 % 62 = 46 -> 'k', 0x55 = 85 -> 23 -> 'N'.
        assertTrue(ShortKeys.shortCodeFromHash(hash).startsWith("0kN"))
        assertEquals("0000000", ShortKeys.shortCodeFromHash(""))
    }

    @Test
    fun `random short codes reject biased bytes`() {
        var calls = 0
        val code = ShortKeys.makeShortCode { count ->
            calls++
            ByteArray(count) { if (calls == 1 && it < 4) 0xf8.toByte() else 61 }
        }
        assertEquals("zzzzzzz", code)
        assertEquals(2, calls)
    }

    @Test
    fun `short keys never replace another file`() {
        val written = ArrayList<String>()
        val keys = ArrayDeque(listOf("b", "c"))
        val key = ShortKeys.writeShortKey(
            firstKey = "a",
            conditional = false,
            newKey = { keys.removeFirst() },
            exists = { it == "a" },
            write = { k, _ -> written.add(k); k },
        )
        assertEquals("b", key)
        assertEquals(listOf("b"), written)
        try {
            ShortKeys.writeShortKey<String>("a", true, { "a" }, { false }, { _, _ -> throw StorageError(StorageErrorKind.AlreadyExists) })
            fail("expected NoFreeShortKey")
        } catch (error: StorageError) {
            assertEquals(StorageErrorKind.NoFreeShortKey(5), error.detail)
        }
        assertTrue(ShortKeys.usesConditionalWrites(ProviderPreset.CLOUDFLARE_R2))
        assertFalse(ShortKeys.usesConditionalWrites(ProviderPreset.BACKBLAZE_B2))
    }

    // EXIF

    /** A minimal JPEG: SOI, an APP1 EXIF block with IFD0 (Orientation, GPS pointer) and a GPS IFD, then EOI. */
    private fun jpegWithGPS(): ByteArray {
        val tiff = ArrayList<Int>()
        fun u16(v: Int) = tiff.addAll(listOf(v and 0xff, v shr 8))
        fun u32(v: Int) = tiff.addAll(listOf(v and 0xff, (v shr 8) and 0xff, (v shr 16) and 0xff, v ushr 24))
        tiff.addAll(listOf(0x49, 0x49))
        u16(42); u32(8)
        u16(2)
        u16(0x0112); u16(3); u32(1); u32(6)
        u16(0x8825); u16(4); u32(1); u32(38)
        u32(0)
        u16(1)
        u16(0x0002); u16(5); u32(3); u32(56)
        u32(0)
        repeat(24) { tiff.add(0xab) }
        val body = listOf(0x45, 0x78, 0x69, 0x66, 0, 0) + tiff
        val length = body.size + 2
        return (listOf(0xff, 0xd8, 0xff, 0xe1, length shr 8, length and 0xff) + body + listOf(0xff, 0xd9)).map { it.toByte() }.toByteArray()
    }

    @Test
    fun `location is removed from a JPEG, orientation stays`() {
        val input = jpegWithGPS()
        val (data, removed) = Exif.stripLocation(input)
        assertTrue(removed)
        assertEquals(input.size, data.size)
        assertFalse("latitude bytes are zeroed", data.contains(0xab.toByte()))
        val tiffStart = 12
        assertEquals("orientation value kept", 6, data[tiffStart + 8 + 2 + 8].toInt())
        assertEquals("GPS IFD is empty", 0, (data[tiffStart + 38].toInt() and 0xff) or ((data[tiffStart + 39].toInt() and 0xff) shl 8))
        assertEquals("the input isn't changed", 0xab.toByte(), input[input.size - 3])
    }

    @Test
    fun `location is removed from a PNG eXIf chunk, with a new CRC`() {
        val jpeg = jpegWithGPS()
        val tiff = jpeg.copyOfRange(12, jpeg.size - 2)
        val chunkType = "eXIf".toByteArray()
        val crc = java.util.zip.CRC32().apply { update(chunkType); update(tiff) }.value
        fun be32(v: Long) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
        val signature = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        val iend = byteArrayOf(0, 0, 0, 0, 0x49, 0x45, 0x4e, 0x44, 0xae.toByte(), 0x42, 0x60, 0x82.toByte())
        val png = signature + be32(tiff.size.toLong()) + chunkType + tiff + be32(crc) + iend
        val (data, removed) = Exif.stripLocation(png)
        assertTrue(removed)
        val newData = data.copyOfRange(16, 16 + tiff.size)
        val newCrc = java.util.zip.CRC32().apply { update(chunkType); update(newData) }.value
        assertArrayEquals(be32(newCrc), data.copyOfRange(16 + tiff.size, 20 + tiff.size))
        assertFalse(newData.contains(0xab.toByte()))
    }

    @Test
    fun `files without location are returned as they are`() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 0, 0x49, 0x45, 0x4e, 0x44, 0xae.toByte(), 0x42, 0x60, 0x82.toByte())
        assertFalse(Exif.stripLocation(png).removed)
        assertFalse(Exif.stripLocation(byteArrayOf(1, 2, 3)).removed)
    }

    // Content types

    @Test
    fun `content types and the UTF-8 charset rule`() {
        assertEquals("image/jpeg", ContentType.resolveContentType("A.JPG"))
        assertEquals("video/mp2t", ContentType.resolveContentType("main.ts"))
        assertEquals("application/octet-stream", ContentType.resolveContentType("noext"))
        assertEquals("application/x-custom", ContentType.resolveContentType(".hidden", "application/x-custom"))
        assertTrue(ContentType.wantsCharset("text/plain"))
        assertFalse(ContentType.wantsCharset("text/plain; charset=utf-8"))
        assertFalse(ContentType.wantsCharset("text/html"))
        assertTrue(ContentType.isValidUTF8("çğış \uD83D\uDE00".toByteArray()))
        assertFalse(ContentType.isValidUTF8(byteArrayOf(0xc3.toByte())))
        assertFalse(ContentType.isValidUTF8(byteArrayOf(0xc0.toByte(), 0x80.toByte())))
        assertFalse(ContentType.isValidUTF8(byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte())))
        assertEquals(mapOf("Content-Disposition" to "attachment"), ContentType.attachmentHeaders("x.svg", "image/svg+xml"))
        assertEquals(emptyMap<String, String>(), ContentType.attachmentHeaders("x.png", "image/png"))
        assertEquals(ContentType.FileKind.MOVIE, ContentType.fileKind("a.mov"))
        assertEquals(ContentType.FileKind.GENERIC, ContentType.fileKind("a.ts"))
        assertEquals("jpg", ContentType.extensionForMimeType("image/jpeg"))
        assertEquals("archive.tar", ContentType.deletingPathExtension("archive.tar.gz"))
    }

    // Local API

    @Test
    fun `the CLI connection file and token format`() {
        assertEquals("/Users/a/.config/aktar/cli.json", AppApi.cliConfigPath("Mac OS X", emptyMap(), "/Users/a"))
        assertEquals("/x/aktar/cli.json", AppApi.cliConfigPath("Linux", mapOf("XDG_CONFIG_HOME" to "/x"), "/home/a"))
        assertTrue(AppApi.isAppToken("0123456789abcdef0123456789abcdef"))
        assertFalse(AppApi.isAppToken("not a token"))
        // HMAC-SHA256(key = token, "aktar-hello-v1:" + nonce), as the apps compute it.
        assertEquals(
            com.getaktar.jetbrains.core.Hex.encode(SigV4.hmac("tok".toByteArray(), "aktar-hello-v1:n")),
            AppApi.helloProof("tok", "n"),
        )
        assertEquals(64, AppApi.helloProof("0123456789abcdef0123456789abcdef", "abc").length)
        // The token's id for /v1/hello's client=: SHA-256, first 16 hex characters.
        assertEquals("ba7816bf8f01cfea", AppApi.tokenId("abc"))
        assertTrue(AppApi.isAppToken("akt_" + "Ab9_-".repeat(8) + "xyz"))
        assertFalse(AppApi.isAppToken("akt_short"))
    }

    @Test
    fun `the CLI's saved connection is read`() {
        val file = kotlin.io.path.createTempFile("cli", ".json").toFile()
        try {
            // A made-up token in the apps' format (32 hex characters).
            val hex32 = "0123456789abcdef".repeat(2)
            file.writeText("{\"token\":\"$hex32\",\"port\":47999}")
            val connection = AppApi.readCliConnection(file.path)
            assertEquals(47999, connection?.port)
            file.writeText("""{"token":"nope"}""")
            assertNull(AppApi.readCliConnection(file.path))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `app destinations are named by provider, then kind`() {
        assertNull(appKindName(null))
        assertNull(appKindName("s3", "cloudflareR2"))
        val names = mapOf(
            ("webdav" to "webdav") to "WebDAV",
            ("webdav" to "nextcloud") to "Nextcloud",
            ("sftp" to "sftp") to "SFTP",
            ("http" to "customHTTP") to "Custom Uploader",
            ("http" to "imgur") to "Imgur",
            ("ftp" to "ftp") to "FTP",
            ("ftp" to "ftps") to "FTPS",
            ("scp" to "scp") to "SCP",
            ("github" to "github") to "GitHub",
            ("immich" to "immich") to "Immich",
            ("pcloud" to "pcloud") to "pCloud",
            ("local" to "localFolder") to "Local Folder",
            ("future" to "future") to "Aktar destination",
        )
        for ((pair, name) in names) assertEquals(pair.toString(), name, appKindName(pair.first, pair.second))
        assertEquals("SFTP, through the Aktar app", throughTheApp("sftp"))
        assertEquals("through the Aktar app", throughTheApp(null))
    }

    @Test
    fun `app capabilities are read, or follow the kind for older apps`() {
        val sent = AppCapabilities.parse(mapOf("keys" to true, "keyLinks" to false, "delete" to true, "list" to "yes"))
        assertEquals(AppCapabilities(keys = true, delete = true), sent)
        assertNull(AppCapabilities.parse(null))
        val s3 = AppCapabilities.fallback("s3")
        assertTrue(s3.keys && s3.keyLinks && s3.temporaryLinks && s3.expiryRules && s3.fileRequests && s3.delete)
        assertEquals(s3, AppCapabilities.fallback(null))
        for (kind in listOf("webdav", "sftp")) {
            val c = AppCapabilities.fallback(kind)
            assertTrue(c.keys && c.keyLinks && c.list && c.delete)
            assertFalse(c.temporaryLinks || c.expiryRules || c.fileRequests)
        }
        val http = AppCapabilities.fallback("http")
        assertFalse(http.keys || http.list || http.copy || http.rename || http.keyLinks)
        assertEquals(AppCapabilities(), AppCapabilities.fallback("pcloud"))
        val old = AppDestination(id = "d", name = "D", kind = "webdav", provider = "webdav", providerName = "WebDAV", bucket = "", publicBaseURL = "", isDefault = false)
        assertFalse(old.effectiveCapabilities.temporaryLinks)
        val nextcloud = old.copy(provider = "nextcloud", capabilities = AppCapabilities(keys = true))
        assertFalse(nextcloud.effectiveCapabilities.keyLinks)
    }

    // JSON

    @Test
    fun `JSON parses and writes what the plugin needs`() {
        val parsed = Json.parse("""{"a":[1,2.5,-3e2,true,null],"b":"\u00e7\n\"x\"","c":{}}""") as Map<*, *>
        assertEquals(listOf(1.0, 2.5, -300.0, true, null), parsed["a"])
        assertEquals("ç\n\"x\"", parsed["b"])
        assertEquals("""{"k":"a\"b","n":1,"l":[true]}""", Json.stringify(mapOf("k" to "a\"b", "n" to 1, "l" to listOf(true))))
        for (bad in listOf("", "{", "[1,]", "01", "\"\\x\"", "{} x")) {
            try {
                Json.parse(bad)
                fail("parsed: $bad")
            } catch (_: Json.ParseException) {
            }
        }
    }
}
