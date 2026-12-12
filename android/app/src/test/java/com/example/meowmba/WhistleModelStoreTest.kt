package com.example.meowmba

import com.example.meowmba.core.audio.*
import java.io.File
import java.security.MessageDigest
import java.io.ByteArrayInputStream
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WhistleModelStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val bytes = "pinned-model-fixture".toByteArray()
    private fun artifact(data: ByteArray = bytes) = WhistleArtifact("https://huggingface.co/fixture", MessageDigest.getInstance("SHA-256")
        .digest(data).joinToString("") { "%02x".format(it) }, data.size.toLong())

    @Test fun `bundled model is installed atomically and does not invoke downloader`() = runBlocking {
        val root = temp.newFolder()
        var downloads = 0
        val store = WhistleModelStore(
            root, artifact(),
            WhistleModelDownloader { _, _, _ -> downloads++ },
            bundled = { ByteArrayInputStream(bytes) },
        )
        store.ensure().getOrThrow()
        assertArrayEquals(bytes, store.modelFile.readBytes())
        assertEquals(0, downloads)
        assertFalse(File(root, "whistle.cact.part").exists())
    }

    @Test fun `bundled-only ensure fails without asset and never invokes downloader`() = runBlocking {
        val root = temp.newFolder()
        var downloads = 0
        val store = WhistleModelStore(root, artifact(), WhistleModelDownloader { _, _, _ -> downloads++ })
        assertTrue(store.ensureBundled().isFailure)
        assertEquals(0, downloads)
        assertFalse(store.modelFile.exists())
    }

    @Test fun `bundled-only ensure repairs invalid file without network`() = runBlocking {
        val root = temp.newFolder()
        File(root, "whistle.cact").writeText("corrupt")
        var downloads = 0
        val store = WhistleModelStore(
            root, artifact(),
            WhistleModelDownloader { _, _, _ -> downloads++ },
            bundled = { ByteArrayInputStream(bytes) },
        )
        store.ensureBundled().getOrThrow()
        assertArrayEquals(bytes, store.modelFile.readBytes())
        assertEquals(0, downloads)
    }

    @Test fun `cancelled bundled install removes partial and preserves prior model`() = runBlocking {
        val root = temp.newFolder()
        val original = "old-owner-copy".toByteArray()
        File(root, "whistle.cact").writeBytes(original)
        val entered = CompletableDeferred<Unit>()
        val store = WhistleModelStore(
            root, artifact(),
            bundled = {
                object : java.io.InputStream() {
                    override fun read(): Int { entered.complete(Unit); return 1 }
                }
            },
        )
        val job = launch { store.ensureBundled() }
        entered.await()
        job.cancelAndJoin()
        assertArrayEquals(original, store.modelFile.readBytes())
        assertFalse(File(root, "whistle.cact.part").exists())
    }

    @Test fun `invalid bundled model falls back to downloader and keeps atomic promotion`() = runBlocking {
        val root = temp.newFolder()
        var downloads = 0
        val store = WhistleModelStore(
            root, artifact(),
            WhistleModelDownloader { _, target, _ -> downloads++; target.writeBytes(bytes) },
            bundled = { ByteArrayInputStream(ByteArray(bytes.size) { 1 }) },
        )
        store.ensure().getOrThrow()
        assertEquals(1, downloads)
        assertArrayEquals(bytes, store.modelFile.readBytes())
        assertFalse(File(root, "whistle.cact.part").exists())
    }

    @Test fun `download is atomically verified and a valid cache is reused`() = runBlocking {
        val root = temp.newFolder()
        var downloads = 0
        val store = WhistleModelStore(root, artifact(), WhistleModelDownloader { _, target, _ -> downloads++; target.writeBytes(bytes) })
        assertFalse(store.ready())
        assertTrue(store.ensure().isSuccess)
        assertTrue(store.ready())
        assertEquals(store.modelFile, store.validatedModelFile())
        assertTrue(store.ensure().isSuccess)
        assertEquals(1, downloads)
        assertFalse(File(root, "whistle.cact.part").exists())
    }

    @Test fun `wrong digest never replaces existing model and partial is removed`() = runBlocking {
        val root = temp.newFolder()
        val original = File(root, "whistle.cact").apply { writeText("old-owner-copy") }
        val store = WhistleModelStore(root, artifact(), WhistleModelDownloader { _, target, _ -> target.writeBytes(ByteArray(bytes.size) { 9 }) })
        assertTrue(store.ensure().isFailure)
        assertEquals("old-owner-copy", original.readText())
        assertFalse(store.ready())
        assertFalse(File(root, "whistle.cact.part").exists())
    }

    @Test fun `cache does not cross artifact pins and disk edits invalidate readiness`() = runBlocking {
        val root = temp.newFolder()
        val store = WhistleModelStore(root, artifact(), WhistleModelDownloader { _, target, _ -> target.writeBytes(bytes) })
        store.ensure().getOrThrow()
        val otherPin = WhistleModelStore(root, artifact(ByteArray(bytes.size) { 4 }))
        assertFalse(otherPin.ready())
        assertNull(otherPin.validatedModelFile())
        store.modelFile.appendText("changed")
        assertFalse(store.ready())
        assertNull(store.validatedModelFile())
    }

    @Test fun `cancelled download removes partial and preserves prior model`() = runBlocking {
        val root = temp.newFolder()
        File(root, "whistle.cact").writeText("old")
        val entered = CompletableDeferred<Unit>()
        val store = WhistleModelStore(root, artifact(), WhistleModelDownloader { _, target, _ ->
            target.writeText("partial"); entered.complete(Unit); awaitCancellation()
        })
        val job = launch { store.ensure() }
        entered.await(); job.cancelAndJoin()
        assertEquals("old", store.modelFile.readText())
        assertFalse(File(root, "whistle.cact.part").exists())
    }
}
