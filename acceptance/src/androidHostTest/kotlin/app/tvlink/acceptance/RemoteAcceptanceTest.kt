// Sentence-style test names mirror the spec case titles (S1, S12, ...).
@file:Suppress("FunctionNaming")

package app.tvlink.acceptance

import app.tvlink.app.Channel
import app.tvlink.app.ChannelPhase
import app.tvlink.app.GamepadAxes
import app.tvlink.app.RemoteKey
import app.tvlink.app.RemoteMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * S7 遥控按键与长按 / S8 触控板与手柄 / S9 文本指令。
 */
class RemoteAcceptanceTest {
    private val asrModule = "com.yunos.tv.asr:etao"

    // ------------------------------------------------------------------ S7

    @Test
    fun `S7 magic requires two matching packages and a live IB session`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env) { modules += asrModule } as FakeHost
                awaitConditionWithoutAdvancingTime {
                    host.packageQueries.size >= 2 &&
                        app.state.value.remote.textCommandAvailable
                }
                val panel = host.packageQueries.single { it.name == "com.yunos.tv.mpanel" }
                val voice = host.packageQueries.single { it.name == "com.yunos.tv.alitvasr" }
                host.sendPackageReply(voice, true)
                host.sendPackageReply(voice, true, name = panel.name)
                // The module event follows both replies on the same socket.
                host.announceModule(asrModule, false)
                awaitConditionWithoutAdvancingTime { !app.state.value.remote.textCommandAvailable }
                assertFalse(app.state.value.remote.magicAvailable)
                host.sendPackageReply(panel, true)
                awaitConditionWithoutAdvancingTime { app.state.value.remote.magicAvailable }
                app.keyDown(RemoteKey.MAGIC)
                app.keyUp(RemoteKey.MAGIC)
                awaitConditionWithoutAdvancingTime { host.received.filterIsInstance<TvMessage.Key>().size == 2 }
                assertEquals(
                    listOf(TvMessage.Key(Channel.IB, 193, true), TvMessage.Key(Channel.IB, 193, false)),
                    host.received.filterIsInstance<TvMessage.Key>(),
                )
                host.dropConnection(Channel.IB)
                awaitConditionWithoutAdvancingTime { app.state.value.ib.phase == ChannelPhase.RETRYING }
                assertFalse(app.state.value.remote.magicAvailable)
                app.retry(Channel.IB, app.state.value.ib.selectionId)
                awaitConditionWithoutAdvancingTime { app.state.value.remote.magicAvailable }
                assertEquals(2, host.packageQueries.size)
            }
        }

    @Test
    fun `S7 IDC reconnect forgets both packages and S9 follows ASR independently`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env) { modules += asrModule } as FakeHost
                awaitConditionWithoutAdvancingTime { host.packageQueries.size == 2 }
                host.packageQueries.forEach { host.sendPackageReply(it, true) }
                awaitConditionWithoutAdvancingTime {
                    app.state.value.remote.magicAvailable &&
                        app.state.value.remote.textCommandAvailable
                }
                host.dropConnection(Channel.IDC)
                awaitConditionWithoutAdvancingTime { app.state.value.idc.phase == ChannelPhase.RETRYING }
                assertFalse(app.state.value.remote.magicAvailable)
                assertFalse(app.state.value.remote.textCommandAvailable)
                app.retry(Channel.IDC, app.state.value.idc.selectionId)
                awaitConditionWithoutAdvancingTime {
                    host.packageQueries.size == 4 &&
                        app.state.value.remote.textCommandAvailable
                }
                assertFalse(app.state.value.remote.magicAvailable)
                for (query in host.packageQueries.takeLast(2)) {
                    host.sendPackageReply(query, existed = query.name == "com.yunos.tv.alitvasr")
                }
                host.announceModule(asrModule, false)
                awaitConditionWithoutAdvancingTime { !app.state.value.remote.textCommandAvailable }
                host.announceModule(asrModule, true)
                awaitConditionWithoutAdvancingTime { app.state.value.remote.textCommandAvailable }
                assertFalse(app.state.value.remote.magicAvailable)
                assertTrue(
                    app.state.value.notices
                        .isEmpty(),
                )
            }
        }

    /** S7 按键：IB 可用时短按发送 down+up。 */
    @Test
    fun `S7 a key uses IB down and up when IB is ready`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env)

                app.keyDown(RemoteKey.UP)
                app.keyUp(RemoteKey.UP)
                awaitConditionWithoutAdvancingTime {
                    host.received.filterIsInstance<TvMessage.Key>().size == 2
                }

                val keys = host.received.filterIsInstance<TvMessage.Key>()
                assertEquals(
                    listOf(
                        TvMessage.Key(Channel.IB, 103, true),
                        TvMessage.Key(Channel.IB, 103, false),
                    ),
                    keys,
                )
            }
        }

    /** S7 按键：没有 IB 且该键有 IDC 码时回退为 IDC click。 */
    @Test
    fun `S7 a key falls back to an IDC click without IB`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false)

                app.keyDown(RemoteKey.UP)
                app.keyUp(RemoteKey.UP)
                awaitConditionWithoutAdvancingTime {
                    host.received.filterIsInstance<TvMessage.Key>().size == 1
                }

                val keys = host.received.filterIsInstance<TvMessage.Key>()
                assertEquals(listOf(TvMessage.Key(Channel.IDC, 19, null)), keys)
            }
        }

    /** S7 按键：IB 版本未知或低于 3.13 时，版本门限键回退 IDC，方向键仍走 IB。 */
    @Test
    fun `S7 version gated keys fall back on an old IB`() =
        runTest {
            withAcceptanceApp { env, app ->
                // The version is scripted into the HELLO answer, so it must be set before connecting.
                val host = connect(app, env) { ibVersion = 312 }

                app.keyDown(RemoteKey.OK)
                app.keyUp(RemoteKey.OK)
                app.keyDown(RemoteKey.UP)
                app.keyUp(RemoteKey.UP)
                awaitConditionWithoutAdvancingTime {
                    val keys = host.received.filterIsInstance<TvMessage.Key>()
                    keys.contains(TvMessage.Key(Channel.IDC, 23, null)) &&
                        keys.contains(TvMessage.Key(Channel.IB, 103, true))
                }
            }
        }

    @Test
    fun `S7 mute sends one IB key pair or one IDC click`() =
        runTest {
            for (ib in listOf(true, false)) {
                withAcceptanceApp { env, app ->
                    val host = connect(app, env, ib = ib)
                    val expected =
                        if (ib) {
                            listOf(TvMessage.Key(Channel.IB, 113, true), TvMessage.Key(Channel.IB, 113, false))
                        } else {
                            listOf(TvMessage.Key(Channel.IDC, 164, null))
                        }

                    app.keyDown(RemoteKey.MUTE)
                    app.keyUp(RemoteKey.MUTE)
                    awaitConditionWithoutAdvancingTime {
                        host.received.filterIsInstance<TvMessage.Key>().size >= expected.size
                    }
                    assertEquals(expected, host.received.filterIsInstance<TvMessage.Key>())
                }
            }
        }

    /** S7 按键：长按只对方向键和音量加减键重复，500ms 后每 100ms 一次。 */
    @Test
    fun `S7 long press repeats directions and volume only`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env)

                app.keyDown(RemoteKey.UP)
                awaitConditionWithoutAdvancingTime {
                    host.received.count { it == TvMessage.Key(Channel.IB, 103, true) } == 1
                }
                advance(499)
                assertEquals(1, host.received.count { it == TvMessage.Key(Channel.IB, 103, true) })
                advance(1)
                awaitConditionWithoutAdvancingTime {
                    host.received.count { it == TvMessage.Key(Channel.IB, 103, true) } == 2
                }
                advance(100)
                awaitConditionWithoutAdvancingTime {
                    host.received.count { it == TvMessage.Key(Channel.IB, 103, true) } == 3
                }
                app.keyUp(RemoteKey.UP)
                awaitConditionWithoutAdvancingTime {
                    host.received.any { it == TvMessage.Key(Channel.IB, 103, false) }
                }
                advance(300)
                assertEquals(3, host.received.count { it == TvMessage.Key(Channel.IB, 103, true) })

                app.keyDown(RemoteKey.VOLUME_UP)
                awaitConditionWithoutAdvancingTime {
                    host.received.count { it == TvMessage.Key(Channel.IB, 115, true) } == 1
                }
                advance(499)
                assertEquals(1, host.received.count { it == TvMessage.Key(Channel.IB, 115, true) })
                advance(1)
                awaitConditionWithoutAdvancingTime {
                    host.received.count { it == TvMessage.Key(Channel.IB, 115, true) } == 2
                }
                app.keyUp(RemoteKey.VOLUME_UP)
                awaitConditionWithoutAdvancingTime {
                    host.received.any { it == TvMessage.Key(Channel.IB, 115, false) }
                }
                advance(300)
                assertEquals(2, host.received.count { it == TvMessage.Key(Channel.IB, 115, true) })

                app.keyDown(RemoteKey.OK)
                awaitConditionWithoutAdvancingTime {
                    host.received.count { it == TvMessage.Key(Channel.IB, 28, true) } == 1
                }
                advance(600)
                assertEquals(1, host.received.count { it == TvMessage.Key(Channel.IB, 28, true) })
                app.keyUp(RemoteKey.OK)
            }
        }

    /** S7 按键：电源键需要二次确认。 */
    @Test
    fun `S7 power requires confirmation`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env)

                app.keyDown(RemoteKey.POWER)
                app.keyUp(RemoteKey.POWER)
                advance(100)
                assertTrue(app.state.value.remote.pendingPowerConfirmation)
                assertTrue(host.received.none { it is TvMessage.Key && it.code == 116 })

                app.confirmPower()
                awaitConditionWithoutAdvancingTime {
                    host.received.any { it == TvMessage.Key(Channel.IB, 116, true) }
                }
            }
        }

    // ------------------------------------------------------------------ S8

    /** S8 触控板：拖动发送相对位移，点击发送鼠标左键。 */
    @Test
    fun `S8 touchpad sends relative moves and a left click`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env)
                app.setRemoteMode(RemoteMode.TOUCHPAD)
                awaitCondition { app.state.value.remote.mode == RemoteMode.TOUCHPAD }

                app.touchpadMove(10, -5, app.state.value.remote.modeEpoch)
                app.touchpadClick(app.state.value.remote.modeEpoch)
                awaitConditionWithoutAdvancingTime {
                    host.received.contains(TvMessage.MouseMove(10, -5)) &&
                        host.received.any { it is TvMessage.Key && it.code == 272 && it.pressed == true } &&
                        host.received.any { it is TvMessage.Key && it.code == 272 && it.pressed == false }
                }
            }
        }

    /** S8 触控板：没有 IB 时鼠标区禁用，方向键仍可用。 */
    @Test
    fun `S8 the touchpad pointer is disabled without IB`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false)

                app.setRemoteMode(RemoteMode.TOUCHPAD)
                advance(10)

                assertEquals(RemoteMode.TOUCHPAD, app.state.value.remote.mode)
                assertFalse(app.state.value.remote.pointerEnabled)
                app.touchpadMove(10, 10, app.state.value.remote.modeEpoch)
                app.keyDown(RemoteKey.UP)
                app.keyUp(RemoteKey.UP)
                awaitConditionWithoutAdvancingTime {
                    host.received.any { it == TvMessage.Key(Channel.IDC, 19, null) }
                }
                assertTrue(host.received.none { it is TvMessage.MouseMove })
            }
        }

    /** S8 手柄需要 IB，否则拒绝并保留原模式。 */
    @Test
    fun `S8 joystick requires IB and preserves the previous mode when unavailable`() =
        runTest {
            withAcceptanceApp { env, app ->
                connect(app, env, ib = false)

                val message = "请先重连遥控通道"
                for (mode in listOf(RemoteMode.KEYPAD, RemoteMode.TOUCHPAD)) {
                    app.setRemoteMode(mode)
                    awaitCondition { app.state.value.remote.mode == mode }
                    app.setRemoteMode(RemoteMode.JOYSTICK)
                    awaitCondition {
                        val notices = app.state.value.notices
                        notices.any { it.text == message }
                    }
                    val snapshot = app.state.value
                    assertEquals(mode, snapshot.remote.mode)
                    app.acknowledgeNotice(snapshot.notices.first { it.text == message }.id)
                }
            }
        }

    @Test
    fun `S8 gamepad releases action and direction independently`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env)
                app.setRemoteMode(RemoteMode.JOYSTICK)
                awaitCondition { app.state.value.remote.mode == RemoteMode.JOYSTICK }

                app.keyDown(RemoteKey.RIGHT)
                app.keyDown(RemoteKey.A)
                app.keyUp(RemoteKey.A)
                awaitConditionWithoutAdvancingTime { host.received.filterIsInstance<TvMessage.Key>().size >= 3 }
                app.keyUp(RemoteKey.RIGHT)
                awaitConditionWithoutAdvancingTime { host.received.filterIsInstance<TvMessage.Key>().size >= 4 }
                assertEquals(
                    listOf(
                        TvMessage.Key(Channel.IB, 106, true),
                        TvMessage.Key(Channel.IB, 306, true),
                        TvMessage.Key(Channel.IB, 306, false),
                        TvMessage.Key(Channel.IB, 106, false),
                    ),
                    host.received.filterIsInstance<TvMessage.Key>(),
                )
            }
        }

    /** S8 手柄：只松开左摇杆时右摇杆保持非中立。 */
    @Test
    fun `S8 a joystick release only clears the released stick`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env)
                app.setRemoteMode(RemoteMode.JOYSTICK)
                awaitCondition { app.state.value.remote.mode == RemoteMode.JOYSTICK }

                app.joystick(
                    GamepadAxes(leftX = 1f, leftY = 1f, rightX = 1f, rightY = 1f),
                    modeEpoch = app.state.value.remote.modeEpoch,
                )
                awaitConditionWithoutAdvancingTime {
                    host.received.any { it is TvMessage.Joystick }
                }
                advance(50)
                app.joystick(
                    GamepadAxes(leftX = 0f, leftY = 0f, rightX = 1f, rightY = 1f),
                    release = true,
                    modeEpoch = app.state.value.remote.modeEpoch,
                )
                awaitConditionWithoutAdvancingTime {
                    host.received
                        .filterIsInstance<TvMessage.Joystick>()
                        .lastOrNull()
                        ?.axes ==
                        listOf(128, 128, 255, 255)
                }

                val last = host.received.filterIsInstance<TvMessage.Joystick>().last()
                assertEquals(listOf(128, 128, 255, 255), last.axes)
            }
        }

    /** S8 手柄：摇杆 UI 死区 0.10 在 Remote 侧生效，区内值在电视端为中立。 */
    @Test
    fun `S8 joystick input inside the deadband reads neutral on the wire`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env)
                app.setRemoteMode(RemoteMode.JOYSTICK)
                awaitCondition { app.state.value.remote.mode == RemoteMode.JOYSTICK }

                app.joystick(
                    GamepadAxes(leftX = 0.09f, leftY = -0.09f, rightX = 0f, rightY = 0f),
                    modeEpoch = app.state.value.remote.modeEpoch,
                )
                awaitConditionWithoutAdvancingTime {
                    host.received.any { it is TvMessage.Joystick }
                }

                val last = host.received.filterIsInstance<TvMessage.Joystick>().last()
                assertEquals(listOf(128, 128, 128, 128), last.axes)
            }
        }

    /** S8 模式切换：先排空并回中，再发送 CHANGETYPE。 */
    @Test
    fun `S8 a mode change drains and recenters before changing type`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env)
                app.setRemoteMode(RemoteMode.JOYSTICK)
                awaitCondition { app.state.value.remote.mode == RemoteMode.JOYSTICK }
                app.joystick(
                    GamepadAxes(leftX = 1f, leftY = 1f, rightX = 1f, rightY = 1f),
                    modeEpoch = app.state.value.remote.modeEpoch,
                )
                awaitConditionWithoutAdvancingTime {
                    host.received.any { it is TvMessage.Joystick }
                }

                app.setRemoteMode(RemoteMode.TOUCHPAD)
                // IB 握手自己就发过一条 CHANGETYPE(32)（DEFAULT），所以只等
                // any { it == ChangeType(32) } 会被那条满足，断言可能跑在模式切换自己的
                // neutral/CHANGETYPE 到达之前（CI 偶发失败）。这里数到第二条 DEFAULT，
                // 并等中立回中消息（四个轴都是中点 128）到达。
                awaitCondition {
                    val received = host.received
                    val modeChangesToDefault = received.count { message -> message == TvMessage.ChangeType(32) }
                    val recentered =
                        received.any { message ->
                            message is TvMessage.Joystick &&
                                message.axes.isNotEmpty() &&
                                message.axes.all { axis -> axis == 128 }
                        }
                    modeChangesToDefault >= 2 && recentered
                }

                val messages = host.received
                val changeIndex = messages.indexOfLast { it == TvMessage.ChangeType(32) }
                val neutralIndex = messages.indexOfLast { it == TvMessage.Joystick(listOf(128, 128, 128, 128)) }
                val snapshot = app.state.value
                assertTrue(
                    neutralIndex in 0 until changeIndex,
                    "neutral must be written before CHANGETYPE\n" +
                        "neutralIndex=$neutralIndex, changeIndex=$changeIndex, received=$messages\n" +
                        "remote=${snapshot.remote}, ib=${snapshot.ib}, notices=${snapshot.notices}",
                )
            }
        }

    /** S8 连续输入：按 40ms 节流。 */
    @Test
    fun `S8 continuous samples are throttled to forty milliseconds`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env)
                app.setRemoteMode(RemoteMode.TOUCHPAD)
                awaitCondition { app.state.value.remote.mode == RemoteMode.TOUCHPAD }

                repeat(10) { app.touchpadMove(1, 1, app.state.value.remote.modeEpoch) }
                awaitConditionWithoutAdvancingTime {
                    host.received.count { it is TvMessage.MouseMove } == 1
                }
                advance(40)
                awaitConditionWithoutAdvancingTime {
                    host.received.count { it is TvMessage.MouseMove } == 2
                }
            }
        }

    /** S8 手柄：IB 断开并自动重连后，新会话重新收到 CHANGETYPE [1]，摇杆仍可送达。 */
    @Test
    fun `S8 joystick is re-applied on a reconnected IB session`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env)
                app.setRemoteMode(RemoteMode.JOYSTICK)
                awaitCondition {
                    host.received.count { it == TvMessage.ChangeType(1) } == 1 &&
                        app.state.value.remote.mode == RemoteMode.JOYSTICK
                }

                (host as FakeHost).dropConnection(Channel.IB)
                awaitCondition { host.received.count { it == TvMessage.ChangeType(1) } == 2 }
                assertEquals(RemoteMode.JOYSTICK, app.state.value.remote.mode)
                assertTrue(app.state.value.remote.ibReady)

                // The stick stays gated until the reconnected session's CHANGETYPE [1]
                // settlement lands in the control turn, so keep sampling like a held stick
                // until a frame is delivered on the new session.
                awaitCondition {
                    app.joystick(
                        GamepadAxes(leftX = 1f, leftY = 0f, rightX = 0f, rightY = 0f),
                        modeEpoch = app.state.value.remote.modeEpoch,
                    )
                    host.received.filterIsInstance<TvMessage.Joystick>().any { it.axes == listOf(255, 128, 128, 128) }
                }
            }
        }

    /** C3 原始输入身份：上一代 modeEpoch 的采样在产品入口处被拒，当前代仍可送达。 */
    @Test
    fun `S8 a stale mode epoch sample is dropped at the product entry`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env)
                app.setRemoteMode(RemoteMode.TOUCHPAD)
                awaitCondition { app.state.value.remote.mode == RemoteMode.TOUCHPAD }
                val staleEpoch = app.state.value.remote.modeEpoch

                app.setRemoteMode(RemoteMode.KEYPAD)
                awaitCondition { app.state.value.remote.mode == RemoteMode.KEYPAD }
                val movesBefore = host.received.count { it is TvMessage.MouseMove }

                app.touchpadMove(9, 9, staleEpoch)
                advance(100)
                assertEquals(movesBefore, host.received.count { it is TvMessage.MouseMove })

                app.setRemoteMode(RemoteMode.TOUCHPAD)
                awaitCondition { app.state.value.remote.mode == RemoteMode.TOUCHPAD }
                app.touchpadMove(9, 9, app.state.value.remote.modeEpoch)
                awaitConditionWithoutAdvancingTime {
                    host.received.count { it is TvMessage.MouseMove } == movesBefore + 1
                }
            }
        }

    // ------------------------------------------------------------------ S9

    /** S9 文本指令：发送完整会话，包间间隔 150ms。 */
    @Test
    fun `S9 a text command sends the full session with gaps`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false) { modules += asrModule }

                awaitConditionWithoutAdvancingTime { app.state.value.remote.textCommandAvailable }
                assertTrue(app.textCommand("打开优酷"))
                // The first frame lands on real socket threads; wait deterministically for
                // its recording itself, without consuming any virtual time, so the 149ms+1ms
                // gap assertions below measure the ASR session gaps exactly.
                awaitConditionWithoutAdvancingTime { host.modulePayloads(asrModule).size == 1 }
                assertEquals(1, host.modulePayloads(asrModule).size)
                advance(149)
                assertEquals(1, host.modulePayloads(asrModule).size)
                advance(1)
                awaitConditionWithoutAdvancingTime { host.modulePayloads(asrModule).size == 2 }
                advance(149)
                assertEquals(2, host.modulePayloads(asrModule).size)
                advance(1)
                awaitConditionWithoutAdvancingTime { host.modulePayloads(asrModule).size == 3 }

                val payloads = host.modulePayloads(asrModule).map { it.payload }
                assertTrue(payloads[0].contains("record_start"))
                assertTrue(payloads[1].contains("asr_streaming"))
                assertTrue(payloads[2].contains("record_stop"))
            }
        }

    /** S9 文本指令：空文本拒绝且不发送。 */
    @Test
    fun `S9 empty text is rejected`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false) { modules += asrModule }

                app.textCommand("   ")

                assertTrue(
                    app.state.value.notices
                        .isNotEmpty(),
                )
                assertTrue(host.modulePayloads(asrModule).isEmpty())
            }
        }

    /** S9 文本指令：转义后超过 64 KiB 的帧在本地拒绝。 */
    @Test
    fun `S9 an escaped payload over 64 KiB is rejected`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false) { modules += asrModule }

                app.textCommand("\u0000".repeat(16_384))

                assertTrue(
                    app.state.value.notices
                        .isNotEmpty(),
                )
                assertTrue(host.modulePayloads(asrModule).isEmpty())
            }
        }

    /** S9 文本指令：ASR 模块不在线时提示不可用。 */
    @Test
    fun `S9 an offline ASR module is reported as unavailable`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false)

                assertFalse(app.state.value.remote.textCommandAvailable)
                assertFalse(app.textCommand("打开优酷"))

                assertTrue(
                    app.state.value.notices
                        .any { it.text.contains("语音模块不可用") },
                )
                assertTrue(host.modulePayloads().isEmpty())
            }
        }
}
