package app.tvlink.screenshot

import app.tvlink.connection.SelectedTarget
import java.io.InputStream

sealed interface ScreenshotAction {
    data class Capture(
        val expectedSelectionId: Long,
    ) : ScreenshotAction

    data class Burst(
        val expectedSelectionId: Long,
    ) : ScreenshotAction

    data class Save(
        val image: ImageRef,
    ) : ScreenshotAction

    data class Cancel(
        val operationId: Long,
    ) : ScreenshotAction
}

enum class CaptureEndReason {
    ALL_FRAMES_SETTLED,
    DEADLINE_EXCEEDED,
    CANCELLED,
    TARGET_CHANGED,
    CONNECTION_ENDED,
    CLOSED,
}

data class CaptureFrameSummary(
    val received: Int,
    val notWritten: Int,
    val imageUnavailable: Int,
    val unconfirmed: Int,
) {
    val planned: Int get() = received + notWritten + imageUnavailable + unconfirmed
}

sealed interface CaptureProgress {
    data object Idle : CaptureProgress

    data class Running(
        val operationId: Long,
        val source: SelectedTarget,
        val planned: Int,
        val received: Int,
    ) : CaptureProgress

    data class Finished(
        val operationId: Long,
        val source: SelectedTarget,
        val summary: CaptureFrameSummary,
        val reason: CaptureEndReason,
    ) : CaptureProgress
}

open class ImageRef protected constructor() {
    final override fun equals(other: Any?): Boolean = this === other

    final override fun hashCode(): Int = System.identityHashCode(this)
}

data class ScreenshotImage(
    val ref: ImageRef,
    val source: SelectedTarget,
)

sealed interface ImageSaveResult {
    data class Saved(
        val message: String,
    ) : ImageSaveResult

    data class Failed(
        val reason: String,
    ) : ImageSaveResult

    data object Unconfirmed : ImageSaveResult
}

sealed interface SaveProgress {
    data object Idle : SaveProgress

    data class Running(
        val operationId: Long,
        val image: ImageRef,
    ) : SaveProgress

    data class Finished(
        val operationId: Long,
        val result: ImageSaveResult,
    ) : SaveProgress
}

enum class CaptureAvailability { NO_CONNECTION, UNSUPPORTED, UNKNOWN, AVAILABLE }

enum class CaptureRejection {
    CLOSED,
    BUSY,
    UNAVAILABLE,
    UNSUPPORTED,
    TARGET_CHANGED,
    IMAGE_BUDGET_EXCEEDED,
    REQUEST_IDS_EXHAUSTED,
    RETIRING,
    SAVE_BUSY,
    IMAGE_EXPIRED_OR_BUSY,
}

data class ScreenshotView(
    val availability: CaptureAvailability = CaptureAvailability.NO_CONNECTION,
    val capture: CaptureProgress = CaptureProgress.Idle,
    val latest: ScreenshotImage? = null,
    val save: SaveProgress = SaveProgress.Idle,
    val lastRejection: CaptureRejection? = null,
)

interface ImageRead : AutoCloseable {
    val size: Int

    fun openStream(): InputStream
}

interface ScreenshotImages {
    fun isDecodable(bytes: ByteArray): Boolean

    suspend fun save(image: ImageRead): ImageSaveResult
}

sealed interface ImageReadAdmission {
    data class Acquired(
        val read: ImageRead,
    ) : ImageReadAdmission

    data object Expired : ImageReadAdmission

    data object Busy : ImageReadAdmission

    data object Closed : ImageReadAdmission
}
