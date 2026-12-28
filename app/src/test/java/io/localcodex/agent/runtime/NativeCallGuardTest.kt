package io.localcodex.agent.runtime
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
class NativeCallGuardTest {
 @Test fun stalledGenerationReturnsWithoutReleasingLease() {
  val lease=RuntimeLease.acquire("test-a")
  val release=CountDownLatch(1)
  val stopped=AtomicBoolean(false)
  val guard=NativeCallGuard({stopped.set(true)},{lease.release()},50,50)
  try {
   assertThrows(IllegalStateException::class.java){guard.call{release.await()}}
   assertFalse(guard.isUsable())
   assertFalse(guard.closeAwait())
   assertTrue(RuntimeLease.isOccupied())
   assertThrows(IllegalStateException::class.java){guard.call{1}}
  } finally { release.countDown(); repeat(20){if(!guard.closeAwait())Thread.sleep(10)} }
  assertTrue(stopped.get());assertFalse(RuntimeLease.isOccupied())
 }
 @Test fun stalledStopPreventsDestructionAndLeaseRelease() {
  val lease=RuntimeLease.acquire("test-b")
  val release=CountDownLatch(1)
  val closed=AtomicBoolean(false)
  val guard=NativeCallGuard({release.await()},{closed.set(true);lease.release()},500,50)
  try {
   assertEquals(42,guard.call{42})
   assertFalse(guard.closeAwait())
   assertFalse(closed.get());assertTrue(RuntimeLease.isOccupied())
  } finally {release.countDown();repeat(20){if(!guard.closeAwait())Thread.sleep(10)}}
  assertTrue(closed.get());assertFalse(RuntimeLease.isOccupied())
 }

 @Test fun realProgressExtendsIdleButNotHardDeadline() {
  val guard=NativeCallGuard({}, {}, 200, 100, 2000)
  assertEquals(7,guard.callProgress{progress->repeat(8){Thread.sleep(40);progress()};7})
  assertTrue(guard.closeAwait())
  val hard=NativeCallGuard({}, {}, 200, 100, 300)
  val release=CountDownLatch(1)
  try {
   assertThrows(IllegalStateException::class.java){hard.callProgress{progress->repeat(30){Thread.sleep(20);progress()};release.await()}}
   assertFalse(hard.isUsable())
  } finally {release.countDown()}
 }
 @Test fun destructionFailureKeepsLease() {
  val lease=RuntimeLease.acquire("test-c")
  val guard=NativeCallGuard({}, { error("native destroy rc != 0") },500,100)
  try {assertFalse(guard.closeAwait());assertTrue(RuntimeLease.isOccupied())}
  finally {lease.release() /* test-only cleanup */ }
 }
}
