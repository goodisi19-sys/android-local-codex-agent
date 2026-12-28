package io.localcodex.agent.runtime

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Bounded caller wait without interrupting native initialization. Ownership is handed off exactly once;
 * a late native object is disposed by the worker (or a separate cleanup thread), never by the waiting caller.
 */
internal object NativeOpenAwaiter {
    fun <T:Any> await(timeoutMs: Long = 180_000L, cancelled: () -> Boolean = { false },
                      startFailed: () -> Unit = {}, create: (() -> Boolean) -> T,
                      discard: (T) -> Unit): T {
        require(timeoutMs > 0)
        val lock=Any()
        val completed=CountDownLatch(1)
        var abandoned=false
        var claimed=false
        var result: Result<T>?=null
        val isAbandoned={ synchronized(lock){abandoned} }
        val worker=Thread({
            val produced=runCatching { create(isAbandoned) }
            val late=synchronized(lock) {
                if(abandoned) produced.getOrNull()
                else {result=produced;null}
            }
            completed.countDown()
            late?.let { runCatching { discard(it) } }
        },"geniex-open").apply{isDaemon=true}
        try { worker.start() } catch(e:Throwable) { startFailed(); throw e }
        val deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        try {
            while(true) {
                check(!cancelled() && !Thread.currentThread().isInterrupted) { "Native load abandoned" }
                val remaining=TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime())
                check(remaining>0) { "Native load timed out; release not yet confirmed" }
                if(completed.await(minOf(remaining,100L),TimeUnit.MILLISECONDS)) {
                    check(!cancelled() && !Thread.currentThread().isInterrupted && System.nanoTime()<deadline) { "Native load abandoned" }
                    val owned=synchronized(lock) {
                        val value=result ?: error("Missing native load result")
                        result=null;claimed=true
                        value
                    }
                    return owned.getOrThrow()
                }
            }
        } catch(e:InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Native load interrupted; release not yet confirmed")
        } finally {
            val late=synchronized(lock) {
                if(claimed) null else {
                    abandoned=true
                    result?.getOrNull().also { result=null }
                }
            }
            late?.let { value -> Thread({runCatching{discard(value)}},"geniex-late-close").apply{isDaemon=true;start()} }
        }
    }
}
