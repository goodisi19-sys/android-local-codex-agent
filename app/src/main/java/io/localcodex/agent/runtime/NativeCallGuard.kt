package io.localcodex.agent.runtime

import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

/** JVM watchdog cannot forcibly interrupt JNI. Once abandoned, no new native calls are admitted.
 * Stop runs independently; destruction is serialized behind actual generation completion and stop return.
 */
internal class NativeCallGuard(
    private val stopNative: () -> Unit,
    private val closeNative: () -> Unit,
    private val idleTimeoutMs: Long = 120_000L,
    private val closeTimeoutMs: Long = 5_000L,
    private val hardTimeoutMs: Long = 600_000L
) {
    private val native = Executors.newSingleThreadExecutor { r -> Thread(r,"geniex-native").apply { isDaemon=true } }
    private val closing = AtomicBoolean(false)
    private val finished = CompletableFuture<Boolean>()
    private val lock = Any()
    fun isUsable() = !closing.get()
    fun <T> call(block: () -> T): T = callProgress { block() }

    /** Progress means a real nonempty generated fragment, not prefill polling or UI animation. */
    fun <T> callProgress(block: (() -> Unit) -> T): T {
        val start = System.nanoTime()
        val progress = java.util.concurrent.atomic.AtomicLong(start)
        val future = synchronized(lock) {
            check(isUsable()) { "Native runtime is closing" }
            native.submit(Callable { check(isUsable()) { "Native runtime is closing" }; block { progress.set(System.nanoTime()) } })
        }
        val hardDeadline = start + TimeUnit.MILLISECONDS.toNanos(hardTimeoutMs)
        try {
            while (true) {
                check(isUsable()) { "Native operation abandoned; reload model" }
                val now = System.nanoTime()
                val remaining = TimeUnit.NANOSECONDS.toMillis(minOf(hardDeadline-now,
                    progress.get()+TimeUnit.MILLISECONDS.toNanos(idleTimeoutMs)-now))
                if (remaining <= 0) {
                    requestShutdown()
                    throw IllegalStateException("Native generation timed out; release not yet confirmed")
                }
                try {
                    val result = future.get(minOf(remaining, 100L),TimeUnit.MILLISECONDS)
                    check(isUsable()) { "Native operation abandoned; reload model" }
                    return result
                } catch (_:TimeoutException) { }
            }
        } catch(e:InterruptedException) {
            requestShutdown(); Thread.currentThread().interrupt()
            throw IllegalStateException("Native operation interrupted; release not yet confirmed")
        } catch(e:ExecutionException) {
            throw (e.cause as? Exception ?: IllegalStateException("Native operation failed"))
        }
    }
    fun requestShutdown() {
        synchronized(lock) { if (!closing.compareAndSet(false,true)) return }
        // Never interrupt or cancel the native worker and pretend JNI has returned.
        Thread({
            try { stopNative() } catch (_:Throwable) { /* call returned; destruction can now be attempted */ }
            native.execute {
                val released = runCatching { closeNative() }.isSuccess
                finished.complete(released)
                native.shutdown()
            }
        },"geniex-stop").apply { isDaemon=true; start() }
    }
    fun closeAwait(): Boolean {
        requestShutdown()
        return try { finished.get(closeTimeoutMs,TimeUnit.MILLISECONDS) }
        catch (_:TimeoutException) { false }
        catch (_:InterruptedException) { Thread.currentThread().interrupt(); false }
    }
}
