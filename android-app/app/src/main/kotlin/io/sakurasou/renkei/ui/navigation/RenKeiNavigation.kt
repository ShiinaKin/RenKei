@file:Suppress("ktlint:standard:function-naming", "FunctionNaming")

package io.sakurasou.renkei.ui.navigation

import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import io.sakurasou.renkei.ui.navigation.BottomDestination.HomeDestination
import io.sakurasou.renkei.ui.navigation.BottomDestination.PermissionsDestination
import io.sakurasou.renkei.ui.navigation.BottomDestination.SettingsDestination
import io.sakurasou.renkei.ui.screen.HomeRoute
import io.sakurasou.renkei.ui.screen.PermissionRoute
import io.sakurasou.renkei.ui.screen.SettingsRoute
import kotlinx.serialization.Serializable
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarDisplayMode
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Home
import top.yukonga.miuix.kmp.icon.extended.Lock
import top.yukonga.miuix.kmp.icon.extended.Settings

@Serializable
private sealed class BottomDestination(
    val label: String,
) : NavKey {
    @Serializable
    data object HomeDestination : BottomDestination("主页")

    @Serializable
    data object PermissionsDestination : BottomDestination("权限")

    @Serializable
    data object SettingsDestination : BottomDestination("设置")
}

private val bottomDestinations: List<BottomDestination> =
    listOf(
        HomeDestination,
        PermissionsDestination,
        SettingsDestination,
    )

private fun BottomDestination.icon(): ImageVector =
    when (this) {
        HomeDestination -> MiuixIcons.Home
        PermissionsDestination -> MiuixIcons.Lock
        SettingsDestination -> MiuixIcons.Settings
    }

@Composable
fun RenKeiNavigation(modifier: Modifier = Modifier) {
    val backStack = rememberNavBackStack(HomeDestination)
    val currentRoute = backStack.lastOrNull()

    Scaffold(
        modifier = modifier.fillMaxSize(),
        bottomBar = {
            NavigationBar(mode = NavigationBarDisplayMode.IconAndText) {
                bottomDestinations.forEach { destination ->
                    NavigationBarItem(
                        selected = currentRoute == destination,
                        onClick = {
                            if (currentRoute != destination) {
                                backStack.clear()
                                backStack.add(HomeDestination)
                                if (destination != HomeDestination) {
                                    backStack.add(destination)
                                }
                            }
                        },
                        icon = destination.icon(),
                        label = destination.label,
                    )
                }
            }
        },
    ) { innerPadding ->
        val bottomInset = innerPadding.calculateBottomPadding()
        NavDisplay(
            backStack = backStack,
            modifier = Modifier.fillMaxSize(),
            onBack = { backStack.removeLastOrNull() },
            entryDecorators =
                listOf(
                    rememberSaveableStateHolderNavEntryDecorator(),
                    rememberViewModelStoreNavEntryDecorator(),
                ),
            entryProvider =
                entryProvider {
                    entry<HomeDestination> { HomeRoute(bottomBarPadding = bottomInset) }
                    entry<PermissionsDestination> { PermissionRoute(bottomBarPadding = bottomInset) }
                    entry<SettingsDestination> { SettingsRoute(bottomBarPadding = bottomInset) }
                },
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            popTransitionSpec = { fadeIn() togetherWith fadeOut() },
            predictivePopTransitionSpec = { fadeIn() togetherWith fadeOut() },
        )
    }
}
