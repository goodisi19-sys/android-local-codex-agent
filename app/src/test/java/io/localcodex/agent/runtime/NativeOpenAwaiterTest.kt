package io.localcodex.agent.runtime
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
class NativeOpenAwaiterTest {
 @Test fun normalHandoffNeverDiscards() {
  val disposed=AtomicBoolean(false)
  val handle=Any()
  assertSame(handle,NativeOpenAwaiter.await(timeoutMs=1000,create={handle},discard={disposed.set(true)}))
  assertFalse(disposed.get())
 }
 @Test fun timeoutRetainsLeaseUntilLateHandleIsDestroyed() {
  val lease=RuntimeLease.acquire("slow-open")
  val release=CountDownLatch(1)
  val disposed=CountDownLatch(1)
  try {
   assertThrows(IllegalStateException::class.java){
    NativeOpenAwaiter.await(timeoutMs=60,create={release.await();Any()},discard={lease.release();disposed.countDown()})
   }
   assertTrue(RuntimeLease.isOccupied())
   assertThrows(IllegalStateException::class.java){RuntimeLease.acquire("another")}
  } finally {release.countDown()}
  assertTrue(disposed.await(2,TimeUnit.SECONDS));assertFalse(RuntimeLease.isOccupied())
 }
 @Test fun cancellationDropsLateResultExactlyOnce() {
  val cancel=AtomicBoolean(false)
  val started=CountDownLatch(1)
  val release=CountDownLatch(1)
  val disposed=CountDownLatch(1)
  val count=java.util.concurrent.atomic.AtomicInteger()
  val trigger=Thread{started.await();cancel.set(true)}.apply{start()}
  try {
   assertThrows(IllegalStateException::class.java) {
    NativeOpenAwaiter.await(timeoutMs=1000,cancelled=cancel::get,create={started.countDown();release.await();Any()},discard={count.incrementAndGet();disposed.countDown()})
   }
  } finally {release.countDown();trigger.join(1000)}
  assertTrue(disposed.await(2,TimeUnit.SECONDS));assertEquals(1,count.get())
 }
}
