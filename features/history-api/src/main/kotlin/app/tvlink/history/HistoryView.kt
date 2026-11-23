package app.tvlink.history

import app.tvlink.device.DeviceTarget

enum class HistoryLoadFailure { UNSUPPORTED, CORRUPT, FAILED, TIMEOUT }

enum class HistoryStatus { IDLE, LOADING, LOAD_FAILED, SAVING, SAVED, FAILED, UNCONFIRMED }

data class HistoryView(
    val target: DeviceTarget? = null,
    val status: HistoryStatus = HistoryStatus.IDLE,
    val loadFailure: HistoryLoadFailure? = null,
)
