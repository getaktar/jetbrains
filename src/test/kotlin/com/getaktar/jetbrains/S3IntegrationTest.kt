package com.getaktar.jetbrains

import com.getaktar.jetbrains.core.DestinationConfig
import com.getaktar.jetbrains.core.ProviderPreset
import com.getaktar.jetbrains.core.StorageCredentials
import com.getaktar.jetbrains.core.StorageError
import com.getaktar.jetbrains.core.StorageErrorKind
import com.getaktar.jetbrains.core.WorkspaceContext
import com.getaktar.jetbrains.s3.HttpRequestData
import com.getaktar.jetbrains.s3.JavaHttpTransport
import com.getaktar.jetbrains.s3.S3Client
import com.getaktar.jetbrains.s3.SigV4
import com.getaktar.jetbrains.s3.UploadOptions
import com.getaktar.jetbrains.upload.UploadRequest
import com.getaktar.jetbrains.upload.Uploader
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.time.LocalDateTime

/**
 * The S3 client and the uploader against a real S3 server: a throwaway
 * MinIO on a free port, when the `minio` binary is installed (otherwise
 * skipped). MinIO keeps its data in a folder under `java.io.tmpdir`.
 */
class S3IntegrationTest {
    companion object {
        private val credentials = StorageCredentials("minioadmin", "minioadmin")
        private val http = JavaHttpTransport(null)
        private var minio: Process? = null
        private var dataDir: File? = null
        private lateinit var destination: DestinationConfig
        private lateinit var client: S3Client

        private fun minioBinary(): String? {
            val path = System.getenv("PATH") ?: return null
            val dirs = path.split(File.pathSeparator) + listOf("/opt/homebrew/bin", "/usr/local/bin")
            return dirs.map { File(it, "minio") }.firstOrNull { it.canExecute() }?.path
        }

        private fun freePort(): Int = ServerSocket(0).use { it.localPort }

        @JvmStatic
        @BeforeClass
        fun start() {
            val binary = minioBinary() ?: return
            val port = freePort()
            dataDir = Files.createTempDirectory("aktar-minio-").toFile()
            val builder = ProcessBuilder(
                binary, "server", dataDir!!.path,
                "--address", "127.0.0.1:$port",
                "--console-address", "127.0.0.1:${freePort()}",
                "--quiet",
            ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
            builder.environment()["MINIO_ROOT_USER"] = "minioadmin"
            builder.environment()["MINIO_ROOT_PASSWORD"] = "minioadmin"
            minio = builder.start()
            val endpoint = "http://127.0.0.1:$port"
            for (i in 0 until 150) {
                try {
                    if (http.send(HttpRequestData("$endpoint/minio/health/live", "GET", emptyMap())).status == 200) break
                } catch (_: Exception) {
                    // Not up yet.
                }
                Thread.sleep(100)
            }
            destination = DestinationConfig(
                id = "TEST",
                name = "Test",
                preset = ProviderPreset.MINIO,
                endpoint = endpoint,
                region = "us-east-1",
                bucket = "notes",
                publicBaseURL = "$endpoint/notes",
                objectPathTemplate = "{short}.{ext}",
                forcePathStyle = true,
            )
            val headers = SigV4.signRequest(
                SigV4.SignableRequest("PUT", "127.0.0.1:$port", "/notes", emptyList(), emptyMap(), SigV4.EMPTY_PAYLOAD_HASH),
                credentials,
                "us-east-1",
            )
            val created = http.send(HttpRequestData("$endpoint/notes", "PUT", headers))
            assertTrue("bucket created (${created.status})", created.status in 200..299)
            client = S3Client(destination, credentials, http)
        }

        @JvmStatic
        @AfterClass
        fun stop() {
            // MinIO may still be writing as it stops, so its folder goes once it has exited.
            minio?.let {
                it.destroy()
                it.waitFor()
            }
            dataDir?.deleteRecursively()
        }
    }

    private fun requireMinio() = assumeTrue("minio is not installed", minio != null)

    private fun bytes(size: Int, seed: Int = 1) = ByteArray(size) { ((it * 31 + seed) and 0xff).toByte() }

    private fun fetch(url: String) = http.send(HttpRequestData(url, "GET", emptyMap()))

    private val workspace = WorkspaceContext("test-repo", "README", "docs")

    @Test
    fun `connection test, upload, info, download, list, move, delete`() {
        requireMinio()
        val result = client.testConnection()
        assertTrue(result.writable)

        client.upload("a/b c.txt", "hello".toByteArray(), UploadOptions("text/plain"))
        assertEquals(5L, client.objectInfo("a/b c.txt")?.size)
        assertEquals("hello", String(client.download("a/b c.txt")!!))
        assertNull(client.download("a/missing.txt"))

        assertTrue(client.list("").folders.contains("a/"))
        assertEquals(listOf("a/b c.txt"), client.list("a/").objects.map { it.key })

        client.move("a/b c.txt", "a/moved.txt")
        assertFalse(client.objectExists("a/b c.txt"))
        assertTrue(client.objectExists("a/moved.txt"))

        // A presigned URL reaches the same object.
        assertEquals("hello", fetch(client.temporaryURL("a/moved.txt", 60)).text)

        client.delete("a/moved.txt")
        assertFalse(client.objectExists("a/moved.txt"))
    }

    @Test
    fun `a large file goes up in parts`() {
        requireMinio()
        val data = bytes(S3Client.MULTIPART_THRESHOLD + 1234, 7)
        val progress = ArrayList<Double>()
        client.upload("big.bin", data, UploadOptions("application/octet-stream", onProgress = { progress.add(it) }))
        val back = client.download("big.bin")!!
        assertEquals(data.size, back.size)
        assertArrayEquals(data.copyOfRange(S3Client.MULTIPART_THRESHOLD, S3Client.MULTIPART_THRESHOLD + 50), back.copyOfRange(S3Client.MULTIPART_THRESHOLD, S3Client.MULTIPART_THRESHOLD + 50))
        assertArrayEquals(data, back)
        assertEquals(1.0, progress.last(), 0.0)
        assertTrue(progress.size >= 3)
        client.delete("big.bin")
    }

    @Test
    fun `uploader - workspace template, stable keys reuse the object, collisions get a new name`() {
        requireMinio()
        val data = bytes(2048, 3)
        val first = Uploader.uploadFile(UploadRequest(data, "Photo.PNG", destination, client, "jetbrains/{workspace}/{short}.{ext}", workspace, removeLocation = true))
        assertTrue(first.key, Regex("^jetbrains/test-repo/[0-9A-Za-z]{7}\\.png\\z").matches(first.key))
        assertEquals("${destination.publicBaseURL}/jetbrains/test-repo/${first.key.split('/').last()}", first.url)
        assertEquals("MinIO buckets are private by default", 403, fetch(first.url).status)

        val date = LocalDateTime.of(2024, 1, 2, 0, 0)
        val stableA = Uploader.uploadFile(UploadRequest(data, "x.png", destination, client, "{year}/{short}.{ext}", workspace, removeLocation = false, stable = true, date = date))
        val stableB = Uploader.uploadFile(UploadRequest(data, "x.png", destination, client, "{year}/{short}.{ext}", workspace, removeLocation = false, stable = true, date = date))
        assertEquals(stableA.key, stableB.key)
        assertFalse(stableA.reused)
        assertTrue(stableB.reused)

        val one = Uploader.uploadFile(UploadRequest(data, "same.txt", destination, client, "named/{filename}.{ext}", workspace, removeLocation = false))
        val two = Uploader.uploadFile(UploadRequest(bytes(10), "same.txt", destination, client, "named/{filename}.{ext}", workspace, removeLocation = false))
        assertEquals("named/same.txt", one.key)
        assertEquals("named/same 2.txt", two.key)
    }

    @Test
    fun `a short key that is taken gets a new one without a conditional write`() {
        requireMinio()
        val data = bytes(64, 11)
        val first = Uploader.uploadFile(UploadRequest(data, "c.bin", destination, client, "collide/{short}.{ext}", workspace, removeLocation = false))
        // Same bytes and a {sha256}-free template: the next random code is different, never a replacement.
        val second = Uploader.uploadFile(UploadRequest(bytes(64, 12), "c.bin", destination, client, "collide/{short}.{ext}", workspace, removeLocation = false))
        assertTrue(first.key != second.key)
        assertEquals(64L, client.objectInfo(first.key)?.size)
    }

    @Test
    fun `a shared snippet is served as UTF-8 text`() {
        requireMinio()
        val data = "const ad = \"Çağrı\";\n".toByteArray()
        val outcome = Uploader.uploadFile(UploadRequest(data, "main.ts.txt", destination, client, "snippets/{filename}.{ext}", WorkspaceContext("w", "main", ""), removeLocation = true))
        val response = fetch(client.temporaryLink(outcome.key, 60))
        assertEquals("text/plain; charset=utf-8", response.header("content-type"))
        assertEquals("const ad = \"Çağrı\";\n", response.text)
    }

    @Test
    fun `errors map to what the user can act on`() {
        requireMinio()
        val wrongKeys = S3Client(destination, StorageCredentials("minioadmin", "wrong-secret"), http)
        try {
            wrongKeys.list("")
            fail("listed with a wrong secret")
        } catch (error: StorageError) {
            assertEquals(StorageErrorKind.InvalidCredentials, error.detail)
        }
        val noBucket = S3Client(destination.copy(bucket = "missing"), credentials, http)
        try {
            noBucket.testConnection()
            fail("tested a missing bucket")
        } catch (error: StorageError) {
            assertEquals(StorageErrorKind.BucketNotFound("missing"), error.detail)
        }
    }

    @Test
    fun `processed photos keep stable keys made from the original, and the converted name`() {
        requireMinio()
        val original = bytes(4096, 9)
        // Processing that differs between runs, as encoders do between devices.
        var run = 0
        val processImage = { _: ByteArray, filename: String -> bytes(100 + run++, 5) to filename.replace(Regex("\\.jpg\\z"), ".webp") }
        val date = LocalDateTime.of(2025, 6, 1, 0, 0)
        val a = Uploader.uploadFile(UploadRequest(original, "p.jpg", destination, client, "m/{short}.{ext}", workspace, true, processImage, stable = true, date = date))
        val b = Uploader.uploadFile(UploadRequest(original, "p.jpg", destination, client, "m/{short}.{ext}", workspace, true, processImage, stable = true, date = date))
        assertTrue(a.key, Regex("^m/[0-9A-Za-z]{7}\\.webp\\z").matches(a.key))
        assertEquals("p.webp", a.filename)
        assertEquals(a.key, b.key)
        assertTrue(b.reused)
        assertEquals(100L, client.objectInfo(a.key)?.size)
    }

    @Test
    fun `a page uploaded inline is served to be read, not downloaded`() {
        requireMinio()
        val html = "<!doctype html><p>hi</p>".toByteArray()
        client.upload("pub/page.html", html, UploadOptions("text/html; charset=utf-8", inline = true))
        client.upload("pub/other.html", html, UploadOptions("text/html; charset=utf-8"))
        assertNull(fetch(client.temporaryURL("pub/page.html", 60)).header("content-disposition"))
        assertEquals("attachment", fetch(client.temporaryURL("pub/other.html", 60)).header("content-disposition"))
    }

    @Test
    fun `a photo's location is removed on the way up`() {
        requireMinio()
        // The JPEG from CoreTest's EXIF test, with a GPS latitude of 0xab bytes.
        val tiff = ArrayList<Int>()
        fun u16(v: Int) = tiff.addAll(listOf(v and 0xff, v shr 8))
        fun u32(v: Int) = tiff.addAll(listOf(v and 0xff, (v shr 8) and 0xff, (v shr 16) and 0xff, v ushr 24))
        tiff.addAll(listOf(0x49, 0x49)); u16(42); u32(8); u16(1)
        u16(0x8825); u16(4); u32(1); u32(26); u32(0)
        u16(1); u16(0x0002); u16(5); u32(3); u32(44); u32(0)
        repeat(24) { tiff.add(0xab) }
        val body = listOf(0x45, 0x78, 0x69, 0x66, 0, 0) + tiff
        val jpeg = (listOf(0xff, 0xd8, 0xff, 0xe1, (body.size + 2) shr 8, (body.size + 2) and 0xff) + body + listOf(0xff, 0xd9)).map { it.toByte() }.toByteArray()
        val outcome = Uploader.uploadFile(UploadRequest(jpeg, "photo.jpg", destination, client, "photos/{short}.{ext}", workspace, removeLocation = true))
        assertTrue(outcome.locationRemoved)
        val stored = client.download(outcome.key)!!
        assertFalse(stored.contains(0xab.toByte()))
        assertEquals("image/jpeg", fetch(client.temporaryURL(outcome.key, 60)).header("content-type"))
    }
}
