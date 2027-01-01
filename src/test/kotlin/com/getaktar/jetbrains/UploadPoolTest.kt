package com.getaktar.jetbrains

import com.getaktar.jetbrains.core.DestinationConfig
import com.getaktar.jetbrains.core.ProviderPreset
import com.getaktar.jetbrains.core.WorkspaceContext
import com.getaktar.jetbrains.core.ObjectInfo
import com.getaktar.jetbrains.s3.Storage
import com.getaktar.jetbrains.s3.StorageKind
import com.getaktar.jetbrains.s3.UploadOptions
import com.getaktar.jetbrains.upload.PoolItem
import com.getaktar.jetbrains.upload.UploadPool
import com.getaktar.jetbrains.upload.UploadRequest
import com.getaktar.jetbrains.upload.Uploader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Several uploads at once: how many, in which order, and never two files under one key. */
class UploadPoolTest {
    private val threads = Executors.newCachedThreadPool()

    @After
    fun stop() {
        threads.shutdownNow()
    }

    /** Runs the pool and keeps the items on their way at the same time. */
    private fun together(items: List<PoolItem>, isCanceled: () -> Boolean = { false }, onStart: (Int) -> Unit = {}): Pair<List<Int>, List<Set<Int>>> {
        val running = LinkedHashSet<Int>()
        val started = ArrayList<Int>()
        val seen = ArrayList<Set<Int>>()
        UploadPool.run(items, threads, isCanceled) { index ->
            synchronized(seen) {
                running.add(index)
                started.add(index)
                seen.add(running.toSet())
            }
            onStart(index)
            Thread.sleep(20)
            synchronized(seen) { running.remove(index) }
        }
        return started to seen
    }

    @Test
    fun `three at a time, every file once`() {
        val (started, seen) = together(List(10) { PoolItem("$it.png", 1) })
        assertEquals((0 until 10).toSet(), started.toSet())
        assertEquals(10, started.size)
        assertEquals(UploadPool.MAX_AT_ONCE, seen.maxOf { it.size })
    }

    @Test
    fun `big files don't go up together, and one over the limit still goes`() {
        val half = UploadPool.MAX_BYTES / 2 + 1
        val (started, seen) = together(listOf(PoolItem("a", half), PoolItem("b", half), PoolItem("c", UploadPool.MAX_BYTES * 3), PoolItem("d", 1)))
        assertEquals(listOf(0, 1, 2, 3), started)
        assertEquals(1, seen.maxOf { it.size })
    }

    @Test
    fun `files with the same name wait for each other`() {
        val (_, seen) = together(listOf(PoolItem("a.png", 1), PoolItem("A.PNG", 1), PoolItem("b.png", 1)))
        assertTrue(seen.none { it.containsAll(listOf(0, 1)) })
    }

    @Test
    fun `after a cancel nothing new starts, and what is on its way is waited for`() {
        val canceled = CountDownLatch(1)
        val finished = ConcurrentHashMap.newKeySet<Int>()
        UploadPool.run(List(8) { PoolItem("$it", 1) }, threads, { canceled.count == 0L }) { index ->
            canceled.countDown()
            Thread.sleep(150)
            finished.add(index)
        }
        assertTrue("$finished", finished.size in 1..UploadPool.MAX_AT_ONCE)
    }

    @Test
    fun `an error that isn't an upload's is passed on`() {
        try {
            UploadPool.run(List(4) { PoolItem("$it", 1) }, threads, { false }) { throw OutOfMemoryError("test") }
            fail("not thrown")
        } catch (error: OutOfMemoryError) {
            assertEquals("test", error.message)
        }
    }

    /** A bucket slow enough for uploads to overlap. */
    private class SlowStorage : Storage {
        val objects = ConcurrentHashMap<String, ByteArray>()
        val replaced = ConcurrentHashMap.newKeySet<String>()
        override val kind = StorageKind.S3
        override fun publicURL(key: String) = "https://f.example.com/$key"
        override fun objectInfo(key: String): ObjectInfo? = null

        override fun objectExists(key: String): Boolean {
            Thread.sleep(5)
            return objects.containsKey(key)
        }

        override fun upload(key: String, data: ByteArray, options: UploadOptions): String {
            Thread.sleep(20)
            if (objects.put(key, data) != null) replaced.add(key)
            return key
        }
    }

    @Test
    fun `uploads at the same time never share a key`() {
        val storage = SlowStorage()
        val destination = DestinationConfig(
            id = "POOL", name = "Test", preset = ProviderPreset.MINIO, endpoint = "http://127.0.0.1", region = "auto", bucket = "b",
            publicBaseURL = "https://f.example.com", objectPathTemplate = "{filename}.{ext}", forcePathStyle = true,
        )
        val outcomes = threads.invokeAll(List(8) { n ->
            Callable {
                Uploader.uploadFile(UploadRequest(byteArrayOf(n.toByte()), "same.txt", destination, storage, "in/{filename}.{ext}", WorkspaceContext(), removeLocation = false))
            }
        }, 30, TimeUnit.SECONDS).map { it.get() }
        assertEquals(8, outcomes.map { it.key }.toSet().size)
        assertTrue(storage.replaced.isEmpty())
        assertTrue(outcomes.any { it.key == "in/same.txt" })
        outcomes.forEachIndexed { n, outcome -> assertEquals(n.toByte(), storage.objects[outcome.key]!![0]) }
        // Free again once written: the next one looks in the bucket.
        val next = Uploader.uploadFile(UploadRequest(byteArrayOf(9), "other.txt", destination, storage, "in/{filename}.{ext}", WorkspaceContext(), removeLocation = false))
        assertEquals("in/other.txt", next.key)
    }
}
