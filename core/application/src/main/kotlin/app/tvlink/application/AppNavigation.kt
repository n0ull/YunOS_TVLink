package app.tvlink.application

import app.tvlink.device.SelectionSnapshot

sealed interface AppScreen {
    data object DevicePicker : AppScreen

    data class Main(
        val tab: MainTab = MainTab.REMOTE,
        val moreSub: MoreSub? = null,
    ) : AppScreen
}

enum class MainTab { REMOTE, CAST, MORE }

enum class MoreSub { SCREENSHOT, APPS, SETTINGS, DONGLE }

sealed interface NavigationAction {
    data class SelectTab(
        val tab: MainTab,
    ) : NavigationAction

    data class OpenMore(
        val page: MoreSub,
    ) : NavigationAction

    data object Back : NavigationAction

    data class FindProvisionedDevice(
        val page: ProvisioningPage,
    ) : NavigationAction
}

class ProvisioningPage internal constructor(
    internal val visitId: Long,
    private val permits: (ProvisioningPage) -> Boolean,
    private val release: (ProvisioningPage) -> Unit,
) : AutoCloseable {
    fun isActive(): Boolean = permits(this)

    override fun close() = release(this)
}

internal class AppNavigation {
    var screen: AppScreen = AppScreen.DevicePicker
        private set
    var appsVisit: Long? = null
        private set
    var castVisit: Long? = null
        private set
    var dongleVisit: Long? = null
        private set
    private var nextVisit = 0L

    fun update(
        action: NavigationAction?,
        previous: SelectionSnapshot,
        current: SelectionSnapshot,
    ): Boolean {
        val isProvisioningHandoff =
            action is NavigationAction.FindProvisionedDevice && action.page.visitId == dongleVisit
        screen =
            when {
                current.target == null || isProvisioningHandoff -> AppScreen.DevicePicker
                action != null -> applyAction(action)
                screen == AppScreen.DevicePicker && current.selectionId != previous.selectionId -> AppScreen.Main()
                else -> screen
            }
        val main = screen as? AppScreen.Main
        appsVisit = visit(appsVisit, main?.moreSub == MoreSub.APPS)
        castVisit = visit(castVisit, main?.tab == MainTab.CAST)
        dongleVisit = visit(dongleVisit, main?.moreSub == MoreSub.DONGLE)
        return isProvisioningHandoff
    }

    private fun visit(
        previous: Long?,
        isActive: Boolean,
    ): Long? {
        if (!isActive) return null
        return previous ?: ++nextVisit
    }

    private fun applyAction(action: NavigationAction): AppScreen {
        val main = screen as? AppScreen.Main
        return when (action) {
            is NavigationAction.FindProvisionedDevice -> {
                screen
            }

            is NavigationAction.SelectTab -> {
                main?.copy(tab = action.tab, moreSub = null) ?: screen
            }

            is NavigationAction.OpenMore -> {
                main?.copy(tab = MainTab.MORE, moreSub = action.page) ?: screen
            }

            NavigationAction.Back -> {
                when {
                    main == null -> screen
                    main.moreSub == null -> AppScreen.Main()
                    else -> main.copy(moreSub = null)
                }
            }
        }
    }
}
