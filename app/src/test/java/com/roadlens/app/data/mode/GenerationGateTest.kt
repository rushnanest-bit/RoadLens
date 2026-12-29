package com.roadlens.app.data.mode

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GenerationGateTest {

    @Test
    fun rootLeaseAcquireAndRelease_tracksActiveCountIdempotently() {
        val gate = GenerationGate()
        val l1 = gate.tryAcquire()!!
        val l2 = gate.tryAcquire()!!
        assertEquals(2, gate.activeLeaseCount())
        assertTrue(l1.isActive())

        l1.release()
        l1.release() // idempotent second release
        assertFalse(l1.isActive())
        assertEquals(1, gate.activeLeaseCount())

        l2.close()
        assertEquals(0, gate.activeLeaseCount())
    }

    @Test
    fun closeAdmission_rejectsNewRootLeases_andCompletesWaiterOnlyAfterLastRelease() {
        val gate = GenerationGate()
        val l1 = gate.tryAcquire()!!
        val l2 = gate.tryAcquire()!!

        val waiter = gate.closeAdmission()!!
        assertFalse(waiter.isCompleted)
        assertTrue(gate.isClosedOrRetired())
        assertNull(gate.tryAcquire())

        l1.release()
        assertFalse(waiter.isCompleted)

        l2.release()
        assertTrue(waiter.isCompleted)
        assertNull(gate.closeAdmission())
    }

    @Test
    fun repeatedCloseTimeoutReopenAcquireClose_usesFreshDrainSignal() {
        val gate = GenerationGate()

        // Cycle 1A: Lease 1 held across timeout & reopen, released while reopened
        val l1 = gate.tryAcquire()!!
        val sig1 = gate.closeAdmission()!!
        assertFalse(sig1.isCompleted)
        assertTrue(gate.reopenIfNotRetired())
        val l2 = gate.tryAcquire()!!
        l1.release()
        assertFalse(sig1.isCompleted)

        val sig2 = gate.closeAdmission()!!
        assertNotSame(sig1, sig2)
        assertFalse(sig2.isCompleted)
        l2.release()
        assertTrue(sig2.isCompleted)

        // Cycle 1B: Completed signal prior to reopen is never reused by subsequent close
        assertTrue(gate.reopenIfNotRetired())
        val l3 = gate.tryAcquire()!!
        val sig3 = gate.closeAdmission()!!
        assertNotSame(sig2, sig3)
        assertFalse(sig3.isCompleted)
        l3.release()
        assertTrue(sig3.isCompleted)
    }

    @Test
    fun parentChildLease_succeedsWhileAdmissionClosed_rejectsReleasedParent_andIsAtomic() = runBlocking {
        val gate = GenerationGate()
        val parent = gate.tryAcquire()!!
        val waiter = gate.closeAdmission()!!

        val child = parent.tryAcquireChild()
        assertNotNull(child)
        assertEquals(2, gate.activeLeaseCount())

        parent.release()
        assertFalse(waiter.isCompleted)
        assertNull(parent.tryAcquireChild())
        assertEquals(1, gate.activeLeaseCount())

        child!!.release()
        assertTrue(waiter.isCompleted)

        // Concurrency race: synchronized simultaneous barrier for parent.tryAcquireChild() vs parent.release()
        repeat(200) {
            val raceGate = GenerationGate()
            val raceParent = raceGate.tryAcquire()!!
            val raceWaiter = raceGate.closeAdmission()!!
            val ready = java.util.concurrent.CountDownLatch(2)
            val start = java.util.concurrent.CountDownLatch(1)
            val childJob = async(Dispatchers.Default) {
                ready.countDown()
                start.await()
                raceParent.tryAcquireChild()
            }
            val releaseJob = async(Dispatchers.Default) {
                ready.countDown()
                start.await()
                raceParent.release()
                raceParent.release()
                null
            }
            ready.await()
            start.countDown()
            val wonChild = listOf(childJob, releaseJob).awaitAll().firstOrNull { it != null }
            assertTrue(raceGate.activeLeaseCount() >= 0)
            if (wonChild != null) {
                assertFalse(raceWaiter.isCompleted)
                assertEquals(1, raceGate.activeLeaseCount())
                wonChild.release()
                wonChild.release()
            } else {
                assertEquals(0, raceGate.activeLeaseCount())
                assertTrue(raceWaiter.isCompleted)
            }
            assertEquals(0, raceGate.activeLeaseCount())
            assertTrue(raceWaiter.isCompleted)
        }
    }

    @Test
    fun retiredGate_rejectsAllLeasesAndCannotBeReopened() {
        val gate = GenerationGate()
        val parent = gate.tryAcquire()!!
        gate.markRetired()

        assertTrue(gate.isRetired())
        assertFalse(gate.reopenIfNotRetired())
        assertNull(gate.tryAcquire())
        assertNull(parent.tryAcquireChild())
        assertFalse(parent.isActive())
        parent.release()
    }
}
