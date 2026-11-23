package app.tvlink.cast

enum class CastPlayState {
    PREPARED,
    PLAYING,
    PAUSED,
    LOADING,
    STOPPED,
    COMPLETED,
    ERROR,
    OCCUPIED,
    UNKNOWN,
}

data class CastServerInfo(
    val features: String = "",
    val protocolVers: String = "",
    val serverVers: String = "",
    val serverCode: String = "",
    val displayName: String = "",
)

/** 投屏播放快照（最近一次轮询/事件 + 本地乐观更新）。 */
data class CastStatus(
    val title: String = "",
    val playState: CastPlayState = CastPlayState.UNKNOWN,
    val duration: Long = 0L,
    val position: Long = 0L,
    val volume: Int = 0,
    val rate: Int = 1,
)

/** 投屏 UI 状态（密封层级）：Unavailable=控制通道未建立；Ready=通道就绪，status 为最新快照。 */
sealed interface CastUiState {
    data object Unavailable : CastUiState

    data class Ready(
        val status: CastStatus = CastStatus(),
    ) : CastUiState
}

data class CastState(
    val ui: CastUiState = CastUiState.Unavailable,
    val mediaServerUrl: String = "",
    val serverInfo: CastServerInfo? = null,
) {
    val isStoppable: Boolean get() = ui is CastUiState.Ready || mediaServerUrl.isNotEmpty()
}
