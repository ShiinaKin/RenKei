@file:Suppress("ktlint:standard:function-naming", "FunctionNaming")

package io.sakurasou.renkei.ui.component

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun PermissionRow(
    title: String,
    summary: String,
    granted: Boolean,
    modifier: Modifier = Modifier,
    statusWhenGranted: String = "已授权",
    statusWhenMissing: String = "未授权",
    actionEnabled: Boolean = true,
    onAction: (() -> Unit)? = null,
) {
    val badgeColor =
        if (granted) {
            MiuixTheme.colorScheme.primary
        } else {
            MiuixTheme.colorScheme.error
        }
    val badgeText = if (granted) statusWhenGranted else statusWhenMissing

    if (!granted && onAction != null) {
        ArrowPreference(
            title = title,
            summary = summary,
            modifier = modifier,
            enabled = actionEnabled,
            onClick = onAction,
            endActions = {
                Text(
                    text = badgeText,
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.Medium,
                    color = badgeColor,
                    modifier = Modifier.padding(end = 6.dp),
                )
            },
        )
    } else {
        BasicComponent(
            title = title,
            summary = summary,
            modifier = modifier,
            endActions = {
                Text(
                    text = badgeText,
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.Medium,
                    color = badgeColor,
                )
            },
        )
    }
}
