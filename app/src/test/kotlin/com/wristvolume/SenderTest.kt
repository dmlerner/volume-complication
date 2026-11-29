package com.wristvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SenderTest {
    private fun worker() = Executors.newSingleThreadExecutor()

    @Test fun aBurstSendsTheFirstAndTheLast() {
        val sent = mutableListOf<Int>()
        val firstStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(2)
        val ok = mutableListOf<Int>()
        val s = Sender<Int>(
            send = { v ->
                synchronized(sent) { sent += v }
                if (v == 1) {
                    firstStarted.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
            },
            onSuccess = { synchronized(ok) { ok += it }; done.countDown() },
            executor = worker(),
        )
        s.submit(1)
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
        for (v in 2..10) s.submit(v) // all while 1 is in flight
        release.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(1, 10), sent)
        assertEquals(listOf(1, 10), ok)
    }

    @Test fun aParkedValueEqualToTheSentOneIsSkipped() {
        val sent = mutableListOf<Int>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val idle = CountDownLatch(1)
        val s = Sender<Int>(
            send = { v ->
                sent += v
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
            },
            onSuccess = { idle.countDown() },
            executor = worker(),
        )
        s.submit(5)
        started.await(5, TimeUnit.SECONDS)
        s.submit(7)
        s.submit(5) // back to what is being sent
        release.countDown()
        assertTrue(idle.await(5, TimeUnit.SECONDS))
        Thread.sleep(100)
        assertEquals(listOf(5), sent)
    }

    @Test fun dropParkedForgetsTheWaitingValue() {
        val sent = mutableListOf<Int>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val idle = CountDownLatch(1)
        val s = Sender<Int>(
            send = { v ->
                sent += v
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
            },
            onSuccess = { idle.countDown() },
            executor = worker(),
        )
        s.submit(5)
        started.await(5, TimeUnit.SECONDS)
        s.submit(9)
        s.dropParked() // the picker moved on: 9 was for the old target
        release.countDown()
        assertTrue(idle.await(5, TimeUnit.SECONDS))
        Thread.sleep(100)
        assertEquals(listOf(5), sent)
    }

    @Test fun failuresAreReportedAndLaterValuesStillSend() {
        val failed = mutableListOf<Pair<Int, String>>()
        val ok = mutableListOf<Int>()
        val done = CountDownLatch(2)
        val s = Sender<Int>(
            send = { v -> if (v == 3) throw IOException("down") },
            onSuccess = { ok += it; done.countDown() },
            onFailure = { v, e -> failed += v to (e.message ?: ""); done.countDown() },
            executor = worker(),
        )
        s.submit(3)
        // wait for the failure before the next submit so it is not coalesced
        Thread.sleep(200)
        s.submit(4)
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(3 to "down"), failed)
        assertEquals(listOf(4), ok)
    }

    @Test fun aParkedValueIsSentAfterAFailure() {
        val sent = mutableListOf<Int>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(2)
        val s = Sender<Int>(
            send = { v ->
                sent += v
                if (v == 1) {
                    started.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    throw IOException("boom")
                }
            },
            onSuccess = { done.countDown() },
            onFailure = { _, _ -> done.countDown() },
            executor = worker(),
        )
        s.submit(1)
        started.await(5, TimeUnit.SECONDS)
        s.submit(2)
        release.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(1, 2), sent)
    }
}
