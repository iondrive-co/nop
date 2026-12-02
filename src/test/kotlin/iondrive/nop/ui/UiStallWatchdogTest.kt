package iondrive.nop.ui

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UiStallWatchdogTest {
    private val ui = Executors.newSingleThreadExecutor { Thread(it, "test-ui") }
    private val now = AtomicLong(0)
    private val warnings = CopyOnWriteArrayList<String>()
    private val infos = CopyOnWriteArrayList<String>()
    private val watchdog = UiStallWatchdog(
        clock = now::get,
        post = ui::execute,
        warn = warnings::add,
        info = infos::add,
    )

    @AfterEach fun stop() {
        ui.shutdownNow()
    }

    /** Waits for everything already posted to the UI thread to have run. */
    private fun settle() {
        ui.submit {}.get(5, TimeUnit.SECONDS)
    }

    // Named, so that it is a frame the report can be checked for.
    private fun stuckOnTheDisk(release: CountDownLatch) {
        release.await()
    }

    @Test fun `a stuck UI thread is reported with where it is stuck, and again once it answers`() {
        watchdog.tick()
        settle()

        val release = CountDownLatch(1)
        val stuck = CountDownLatch(1)
        var uiThread: Thread? = null
        ui.execute {
            uiThread = Thread.currentThread()
            stuck.countDown()
            stuckOnTheDisk(release)
        }
        stuck.await()
        // Past the signal and parked in stuckOnTheDisk, so that is where its stack is read.
        while (uiThread!!.state != Thread.State.WAITING) Thread.onSpinWait()

        watchdog.tick()
        now.set(499)
        watchdog.tick()
        assertTrue(warnings.isEmpty(), "reported before the UI thread had been gone long enough")

        now.set(500)
        watchdog.tick()
        assertEquals(1, warnings.size)
        assertContains(warnings.single(), "has not answered for 500 ms")
        assertContains(warnings.single(), "stuckOnTheDisk")

        now.set(4_000)
        watchdog.tick()
        assertEquals(1, warnings.size, "reported the same stall again too soon")
        now.set(5_500)
        watchdog.tick()
        assertEquals(2, warnings.size)

        release.countDown()
        settle()
        watchdog.tick()
        assertContains(infos.single(), "UI thread answered again after 5500 ms")
    }

    @Test fun `a UI thread that answers in time is never reported`() {
        repeat(10) {
            watchdog.tick()
            settle()
            now.addAndGet(400)
            watchdog.tick()
        }
        assertTrue(warnings.isEmpty())
        assertTrue(infos.isEmpty())
    }

    @Test fun `a heartbeat that recovers before the next sample still records the stall`() {
        var heartbeat: Runnable? = null
        val watch = UiStallWatchdog(now::get, { heartbeat = it }, warnings::add, infos::add)
        watch.tick()
        now.set(650)
        heartbeat!!.run()
        now.set(700)
        watch.tick()
        assertTrue(warnings.isEmpty())
        assertContains(infos.single(), "after 650 ms")
        assertContains(infos.single(), "stack sampled after recovery")
    }

    @Test fun `a blocked EDT reports the thread holding its monitor`() {
        val ready = CountDownLatch(1)
        val release = CountDownLatch(1)
        val monitor = Any()
        val owner = thread(name = "test-monitor-owner", isDaemon = true) {
            synchronized(monitor) {
                ready.countDown()
                release.await()
            }
        }
        try {
            assertTrue(ready.await(15, TimeUnit.SECONDS))
            watchdog.tick()
            settle()
            val eventThread = AtomicReference<Thread>()
            ui.execute {
                eventThread.set(Thread.currentThread())
                synchronized(monitor) {}
            }
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (eventThread.get()?.state != Thread.State.BLOCKED && System.nanoTime() < until) Thread.sleep(5)
            assertEquals(Thread.State.BLOCKED, eventThread.get()?.state)
            watchdog.tick()
            now.set(500)
            watchdog.tick()
            val report = warnings.single()
            assertContains(report, "\"test-ui\" BLOCKED")
            assertContains(report, "held by \"test-monitor-owner\"")
            assertContains(report, "\"test-monitor-owner\" WAITING")
            assertContains(report, "CountDownLatch.await")
        } finally {
            release.countDown()
            owner.join(15_000)
        }
    }
}
