package com.aliothmoon.maameow.presentation.view.panel

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import com.aliothmoon.maameow.presentation.components.INumericField
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.extension.regular.RegularCountdownItem
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 定期除草「基建换班」公告栏式独立功能卡片容器：
 * 统一承载标题栏、配置控件与归属该模块的倒计时/状态信息，形成清晰层次感。
 */
@Composable
internal fun RegularInfrastFeatureCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            content()
        }
    }
}

/** 格式化毫秒倒计时为 HH:MM:SS。 */
internal fun formatRemainHms(remainMs: Long): String {
    val remainSec = (remainMs.coerceAtLeast(0L) / 1000L).toInt()
    return "%02d:%02d:%02d".format(remainSec / 3600, (remainSec % 3600) / 60, remainSec % 60)
}

/** 单条基建模块倒计时展示条（可置于对应功能卡片底部）。 */
@Composable
internal fun RegularInfrastCountdownBadge(item: RegularCountdownItem, nowMs: Long) {
    val remainText = formatRemainHms(item.triggerAtMs - nowMs)
    val triggerText = remember(item.triggerAtMs) {
        Instant.ofEpochMilli(item.triggerAtMs)
            .atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("HH:mm"))
    }
    val itemTitle = item.label.ifBlank { stringResource(R.string.regular_infrast_harvest) }
    Text(
        text = stringResource(R.string.regular_infrast_countdown_item, itemTitle, remainText, triggerText),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .alpha(0.85f)
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

/** 顶部基建倒计时汇总与一键清空条。 */
@Composable
internal fun RegularInfrastCountdownHeader(count: Int, onClear: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = stringResource(R.string.regular_infrast_countdown_summary, count),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        TextButton(onClick = onClear, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
            Text(text = stringResource(R.string.regular_recruit_countdown_clear), style = MaterialTheme.typography.labelSmall)
        }
    }
}

/** 通用小时:分钟数值选择器（复用于轮询间隔与 24h 每日时刻）。 */
@Composable
internal fun RegularHourMinuteSection(
    title: String,
    hour: Int,
    minute: Int,
    minuteStep: Int,
    minuteMax: Int,
    enabled: Boolean,
    locked: Boolean,
    onChange: (Int, Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title.isNotEmpty()) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        }
        Row(
            modifier = Modifier.alpha(if (enabled) 1f else 0.5f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            INumericField(
                value = hour,
                onValueChange = { if (enabled) onChange(it, minute) },
                minimum = 0,
                maximum = 23,
                valueFormat = "%02d",
                enabled = enabled,
                modifier = Modifier.width(60.dp).height(56.dp),
            )
            Text(":", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            INumericField(
                value = minute,
                onValueChange = { if (enabled) onChange(hour, it) },
                minimum = 0,
                maximum = minuteMax,
                increment = minuteStep,
                valueFormat = "%02d",
                enabled = enabled,
                modifier = Modifier.width(60.dp).height(56.dp),
            )
        }
        if (locked) {
            Text(
                text = stringResource(R.string.regular_infrast_harvest_locked_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

