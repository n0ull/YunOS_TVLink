package app.tvlink.dongle

/** One serial owner. The adapter queues events and timers so they cannot reenter a Link call. */
class Provisioning(
    private val schedule: (delayMillis: Long, action: () -> Unit) -> AutoCloseable,
    private val show: (Status) -> Unit,
    private val permitsWork: () -> Boolean = { true },
) : AutoCloseable {
    enum class Field { PASSWORD, SSID, SECURITY }

    enum class Status {
        CONNECTING,
        WRITING,
        WAITING_FOR_DEVICE,
        SUCCEEDED,
        FAILED,
        REJECTED,
        UNCONFIRMED,
        CLEANUP_FAILED,
    }

    enum class Admission { ACCEPTED, BUSY, INVALID_INPUT, CLOSED }

    interface Link : AutoCloseable {
        fun discoverServices(): Boolean

        fun enableResultNotifications(): Boolean

        fun write(
            field: Field,
            bytes: ByteArray,
        ): Boolean
    }

    interface Events {
        fun connected()

        fun servicesReady(isSuccessful: Boolean)

        fun notificationsReady(isSuccessful: Boolean)

        fun written(
            field: Field,
            isSuccessful: Boolean,
        )

        fun result(isSuccessful: Boolean)

        fun disconnected()
    }

    private enum class Step(
        val timeout: Long,
    ) {
        CONNECT(10_000),
        DISCOVER(10_000),
        SUBSCRIBE(5_000),
        WRITE(5_000),
        RESULT(15_000),
    }

    private class Fragment(
        val field: Field,
        val bytes: ByteArray,
    )

    private class Pairing(
        val fragments: ArrayDeque<Fragment>,
        val connect: (Events) -> Link?,
    ) {
        var attempt: Attempt? = null
        var deadline: AutoCloseable? = null
        var retries = 0
        var hasSubmitted = false
    }

    private var current: Pairing? = null
    private var isClosed = false
    val isBusy get() = current != null

    fun pair(
        ssid: String,
        password: String,
        security: Int = 2,
        hotelMode: Int = 0,
        connect: (Events) -> Link?,
    ): Admission {
        if (isClosed || !permitsWork()) return Admission.CLOSED
        if (isBusy) return Admission.BUSY
        val fragments = encode(ssid, password, security, hotelMode) ?: return Admission.INVALID_INPUT
        val pairing = Pairing(fragments, connect)
        current = pairing
        pairing.deadline = schedule(OPERATION_TIMEOUT) { finish(pairing, missingResult(pairing)) }
        startAttempt(pairing)
        return Admission.ACCEPTED
    }

    private fun encode(
        ssid: String,
        password: String,
        security: Int,
        hotelMode: Int,
    ): ArrayDeque<Fragment>? {
        if (ssid.isBlank() || ssid.length > MAX_CREDENTIAL_BYTES || password.length > MAX_CREDENTIAL_BYTES) return null
        if (security !in 0..3 || hotelMode !in 0..1) return null
        val ssidBytes = ssid.toByteArray(Charsets.UTF_8)
        val passwordBytes = password.toByteArray(Charsets.UTF_8)
        val securityBytes = "$security;$hotelMode".toByteArray(Charsets.UTF_8)
        if (ssidBytes.size + passwordBytes.size + securityBytes.size > MAX_CREDENTIAL_BYTES) return null
        return ArrayDeque<Fragment>().apply {
            addFragments(Field.PASSWORD, passwordBytes)
            addFragments(Field.SSID, ssidBytes)
            addFragments(Field.SECURITY, securityBytes)
        }
    }

    private fun ArrayDeque<Fragment>.addFragments(
        field: Field,
        bytes: ByteArray,
    ) {
        if (bytes.isEmpty()) add(Fragment(field, bytes))
        for (offset in bytes.indices step CHUNK_BYTES) {
            val end = minOf(offset + CHUNK_BYTES, bytes.size)
            add(Fragment(field, bytes.copyOfRange(offset, end)))
        }
    }

    private fun startAttempt(pairing: Pairing) {
        if (!mayProceed(pairing)) return
        val attempt = Attempt(pairing)
        pairing.attempt = attempt
        show(Status.CONNECTING)
        if (pairing.attempt === attempt) attempt.open()
    }

    private fun dropped(pairing: Pairing) {
        if (pairing.hasSubmitted || pairing.retries == MAX_RETRIES) {
            finish(pairing, missingResult(pairing))
            return
        }
        if (!retire(pairing)) {
            isClosed = true
            finish(pairing, Status.CLEANUP_FAILED)
            return
        }
        pairing.retries++
        startAttempt(pairing)
    }

    private fun missingResult(pairing: Pairing): Status =
        if (pairing.hasSubmitted) Status.UNCONFIRMED else Status.FAILED

    private fun mayProceed(pairing: Pairing): Boolean {
        if (current !== pairing) return false
        if (permitsWork()) return true
        finish(pairing, null)
        return false
    }

    private fun finish(
        pairing: Pairing,
        status: Status?,
    ) {
        if (current !== pairing) return
        current = null
        pairing.deadline?.close()
        pairing.deadline = null
        pairing.fragments.clear()
        if (!retire(pairing)) {
            isClosed = true
            show(Status.CLEANUP_FAILED)
        } else if (status != null) {
            show(status)
        }
    }

    private fun retire(pairing: Pairing): Boolean {
        val attempt = pairing.attempt ?: return true
        pairing.attempt = null
        return attempt.release()
    }

    override fun close() {
        isClosed = true
        current?.let { finish(it, null) }
    }

    private inner class Attempt(
        private val pairing: Pairing,
    ) : Events {
        private var link: Link? = null
        private var step = Step.CONNECT
        private var timer: AutoCloseable? = null
        private var progress = 0
        private var earlyResult: Status? = null

        fun open() {
            if (!mayProceed(pairing)) return
            waitFor(Step.CONNECT)
            link = pairing.connect(this)
            if (link == null) finish(pairing, Status.FAILED)
        }

        override fun connected() {
            if (!isWaitingFor(Step.CONNECT) || !mayProceed(pairing)) return
            waitFor(Step.DISCOVER)
            if (link?.discoverServices() != true) finish(pairing, Status.FAILED)
        }

        override fun servicesReady(isSuccessful: Boolean) {
            if (!isWaitingFor(Step.DISCOVER) || !mayProceed(pairing)) return
            if (!isSuccessful) {
                finish(pairing, Status.FAILED)
                return
            }
            waitFor(Step.SUBSCRIBE)
            if (link?.enableResultNotifications() != true) finish(pairing, Status.FAILED)
        }

        override fun notificationsReady(isSuccessful: Boolean) {
            if (!isWaitingFor(Step.SUBSCRIBE) || !mayProceed(pairing)) return
            if (!isSuccessful) {
                finish(pairing, Status.FAILED)
                return
            }
            show(Status.WRITING)
            if (pairing.attempt === this) writeNext()
        }

        override fun written(
            field: Field,
            isSuccessful: Boolean,
        ) {
            if (!isWaitingFor(Step.WRITE) || pairing.fragments.firstOrNull()?.field != field) return
            if (!mayProceed(pairing)) return
            if (!isSuccessful) {
                finish(pairing, Status.UNCONFIRMED)
                return
            }
            pairing.fragments.removeFirst()
            if (pairing.fragments.isNotEmpty()) {
                writeNext()
                return
            }
            waitFor(Step.RESULT)
            val received = earlyResult
            if (received == null) show(Status.WAITING_FOR_DEVICE) else finish(pairing, received)
        }

        override fun result(isSuccessful: Boolean) {
            if (pairing.attempt !== this || !mayProceed(pairing)) return
            val status = if (isSuccessful) Status.SUCCEEDED else Status.REJECTED
            if (isWaitingFor(Step.RESULT)) {
                finish(pairing, status)
            } else if (isWaitingFor(Step.WRITE) && pairing.fragments.size == 1 && earlyResult == null) {
                earlyResult = status
            }
        }

        override fun disconnected() {
            if (pairing.attempt === this) dropped(pairing)
        }

        private fun writeNext() {
            if (!mayProceed(pairing)) return
            val fragment = pairing.fragments.first()
            waitFor(Step.WRITE)
            if (link?.write(fragment.field, fragment.bytes) == true) {
                pairing.hasSubmitted = true
            } else {
                finish(pairing, missingResult(pairing))
            }
        }

        private fun isWaitingFor(expected: Step) = pairing.attempt === this && step == expected

        private fun waitFor(next: Step) {
            timer?.close()
            step = next
            val revision = ++progress
            timer =
                schedule(next.timeout) {
                    if (!isWaitingFor(next) || progress != revision) return@schedule
                    if (next == Step.CONNECT ||
                        next == Step.DISCOVER
                    ) {
                        dropped(pairing)
                    } else {
                        finish(pairing, missingResult(pairing))
                    }
                }
        }

        fun release(): Boolean {
            timer?.close()
            timer = null
            val closing = link
            link = null
            return runCatching { closing?.close() }.isSuccess
        }
    }

    private companion object {
        const val CHUNK_BYTES = 18
        const val MAX_CREDENTIAL_BYTES = 4_096
        const val MAX_RETRIES = 3
        const val OPERATION_TIMEOUT = 120_000L
    }
}
