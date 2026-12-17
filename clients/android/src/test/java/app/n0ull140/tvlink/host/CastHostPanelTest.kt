package app.n0ull140.tvlink.host

import app.tvlink.app.CastView
import app.tvlink.app.MediaKind
import kotlin.test.Test
import kotlin.test.assertEquals

class CastHostPanelTest {
    @Test
    fun onlyTimedMediaGetsPlaybackControls() {
        assertEquals(CastPanel.IMAGE, castPanel(CastView(kind = MediaKind.IMAGE)))
        assertEquals(CastPanel.PLAYBACK, castPanel(CastView(kind = MediaKind.VIDEO)))
        assertEquals(CastPanel.PLAYBACK, castPanel(CastView(kind = MediaKind.AUDIO)))
    }

    @Test
    fun completedMediaReturnsToPickerEvenWithTheLastTitle() {
        assertEquals(CastPanel.PICK, castPanel(CastView(title = "clip.mp4", playState = "completed")))
    }

    @Test
    fun replacementAndUnconfirmedMediaHideTheOldControls() {
        val current = CastView(kind = MediaKind.VIDEO, title = "clip.mp4")
        assertEquals(CastPanel.PREPARING, castPanel(current.copy(preparing = true)))
        assertEquals(CastPanel.UNCONFIRMED, castPanel(current.copy(mediaUnconfirmed = true)))
    }
}
