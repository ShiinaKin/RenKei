@file:Suppress("ktlint:standard:function-naming", "FunctionNaming")

package io.sakurasou.renkei.ui.theme

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

@Composable
fun RenKeiTheme(
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colorSchemeMode =
        if (dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ColorSchemeMode.MonetSystem
        } else {
            ColorSchemeMode.System
        }
    val controller = remember(colorSchemeMode) { ThemeController(colorSchemeMode = colorSchemeMode) }
    MiuixTheme(
        controller = controller,
        content = content,
    )
}
