package io.localcodex.agent.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class ModelResumePolicyTest {
    @Test fun exactSuffixRangeAppendsWithLongOffsets() {
        val total = 23_459_811_904L
        val offset = 20_000_000_000L
        val response = ModelResumePolicy.response(206, offset, total,
            "bytes $offset-${total - 1}/$total", total - offset, "identity")
        assertTrue(response.append)
        assertEquals(offset, response.startBytes)
        assertEquals(total - offset, response.responseBytes)
    }

    @Test fun ordinary200RestartsRatherThanAppending() {
        val plan = ModelResumePolicy.response(200, 125L, 500L, null, 500L, null)
        assertFalse(plan.append)
        assertEquals(0L, plan.startBytes)
        assertEquals(500L, plan.responseBytes)
    }

    @Test fun malformedRangesAndLengthsAreRejected() {
        fun bad(status: Int = 206, range: String? = "bytes 100-499/500", length: Long? = 400L, enc: String? = null) =
            assertThrows(IllegalArgumentException::class.java) {
                ModelResumePolicy.response(status, 100L, 500L, range, length, enc)
            }
        bad(range = "bytes 0-499/500")
        bad(range = "bytes 100-498/500")
        bad(range = "bytes 100-499/501")
        bad(range = "bytes 100-499/*")
        bad(range = "bytes 100-499/500 extra")
        bad(range = null)
        bad(length = 399L)
        bad(enc = "gzip")
        bad(status = 200, range = "bytes 100-499/500", length = 500L)
        bad(status = 416, range = null, length = null)
    }

    @Test fun partialNameBindsAssetHashAndRemainingBytes() {
        val asset = ModelCatalog.qwen4b.assets.single()
        assertTrue(ModelResumePolicy.partialName(asset).contains(asset.sha256))
        assertEquals(0L, ModelResumePolicy.remaining(asset.expectedBytes, asset.expectedBytes))
        assertEquals(asset.expectedBytes - 123L, ModelResumePolicy.remaining(asset.expectedBytes, 123L))
        assertThrows(IllegalArgumentException::class.java) { ModelResumePolicy.remaining(500, 501) }
    }

    @Test fun removeDeletesAllPinnedShardsAndPartialFilesButNotUnrelatedFiles() {
        val root = Files.createTempDirectory("model-remove").toFile()
        try {
            val model = ModelCatalog.qwen4moe
            for (asset in model.assets) {
                File(root, asset.filename).writeText("dummy")
                File(root, ModelResumePolicy.partialName(asset)).writeText("partial")
            }
            val unrelated = File(root,"other.part").apply { writeText("keep") }
            assertTrue(ModelStore(root).remove(model))
            assertTrue(unrelated.exists())
            assertEquals(1, root.listFiles()!!.size)
        } finally { root.deleteRecursively() }
    }

    @Test fun cancellationBeforeDownloadRetainsPartialWithoutNetwork() {
        val root = Files.createTempDirectory("model-resume-cancel").toFile()
        try {
            val spec = ModelCatalog.qwen15b
            val partial = File(root, ModelResumePolicy.partialName(spec.assets.single())).apply { writeText("partial") }
            assertThrows(IllegalStateException::class.java) { ModelStore(root).download(spec, cancelled = { true }) }
            assertEquals("partial", partial.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun storesShareProcessLockAndWaitingVerificationCanCancel() {
        val root = Files.createTempDirectory("model-lock").toFile()
        val executor = java.util.concurrent.Executors.newFixedThreadPool(3)
        val held = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val cancel = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            val owner = executor.submit {
                ModelStoreProcessLock.exclusive {
                    held.countDown()
                    check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                }
            }
            assertTrue(held.await(2, java.util.concurrent.TimeUnit.SECONDS))
            val waitingStarted = java.util.concurrent.CountDownLatch(1)
            val waiting = executor.submit<Boolean> {
                runCatching {
                    ModelStore(root).verifiedModel(ModelCatalog.qwen15b) {
                        waitingStarted.countDown()
                        cancel.get()
                    }
                }.isFailure
            }
            assertTrue(waitingStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))
            cancel.set(true)
            assertTrue(waiting.get(2, java.util.concurrent.TimeUnit.SECONDS))
            val unrelated = File(root, ModelCatalog.qwen15b.filename).apply { writeText("owned") }
            val remover = executor.submit<Boolean> { ModelStore(root).remove(ModelCatalog.qwen15b) }
            assertThrows(java.util.concurrent.TimeoutException::class.java) {
                remover.get(200, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            assertTrue(unrelated.exists())
            release.countDown()
            owner.get(2, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue(remover.get(2, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse(unrelated.exists())
        } finally {
            release.countDown()
            executor.shutdownNow()
            root.deleteRecursively()
        }
    }
}
