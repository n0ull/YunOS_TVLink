package app.tvlink.dongle

import app.tvlink.dongle.Provisioning.Admission
import app.tvlink.dongle.Provisioning.Field
import app.tvlink.dongle.Provisioning.Status
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProvisioningTest {
    @Test
    fun subscribesBeforeWritingAndAcceptsAnEarlyResultOnlyAfterTheFinalAcknowledgement() {
        val fixture = Fixture()
        assertEquals(Admission.ACCEPTED, fixture.pair(password = "abcdefghijklmnopqrs"))
        val link = fixture.links.single()
        link.events.connected()
        assertEquals(1, link.discoveries)
        link.events.servicesReady(true)
        assertEquals(1, link.subscriptions)
        assertTrue(link.writes.isEmpty())
        link.events.result(true)
        assertEquals(Status.CONNECTING, fixture.status.last())

        link.events.notificationsReady(true)
        assertEquals(listOf(Field.PASSWORD to "abcdefghijklmnopqr"), link.writes)
        link.events.written(Field.SSID, true)
        assertEquals(1, link.writes.size)
        link.acknowledge(Field.PASSWORD, Field.PASSWORD to "s")
        link.acknowledge(Field.PASSWORD, Field.SSID to "test network")
        link.acknowledge(Field.SSID, Field.SECURITY to "2;0")

        link.events.result(true)
        assertEquals(Status.WRITING, fixture.status.last())
        link.events.written(Field.SECURITY, true)
        assertEquals(Status.SUCCEEDED, fixture.status.last())
        assertEquals(1, link.closes)
        assertFalse(fixture.provisioning.isBusy)
        assertTrue(fixture.clock.isIdle)
    }

    @Test
    fun preWriteReconnectHasItsOwnCallbacksAndStopsAfterTheRetryBudget() {
        val fixture = Fixture()
        fixture.pair()
        val old = fixture.links.single()
        old.events.disconnected()
        assertEquals(1, old.closes)
        assertEquals(2, fixture.links.size)
        old.readyToWrite()
        old.events.disconnected()
        assertEquals(2, fixture.links.size)
        assertTrue(old.writes.isEmpty())

        repeat(3) {
            fixture.links
                .last()
                .events
                .disconnected()
        }
        assertEquals(4, fixture.links.size)
        assertTrue(fixture.links.all { it.closes == 1 })
        assertEquals(Status.FAILED, fixture.status.last())
        assertTrue(fixture.clock.isIdle)
    }

    @Test
    fun dropOrWriteFailureAfterSubmissionDoesNotContinueTheCredentialsOnAnotherLink() {
        val fixture = Fixture()
        fixture.pair()
        val old = fixture.links.single()
        old.readyToWrite()
        old.events.disconnected()
        assertEquals(Status.UNCONFIRMED, fixture.status.last())
        assertEquals(1, fixture.links.size)
        assertEquals(1, old.closes)

        assertEquals(Admission.ACCEPTED, fixture.pair())
        val current = fixture.links.last()
        current.readyToWrite()
        old.events.written(Field.PASSWORD, true)
        old.events.result(true)
        assertEquals(1, current.writes.size)
        current.events.written(Field.PASSWORD, false)
        assertEquals(Status.UNCONFIRMED, fixture.status.last())
        assertEquals(2, fixture.links.size)
        assertEquals(1, current.closes)
        assertTrue(fixture.clock.isIdle)
    }

    @Test
    fun rejectsOversizedCredentialsAndAnOverlappingPairingBeforeOpeningAnotherLink() {
        val fixture = Fixture()
        assertEquals(Admission.INVALID_INPUT, fixture.pair(password = "中".repeat(2_000)))
        assertTrue(fixture.links.isEmpty())
        assertEquals(Admission.ACCEPTED, fixture.pair())
        assertEquals(Admission.BUSY, fixture.pair())
        val link = fixture.links.single()
        link.events.connected()
        link.events.servicesReady(true)
        link.events.notificationsReady(false)
        assertTrue(link.writes.isEmpty())
        assertEquals(Status.FAILED, fixture.status.last())
        assertEquals(1, link.closes)
    }

    @Test
    fun writeAndResultTimeoutsCloseTheLinkAndReportUnconfirmed() {
        val fixture = Fixture()
        fixture.pair()
        val writing = fixture.links.single()
        writing.readyToWrite()
        fixture.clock.advanceBy(5_000)
        assertEquals(Status.UNCONFIRMED, fixture.status.last())
        assertEquals(1, writing.closes)

        fixture.pair(password = "")
        val waiting = fixture.links.last()
        waiting.readyToWrite()
        assertEquals(Field.PASSWORD to "", waiting.writes.single())
        waiting.events.written(Field.PASSWORD, true)
        waiting.events.written(Field.SSID, true)
        waiting.events.written(Field.SECURITY, true)
        assertEquals(Status.WAITING_FOR_DEVICE, fixture.status.last())
        fixture.clock.advanceBy(15_000)
        waiting.events.result(true)
        assertEquals(Status.UNCONFIRMED, fixture.status.last())
        assertEquals(1, waiting.closes)
        assertTrue(fixture.clock.isIdle)
    }

    @Test
    fun closingCancelsThePendingLinkAndIgnoresResultsAlreadyInDelivery() {
        val fixture = Fixture()
        fixture.pair()
        val link = fixture.links.single()
        link.readyToWrite()
        fixture.provisioning.close()
        link.events.written(Field.PASSWORD, true)
        link.events.disconnected()
        link.events.result(true)
        fixture.clock.advanceBy(120_000)
        assertEquals(listOf(Status.CONNECTING, Status.WRITING), fixture.status)
        assertEquals(1, link.writes.size)
        assertEquals(1, link.closes)
        assertEquals(Admission.CLOSED, fixture.pair())
        assertTrue(fixture.clock.isIdle)
    }

    @Test
    fun revokedPageStopsCredentialWritesBeforeTheNativeOwnerIsDisposed() {
        val fixture = Fixture()
        fixture.pair()
        val subscribed = fixture.links.single()
        subscribed.events.connected()
        subscribed.events.servicesReady(true)
        fixture.isAllowed = false
        subscribed.events.notificationsReady(true)
        assertTrue(subscribed.writes.isEmpty())
        assertEquals(1, subscribed.closes)

        fixture.isAllowed = true
        fixture.pair()
        val writing = fixture.links.last()
        writing.readyToWrite()
        fixture.isAllowed = false
        writing.events.written(Field.PASSWORD, true)
        assertEquals(1, writing.writes.size)
        assertEquals(1, writing.closes)
        assertEquals(Admission.CLOSED, fixture.pair())
    }

    @Test
    fun failureToReleaseTheGattClientSealsThePairingOwner() {
        val fixture = Fixture()
        fixture.pair()
        val link = fixture.links.single()
        link.isCloseFailing = true
        link.events.disconnected()
        assertEquals(Status.CLEANUP_FAILED, fixture.status.last())
        assertEquals(Admission.CLOSED, fixture.pair())
        assertEquals(1, fixture.links.size)
        assertTrue(fixture.clock.isIdle)
    }

    private class Fixture {
        val clock = ManualClock()
        val status = mutableListOf<Status>()
        val links = mutableListOf<FakeLink>()
        var isAllowed = true
        val provisioning = Provisioning(clock::schedule, { status.add(it) }, { isAllowed })

        fun pair(password: String = "test password"): Admission =
            provisioning.pair("test network", password) { events -> FakeLink(events).also(links::add) }
    }

    private class FakeLink(
        val events: Provisioning.Events,
    ) : Provisioning.Link {
        var discoveries = 0
        var subscriptions = 0
        var closes = 0
        var isCloseFailing = false
        val writes = mutableListOf<Pair<Field, String>>()

        fun readyToWrite() {
            events.connected()
            events.servicesReady(true)
            events.notificationsReady(true)
        }

        fun acknowledge(
            field: Field,
            nextWrite: Pair<Field, String>,
        ) {
            events.written(field, true)
            assertEquals(nextWrite, writes.last())
        }

        override fun discoverServices(): Boolean {
            discoveries++
            return true
        }

        override fun enableResultNotifications(): Boolean {
            subscriptions++
            return true
        }

        override fun write(
            field: Field,
            bytes: ByteArray,
        ): Boolean {
            writes.add(field to bytes.toString(Charsets.UTF_8))
            return true
        }

        override fun close() {
            closes++
            check(!isCloseFailing)
        }
    }

    private class ManualClock {
        private data class Task(
            val time: Long,
            val action: () -> Unit,
        )

        private var time = 0L
        private val pending = mutableListOf<Task>()
        val isIdle get() = pending.isEmpty()

        fun schedule(
            delay: Long,
            action: () -> Unit,
        ): AutoCloseable {
            val task = Task(time + delay, action)
            pending.add(task)
            return AutoCloseable { pending.remove(task) }
        }

        fun advanceBy(milliseconds: Long) {
            val destination = time + milliseconds
            while (true) {
                val task = pending.minByOrNull { it.time }?.takeIf { it.time <= destination } ?: break
                time = task.time
                pending.remove(task)
                task.action()
            }
            time = destination
        }
    }
}
