package dev.blackhole

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class HardwareGateTest {
    @Test fun exclusiveRetryWaitsForExportsAndBlocksNewOnes() = runBlocking {
        withTimeout(5000) {
            val gate = HardwareGate()
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val retryStarted = CompletableDeferred<Unit>()
            val releaseRetry = CompletableDeferred<Unit>()
            val first = async { gate.shared({}) { firstStarted.complete(Unit); releaseFirst.await() } }
            firstStarted.await()
            val retry = async { gate.alone({}) { retryStarted.complete(Unit); releaseRetry.await() } }
            delay(350)
            assertFalse(retryStarted.isCompleted)
            val secondStarted = CompletableDeferred<Unit>()
            val second = async { gate.shared({}) { secondStarted.complete(Unit) } }
            delay(350)
            assertFalse(secondStarted.isCompleted)
            releaseFirst.complete(Unit)
            retryStarted.await()
            assertFalse(secondStarted.isCompleted)
            releaseRetry.complete(Unit)
            first.await(); retry.await(); second.await()
            assertTrue(secondStarted.isCompleted)
        }
    }

    @Test fun failureDoesNotLeaveGateLocked() = runBlocking {
        withTimeout(5000) {
            val gate = HardwareGate()
            try { gate.alone({}) { error("failure") } } catch (_: IllegalStateException) { }
            assertEquals(42, gate.shared({}) { 42 })
            assertEquals(43, gate.alone({}) { 43 })
        }
    }
}
