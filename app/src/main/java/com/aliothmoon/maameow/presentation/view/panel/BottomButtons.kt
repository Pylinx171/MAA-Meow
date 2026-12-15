package com.aliothmoon.maameow.presentation.view.panel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.theme.MaaThemeAlphas

/**
 * 底部按钮
 */
@Composable
fun BottomButtons(
    onClose: () -> Unit,
    onStart: () -> Unit,
    startEnabled: Boolean = true,
    isStarting: Boolean = false,
    canHide: Boolean = !isStarting,
    isRegularScheduled: Boolean = false,
    isRegularPaused: Boolean = false,
    onLaunchGame: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly
    ) {
        OutlinedButton(
            onClick = onClose,
            modifier = Modifier
                .weight(1f)
                .height(36.dp),
            shape = RoundedCornerShape(8.dp),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            enabled = canHide,
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = MaaThemeAlphas.DISABLED)
            )
        ) {
            Text(stringResource(R.string.panel_bottom_hide))
        }

        Spacer(modifier = Modifier.width(12.dp))

        if (isRegularScheduled && onLaunchGame != null && !isStarting) {
            Row(modifier = Modifier.weight(2f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onLaunchGame,
                    modifier = Modifier.weight(1f).height(36.dp),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    enabled = startEnabled,
                ) {
                    Text(stringResource(R.string.regular_btn_launch_game), maxLines = 1)
                }
                Button(
                    onClick = onStart,
                    modifier = Modifier.weight(1f).height(36.dp),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                        Text(stringResource(R.string.regular_btn_scheduled_active), maxLines = 1)
                        Spacer(modifier = Modifier.width(4.dp))
                        if (isRegularPaused) {
                            androidx.compose.material3.Icon(
                                imageVector = Icons.Rounded.Pause,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                                tint = MaterialTheme.colorScheme.onError,
                            )
                        } else {
                            CircularProgressIndicator(
                                modifier = Modifier.size(13.dp),
                                color = MaterialTheme.colorScheme.onError,
                                strokeWidth = 2.dp,
                            )
                        }
                    }
                }
            }
        } else {
            val primaryColor = if (isRegularScheduled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            val onPrimaryColor = if (isRegularScheduled) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary
            Button(
                onClick = onStart,
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp),
                shape = RoundedCornerShape(8.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                enabled = (isRegularScheduled || startEnabled) && !isStarting,
                colors = ButtonDefaults.buttonColors(
                    containerColor = primaryColor,
                    contentColor = onPrimaryColor,
                    disabledContainerColor = primaryColor.copy(alpha = MaaThemeAlphas.DISABLED)
                )
            ) {
                if (isStarting) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            color = MaterialTheme.colorScheme.onPrimary,
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.panel_bottom_starting))
                    }
                } else {
                    Text(
                        stringResource(
                            if (isRegularScheduled) R.string.regular_btn_scheduled_active else R.string.panel_bottom_start
                        )
                    )
                }
            }
        }
    }
}
