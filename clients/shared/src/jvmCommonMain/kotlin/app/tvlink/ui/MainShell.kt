// Compose 约定可组合函数为 PascalCase，本文件含多个可组合函数，统一文件级抑制
@file:Suppress("FunctionNaming", "ktlint:standard:function-naming")

package app.tvlink.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import app.tvlink.application.AppScreen
import app.tvlink.application.MainTab
import app.tvlink.application.MoreSub
import app.tvlink.ui.icons.AppIcons
import app.tvlink.ui.screens.AppsScreen
import app.tvlink.ui.screens.CastScreen
import app.tvlink.ui.screens.MoreScreen
import app.tvlink.ui.screens.RemoteScreen
import app.tvlink.ui.screens.ScreenshotScreen
import app.tvlink.ui.screens.SettingsScreen
import app.tvlink.ui.widgets.DongleScreen

private data class TabDest(
    val tab: MainTab,
    val label: String,
    val icon: ImageVector,
)

private val tabs =
    listOf(
        TabDest(MainTab.REMOTE, "遥控", AppIcons.SportsEsports),
        TabDest(MainTab.CAST, "投屏", AppIcons.Cast),
        TabDest(MainTab.MORE, "更多", AppIcons.MoreHoriz),
    )

@Composable
fun MainShell(
    vm: AppViewModel,
    main: AppScreen.Main,
) {
    val appView by vm.appView.collectAsState()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp
        val dests = tabs
        Row(Modifier.fillMaxSize()) {
            if (wide) {
                NavigationRail {
                    dests.forEach { d ->
                        NavigationRailItem(
                            selected = main.tab == d.tab,
                            onClick = { vm.navTab(d.tab) },
                            icon = { Icon(d.icon, contentDescription = d.label) },
                            label = { Text(d.label) },
                        )
                    }
                }
            }
            Scaffold(
                modifier = Modifier.weight(1f),
                bottomBar = {
                    if (!wide) {
                        NavigationBar {
                            dests.forEach { d ->
                                NavigationBarItem(
                                    selected = main.tab == d.tab,
                                    onClick = { vm.navTab(d.tab) },
                                    icon = { Icon(d.icon, contentDescription = d.label) },
                                    label = { Text(d.label) },
                                )
                            }
                        }
                    }
                },
            ) { padding ->
                Box(Modifier.padding(padding).fillMaxSize()) {
                    when (main.moreSub) {
                        MoreSub.SCREENSHOT -> {
                            ScreenshotScreen(vm)
                        }

                        MoreSub.APPS -> {
                            AppsScreen(vm)
                        }

                        MoreSub.SETTINGS -> {
                            SettingsScreen(vm)
                        }

                        MoreSub.DONGLE -> {
                            key(appView.dongleVisit) { DongleScreen(vm) }
                        }

                        null -> {
                            when (main.tab) {
                                MainTab.REMOTE -> RemoteScreen(vm)
                                MainTab.CAST -> CastScreen(vm)
                                MainTab.MORE -> MoreScreen(vm)
                            }
                        }
                    }
                }
            }
        }
    }
}
