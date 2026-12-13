package dev.aiharness.device

import dev.aiharness.device.MeetingDeferredDrainPolicy.Route
import dev.aiharness.device.MeetingDeferredDrainPolicy.Source
import dev.aiharness.device.MeetingDeferredTickets.Reconciliation
import dev.aiharness.device.MeetingDeferredTrigger.Charging
import dev.aiharness.device.MeetingDeferredTrigger.DeviceIdle
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeetingDeferredTicketsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val source = Source("meeting-synthetic", "offered-run-1")
    private val chunks = listOf(chunk(0), chunk(5_000))
    private val scheduler = FakeScheduler()
    private var now = 1L
    private val expiry = 1_000L
    private var sync: (File) -> Unit = {} // Windows fixture; the Android backend defaults to Os.fsync.
    private var createMarker: (Path) -> Unit = { Files.createFile(it) }
    private fun registry(root: File = tmp.root) = MeetingDeferredTickets(root, scheduler, { now }, { sync(it) }, { createMarker(it) })
    private fun File.record() = resolve("meeting-deferred-ticket.v1")
    private fun File.stage() = resolve("meeting-deferred-ticket.v1.next")
    private fun offer(
        source: Source = this.source,
        route: Route = Route.LocalOnly,
        retain: Boolean = false,
        chunks: List<MeetingDeferredChunk> = this.chunks,
    ) = MeetingDeferredTickets.Offer.fromStoppedRun(source, route, retain, expiry, chunks)
    private fun MeetingDeferredTickets.arm(): UUID = assertNotNull(offer()).let { assertNotNull(armConfirmed(it, it)) }

    @Test fun `only the exact explicitly confirmed offer can arm and can be used only once`() {
        val registry = registry()
        val selection = assertNotNull(offer())
        assertNull(registry.armConfirmed(selection, assertNotNull(offer())))
        assertTrue(scheduler.attempts.isEmpty())
        val nonce = assertNotNull(registry.armConfirmed(selection, selection))
        assertTrue(registry.revoke(nonce))
        assertNull(registry.armConfirmed(selection, selection))
        assertEquals(listOf(Charging, DeviceIdle), scheduler.attempts)
    }

    @Test fun `rejects non-local retained and malformed or unordered chunk sets`() {
        assertNull(offer(route = Route.Online))
        assertNull(offer(route = Route.Unknown))
        assertNull(offer(retain = true))
        assertNull(offer(source = source.copy(sourceId = "../run")))
        assertNull(offer(chunks = emptyList()))
        assertNull(offer(chunks = (0..12).map { chunk(it * 1_000L) }))
        assertNull(offer(chunks = chunks.reversed()))
        assertNull(offer(chunks = listOf(chunks[0], chunks[0])))
        assertNull(offer(chunks = listOf(chunks[0].copy(key = "pending-000000000000000-1.wav"))))
        assertNull(offer(chunks = listOf(chunks[0].copy(key = "pending-00000000000000-2147483648.wav"))))
        assertNull(offer(chunks = listOf(chunk(Long.MAX_VALUE))))
        assertNull(offer(chunks = listOf(chunks[0].copy(wavBytes = 75))))
        assertNull(offer(chunks = listOf(chunks[0].copy(wavBytes = 77))))
        assertNull(offer(chunks = listOf(chunks[0].copy(wavBytes = 320_046))))
        assertNull(offer(chunks = listOf(chunks[0].copy(captureSha256 = "not-a-digest"))))
    }

    @Test fun `persists the exact ordered bounded metadata snapshot and can cold claim an intact pair`() {
        val input = (0..11).map { chunk(it * 1_000L) }.toMutableList()
        val expected = input.toList()
        val offered = assertNotNull(offer(chunks = input))
        input.reverse()
        input.clear()
        val nonce = assertNotNull(registry().armConfirmed(offered, offered))
        assertEquals(setOf(tmp.root.record()), tmp.root.listFiles()?.toSet())
        assertTrue(tmp.root.record().length() in 1..2_048)
        val restored = assertNotNull(registry().claim(DeviceIdle, nonce))
        assertEquals(nonce, restored.nonce)
        assertEquals(source, restored.source)
        assertEquals(expiry, restored.expiresAtElapsedMs)
        assertEquals(expected, restored.chunks)
        assertEquals(listOf(Charging, DeviceIdle), scheduler.attempts) // Claim never schedules.
    }

    @Test fun `second registration failure or throw is never eligible even when cancellation fails`() {
        for (throws in listOf(false, true)) {
            val root = tmp.newFolder()
            scheduler.reset()
            scheduler.onRegister = { trigger, _ ->
                if (trigger == DeviceIdle && throws) throw IllegalStateException("synthetic failure")
                trigger == Charging
            }
            scheduler.onCancel = { _, nonce ->
                assertNull(registry(root).claim(Charging, nonce)) // Terminal before cancellation.
                throw IllegalStateException("synthetic cancellation failure")
            }
            assertNull(offeredArm(registry(root)))
            val stray = assertNotNull(scheduler.jobs[Charging])
            assertNull(registry(root).claim(Charging, stray))
            assertNull(registry(root).currentTicket())
        }
    }

    @Test fun `early delivery invalidates registering before either job can claim`() {
        val registry = registry()
        scheduler.onRegister = { trigger, nonce ->
            assertNull(registry.claim(trigger, nonce))
            true
        }
        assertNull(offeredArm(registry))
        assertEquals(listOf(Charging, DeviceIdle), scheduler.attempts)
        assertTrue(scheduler.jobs.isEmpty())
        assertNull(registry.currentTicket())
    }

    @Test fun `failed early invalidation before marker creation cannot promote the registering ticket`() {
        lateinit var nonce: UUID
        scheduler.onRegister = { trigger, current ->
            nonce = current
            if (trigger == Charging) {
                createMarker = { throw IOException("synthetic failure before creation") }
                assertNull(registry().claim(trigger, current))
                assertFalse(tmp.root.stage().exists())
            }
            true
        }
        scheduler.onCancel = { _, _ -> throw IllegalStateException("synthetic cancellation failure") }
        assertNull(offeredArm(registry()))
        assertEquals(listOf(Charging, DeviceIdle), scheduler.attempts)
        assertEquals(listOf(Charging, DeviceIdle), scheduler.cancels)
        assertEquals(setOf(nonce), scheduler.jobs.values.toSet())
        assertEquals(1, tmp.root.record().readBytes()[5].toInt()) // Durable Registering, never Armed.
        createMarker = { Files.createFile(it) }
        assertNull(registry().claim(DeviceIdle, nonce))
        assertNull(offeredArm(registry()))
    }

    @Test fun `early invalidation failure is not repaired by promoting when the filesystem recovers`() {
        var failures = 0
        scheduler.onRegister = { trigger, nonce ->
            if (trigger == Charging) {
                createMarker = { marker ->
                    if (failures++ == 0) throw IOException("one staging failure")
                    Files.createFile(marker)
                }
                assertNull(registry().claim(trigger, nonce))
                assertFalse(tmp.root.stage().exists())
            }
            true
        }
        // Both registrations succeed and writes now work. The only valid next phase is Terminal.
        assertNull(offeredArm(registry()))
        assertEquals(2, failures)
        assertEquals(listOf(Charging, DeviceIdle), scheduler.attempts)
        assertTrue(scheduler.jobs.isEmpty())
        assertEquals(4, tmp.root.record().readBytes()[5].toInt())
    }

    @Test fun `directory sync failure after arm promotion cannot grant authority even with both jobs`() {
        var syncs = 0
        sync = { directory ->
            assertEquals(tmp.root, directory)
            assertTrue(tmp.root.stage().exists())
            if (++syncs == 4) throw IOException("synthetic arm directory sync failure")
        }
        scheduler.onCancel = { _, _ -> throw IllegalStateException("synthetic cancellation failure") }
        assertNull(offeredArm(registry()))
        assertEquals(4, syncs)
        assertEquals(2, tmp.root.record().readBytes()[5].toInt()) // Rename visible but untrusted.
        val nonce = assertNotNull(scheduler.jobs[Charging])
        assertEquals(nonce, scheduler.jobs[DeviceIdle])
        assertNull(registry().claim(Charging, nonce))
        assertNull(offeredArm(registry()))
        assertFalse(registry().revoke(nonce))
    }

    @Test fun `directory sync failure after claim or revoke promotion denies both versions`() {
        for ((claim, promotedCode) in listOf(true to 3, false to 4)) {
            val root = tmp.newFolder()
            scheduler.reset()
            sync = {}
            val registry = registry(root)
            val nonce = registry.arm()
            val original = root.record().readBytes()
            var syncs = 0
            sync = { if (++syncs == 2) throw IOException("synthetic promotion directory sync failure") }
            if (claim) assertNull(registry.claim(Charging, nonce)) else assertFalse(registry.revoke(nonce))
            assertTrue(scheduler.cancels.isEmpty())
            assertEquals(2, syncs)
            assertTrue(root.stage().exists())
            assertEquals(promotedCode, root.record().readBytes()[5].toInt())
            assertNull(registry(root).claim(DeviceIdle, nonce))
            assertNull(offeredArm(registry(root)))
            root.record().writeBytes(original) // Model an older visible name after a crash.
            assertNull(registry(root).claim(Charging, nonce))
            assertNull(offeredArm(registry(root)))
            assertEquals(listOf(Charging, DeviceIdle), scheduler.attempts)
        }
    }

    @Test fun `directory sync failure before the first promotion does not register either job`() {
        sync = { throw IOException("synthetic marker sync failure") }
        assertNull(offeredArm(registry()))
        assertTrue(tmp.root.stage().exists())
        assertFalse(tmp.root.record().exists())
        assertTrue(scheduler.attempts.isEmpty())
        sync = {}
        assertNull(offeredArm(registry()))
    }

    @Test fun `a lost or mismatched registration is terminal and never re-arms`() {
        val nonce = registry().arm()
        val unrelated = UUID.randomUUID()
        scheduler.jobs[DeviceIdle] = unrelated
        assertNull(registry().claim(Charging, nonce))
        assertEquals(mapOf(DeviceIdle to unrelated), scheduler.jobs)
        scheduler.jobs[DeviceIdle] = nonce // Finding both later can't resurrect the ticket.
        scheduler.jobs[Charging] = nonce
        assertNull(registry().claim(DeviceIdle, nonce))
        assertEquals(listOf(Charging, DeviceIdle), scheduler.attempts)
    }

    @Test fun `reported schedule success without a full pair does not arm`() {
        scheduler.onRegister = { trigger, _ ->
            if (trigger == DeviceIdle) scheduler.jobs.remove(Charging)
            true
        }
        assertNull(offeredArm(registry()))
        assertTrue(scheduler.jobs.isEmpty())
    }

    @Test fun `parallel callbacks through distinct instances claim once and recovery never redrains`() {
        val nonce = registry().arm()
        val ready = CountDownLatch(2)
        val go = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val claims = listOf(Charging, DeviceIdle).map { trigger ->
                pool.submit<MeetingDeferredTickets.Ticket?> {
                    ready.countDown()
                    check(go.await(5, TimeUnit.SECONDS))
                    registry().claim(trigger, nonce)
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            assertEquals(1, claims.count { it.get(5, TimeUnit.SECONDS) != null })
        } finally {
            pool.shutdownNow()
        }
        assertEquals(nonce, registry().currentTicket()?.nonce)
        assertNull(registry().claim(Charging, nonce))
        assertNull(registry().claim(DeviceIdle, nonce))
        assertNull(offeredArm(registry()))
        assertTrue(registry().revoke(nonce))
    }

    @Test fun `cannot replace active ticket and old nonce cannot claim or revoke replacement`() {
        val registry = registry()
        val first = registry.arm()
        assertNull(offeredArm(registry))
        assertEquals(listOf(Charging, DeviceIdle), scheduler.attempts)
        assertTrue(registry.revoke(first))
        val second = registry.arm()
        assertNotEquals(first, second)
        assertFalse(registry.revoke(first))
        assertNull(registry.claim(Charging, first))
        assertEquals(second, registry.claim(DeviceIdle, second)?.nonce)
    }

    @Test fun `durable revoke survives failed cancellation but does not report success`() {
        val nonce = registry().arm()
        scheduler.onCancel = { trigger, cancelled ->
            assertNull(registry().claim(trigger, cancelled))
            throw SecurityException("synthetic")
        }
        assertFalse(registry().revoke(nonce))
        assertEquals(2, scheduler.jobs.size)
        assertNull(registry().claim(Charging, nonce))
        assertNull(registry().claim(DeviceIdle, nonce))
        // A new offer cannot overwrite jobs left in the scheduler by a failed cancellation.
        assertNull(offeredArm(registry()))
        assertEquals(setOf(nonce), scheduler.jobs.values.toSet())
    }

    @Test fun `unwritable or torn state refuses revoke without cancellation or admission`() {
        val registry = registry()
        val nonce = registry.arm()
        assertTrue(tmp.root.stage().mkdir())
        assertFalse(registry.revoke(nonce))
        assertTrue(scheduler.cancels.isEmpty())
        assertNull(registry().claim(DeviceIdle, nonce))
        assertNull(offeredArm(registry()))
    }

    @Test fun `failed claim write returns no authority and a torn promotion stays blocked`() {
        val nonce = registry().arm()
        scheduler.onRegistered = { _, _ -> if (!tmp.root.stage().exists()) assertTrue(tmp.root.stage().mkdir()) }
        assertNull(registry().claim(Charging, nonce))
        scheduler.onRegistered = { _, _ -> }
        assertNull(registry().claim(DeviceIdle, nonce))
        assertTrue(tmp.root.stage().delete()) // Even if the obstruction vanishes in this process.
        assertNull(registry().claim(DeviceIdle, nonce))
        assertTrue(registry().revoke(nonce))
    }

    @Test fun `expiry is terminal even if both jobs remain and never schedules again`() {
        val nonce = registry().arm()
        now = expiry
        assertNull(registry().claim(Charging, nonce))
        assertNull(offeredArm(registry()))
        assertNull(registry().currentTicket())
        assertTrue(scheduler.jobs.isEmpty())
        assertEquals(listOf(Charging, DeviceIdle), scheduler.attempts)
    }

    @Test fun `unknown version phase torn corrupt oversized and trailing records fail closed`() {
        val ticket = registry().arm()
        val file = tmp.root.record()
        val armed = file.readBytes()
        val payload = armed.copyOf(armed.size - 32)
        val foreignRecords = listOf(
            sealed(payload.copyOf().apply { this[4] = 42 }),
            sealed(payload.copyOf().apply { this[5] = 42 }),
            armed.copyOf(armed.size - 1),
            armed.copyOf().apply { this[10] = (this[10].toInt() xor 1).toByte() },
            ByteArray(2_049),
            sealed(payload + 0.toByte()),
        )
        for (broken in foreignRecords) {
            file.writeBytes(broken)
            assertNull(registry().claim(Charging, ticket))
            assertNull(offeredArm(registry()))
            assertFalse(registry().revoke(ticket))
            assertContentEquals(broken, file.readBytes())
        }
        assertEquals(listOf(Charging, DeviceIdle), scheduler.attempts)
        assertTrue(scheduler.cancels.isEmpty())
    }

    @Test fun `recovered registering ticket cannot be promoted by a delivery`() {
        val nonce = registry().arm()
        val file = tmp.root.record()
        val armed = file.readBytes()
        file.writeBytes(sealed(armed.copyOf(armed.size - 32).apply { this[5] = 1 }))
        assertNull(offeredArm(registry()))
        assertNull(registry().claim(Charging, nonce))
        assertNull(registry().claim(DeviceIdle, nonce))
        assertEquals(listOf(Charging, DeviceIdle), scheduler.attempts)
    }

    @Test fun `reconciliation retires cold registering armed and claimed even when elapsed clock reset`() {
        for (phase in 1..3) for (reboot in listOf(false, true)) {
            val root = tmp.newFolder()
            scheduler.reset()
            now = 20
            val nonce = registry(root).arm()
            val file = root.record()
            val payload = file.readBytes().let { it.copyOf(it.size - 32) }
            file.writeBytes(sealed(payload.apply { this[5] = phase.toByte() }))
            if (reboot) {
                now = 1 // Unexpired by the old elapsed deadline; non-persisted jobs are gone.
                scheduler.jobs.clear()
            } else scheduler.jobs[DeviceIdle] = UNRELATED
            scheduler.onCancel = { _, exact ->
                assertEquals(nonce, exact)
                assertEquals(4, file.readBytes()[5].toInt()) // Durable Terminal before either cancel.
                assertFalse(root.stage().exists())
            }
            val cold = registry(root)
            assertEquals(Reconciliation.Retired, cold.reconcile { null })
            assertEquals(if (reboot) emptyMap() else mapOf(DeviceIdle to UNRELATED), scheduler.jobs)
            assertNull(cold.claim(Charging, nonce))
            assertEquals(listOf(Charging, DeviceIdle), scheduler.attempts)
            assertEquals(listOf(Charging, DeviceIdle), scheduler.cancels)
        }
    }

    @Test fun `reconciliation does not cancel or rewrite ambiguous metadata or failed durable retirement`() {
        for (failure in listOf("version", "digest", "marker", "stage", "sync")) {
            val root = tmp.newFolder()
            scheduler.reset()
            sync = {}
            val nonce = registry(root).arm()
            val file = root.record()
            val bytes = file.readBytes()
            when (failure) {
                "version" -> file.writeBytes(sealed(bytes.copyOf(bytes.size - 32).apply { this[4] = 42 }))
                "digest" -> file.writeBytes(bytes.copyOf(bytes.size - 1))
                "marker" -> root.stage().createNewFile()
                "stage" -> root.resolve("meeting-deferred-ticket.v1.swap").createNewFile()
                "sync" -> {
                    var count = 0
                    sync = { if (++count == 2) throw IOException("synthetic promotion sync failure") }
                }
            }
            val before = file.readBytes()
            val cold = registry(root)
            repeat(2) {
                assertEquals(Reconciliation.DurableRetirementUnconfirmed, cold.reconcile { null })
                assertNull(cold.claim(Charging, nonce))
                assertTrue(scheduler.cancels.isEmpty())
                assertEquals(setOf(nonce), scheduler.jobs.values.toSet())
            }
            if (failure == "sync") {
                assertTrue(root.stage().exists())
                assertEquals(4, file.readBytes()[5].toInt()) // Visible but not trusted.
            } else assertContentEquals(before, file.readBytes())
        }
    }

    @Test fun `cold partial cancellation leaves an explicit unknown registration blocker after terminal or restart`() {
        val nonce = registry().arm()
        scheduler.onCancel = { trigger, exact ->
            assertEquals(nonce, exact)
            if (trigger == DeviceIdle) throw SecurityException("synthetic cancel failure")
        }
        val cold = registry()
        assertEquals(Reconciliation.CancellationUnconfirmed, cold.reconcile { null })
        assertNull(cold.currentTicket())
        assertEquals(mapOf(DeviceIdle to nonce), scheduler.jobs)
        assertEquals(Reconciliation.UnknownRegistration, cold.reconcile { null })
        assertEquals(Reconciliation.UnknownRegistration, registry().reconcile { null })
        assertEquals(listOf(Charging, DeviceIdle), scheduler.cancels)
        assertEquals(listOf(Charging, DeviceIdle), scheduler.attempts)
        scheduler.jobs.clear() // Android expiry or reboot; not cancellation without a known nonce.
        assertEquals(Reconciliation.NothingToRetire, cold.reconcile { null })
    }

    private fun offeredArm(registry: MeetingDeferredTickets): UUID? = assertNotNull(offer()).let { registry.armConfirmed(it, it) }
    private fun sealed(payload: ByteArray) = payload + MessageDigest.getInstance("SHA-256").digest(payload)
    private fun chunk(offset: Long) = MeetingDeferredChunk("pending-${offset.toString().padStart(14, '0')}-1.wav", 3_244, "a".repeat(64))

    private companion object {
        val UNRELATED = UUID.fromString("abcdef00-0000-4000-a000-000000000000")
    }

    private class FakeScheduler : MeetingDeferredRegistration {
        val jobs = mutableMapOf<MeetingDeferredTrigger, UUID>()
        val attempts = mutableListOf<MeetingDeferredTrigger>()
        val cancels = mutableListOf<MeetingDeferredTrigger>()
        var onRegister: (MeetingDeferredTrigger, UUID) -> Boolean = { _, _ -> true }
        var onCancel: (MeetingDeferredTrigger, UUID) -> Unit = { _, _ -> }
        var onRegistered: (MeetingDeferredTrigger, UUID) -> Unit = { _, _ -> }

        override fun register(trigger: MeetingDeferredTrigger, nonce: UUID): Boolean {
            attempts += trigger
            if (trigger in jobs || !onRegister(trigger, nonce)) return false
            jobs[trigger] = nonce
            return true
        }

        override fun isRegistered(trigger: MeetingDeferredTrigger, nonce: UUID): Boolean {
            onRegistered(trigger, nonce)
            return jobs[trigger] == nonce
        }

        override fun isSlotOccupied(trigger: MeetingDeferredTrigger) = trigger in jobs

        override fun cancel(trigger: MeetingDeferredTrigger, nonce: UUID) {
            cancels += trigger
            onCancel(trigger, nonce)
            jobs.remove(trigger, nonce)
        }

        fun reset() { jobs.clear(); attempts.clear(); cancels.clear() }
    }
}
