package com.aliothmoon.maameow.presentation.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.extension.PylinxUiPolicy

/** 更新公告受个人显示策略约束，应用与资源更新确认不受影响。 */
@Composable
fun ChangelogDialog(
    content: String,
    onDismiss: () -> Unit,
    title: String? = null,
) {
    if (PylinxUiPolicy.HIDE_ANNOUNCEMENTS_AND_ONBOARDING) return
    AdaptiveTaskPromptDialog(
        visible = true,
        title = title ?: stringResource(R.string.dialog_changelog_title),
        onConfirm = onDismiss,
        onDismissRequest = onDismiss,
        confirmText = stringResource(R.string.common_i_got_it),
        dismissText = null,
        icon = Icons.Rounded.Info,
        landscapeAdaptive = true,
        content = {
            Column {
                Spacer(modifier = Modifier.height(12.dp))
                ReleaseNoteText(markdown = content, modifier = Modifier.fillMaxWidth())
            }
        }
    )
}
