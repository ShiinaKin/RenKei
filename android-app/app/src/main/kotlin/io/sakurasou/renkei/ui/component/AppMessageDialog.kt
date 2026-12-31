@file:Suppress("ktlint:standard:function-naming", "FunctionNaming")

package io.sakurasou.renkei.ui.component

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun AppMessageDialog(
    message: String,
    isError: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    show: Boolean = true,
) {
    OverlayDialog(
        show = show,
        modifier = modifier,
        title = if (isError) "操作失败" else "提示",
        titleColor = if (isError) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onBackground,
        summary = message,
        onDismissRequest = onDismiss,
    ) {
        TextButton(
            text = "确定",
            onClick = onDismiss,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.textButtonColorsPrimary(),
        )
    }
}
