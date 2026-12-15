package com.aliothmoon.maameow.presentation.view.panel

import android.provider.Settings
import androidx.annotation.StringRes
import androidx.compose.runtime.Stable
import kotlinx.coroutines.flow.asStateFlow
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.utils.i18n.UiText

/**
 * 面板 Tab 类型
 */
enum class PanelTab(@param:StringRes val labelRes: Int) {
    REGULAR_WEEDING(R.string.panel_tab_regular_weeding),
    TASKS(R.string.panel_tab_tasks),
    AUTO_BATTLE(R.string.panel_tab_auto_battle),
    TOOLS(R.string.panel_tab_tools),
    LOG(R.string.panel_tab_log);
}

/** 两个除草页面共享启动所有权；覆盖预检、确认弹窗和实际执行，结束后释放。 */
object TaskPageRunLock {
    private val current = kotlinx.coroutines.flow.MutableStateFlow<PanelTab?>(null)
    private var generation = 0L
    private var busyGeneration: Long? = null
    val owner: kotlinx.coroutines.flow.StateFlow<PanelTab?> = current.asStateFlow()

    /** 日志和工具仍可查看，只禁止跨到另一个除草页。 */
    fun blocked(tab: PanelTab, owner: PanelTab? = current.value): Boolean =
        owner != null && tab in listOf(PanelTab.TASKS, PanelTab.REGULAR_WEEDING) && tab != owner

    /** 预检前原子取得所有权；确认弹窗仅可续用本页已有所有权。 */
    fun claim(tab: PanelTab, continuation: Boolean = false): Boolean = synchronized(this) {
        if (continuation) return@synchronized current.value == tab
        if (current.value != null) return@synchronized false
        generation++
        current.value = tab
        true
    }

    /** 只能释放调用页面自己的锁，不能清除另一页面的预检。 */
    fun release(tab: PanelTab) = synchronized(this) {
        current.compareAndSet(tab, null)
        Unit
    }

    /** 多后端可同时订阅；过滤过期状态，结束事件只释放曾进入运行态的那一代锁。 */
    suspend fun observe(states: kotlinx.coroutines.flow.StateFlow<com.aliothmoon.maameow.domain.state.MaaExecutionState>) {
        states.collect { state ->
            synchronized(this) {
                if (state != states.value) return@synchronized
                val busy = state != com.aliothmoon.maameow.domain.state.MaaExecutionState.IDLE &&
                    state != com.aliothmoon.maameow.domain.state.MaaExecutionState.ERROR
                if (busy) {
                    if (current.value == null) {
                        generation++
                        current.value = if (com.aliothmoon.maameow.data.preferences.TaskChainState.executionState
                            ?.isRegularWeeding == true) PanelTab.REGULAR_WEEDING else PanelTab.TASKS
                    }
                    busyGeneration = generation
                } else {
                    if (busyGeneration == generation) current.value = null
                    busyGeneration = null
                }
            }
        }
    }
}

/** 单个面板的编辑、选择和弹窗状态，任务配置存储不放在此处。 */
@Stable
data class FloatingPanelState(
    val isExpanded: Boolean = false,
    val currentTab: PanelTab = PanelTab.TASKS,
    val selectedNodeId: String? = null,
    val isEditMode: Boolean = false,
    val isAddingTask: Boolean = false,
    val isProfileMode: Boolean = false,
    val dialog: PanelDialogUiState? = null,
    val isStartPending: Boolean = false,
)

/** 统一弹窗的视觉语义类型。 */
enum class PanelDialogType {
    SUCCESS,
    WARNING,
    ERROR
}

/**
 * 前置检查的修复动作：有它时修复按钮最醒目，「仍然启动」降为文字按钮
 * [settingsAction] 非空即跳系统设置页并关掉弹窗
 */
enum class PanelDialogFixAction(@param:StringRes val labelRes: Int, val settingsAction: String? = null) {
    /** 用 Root 开小米「USB 调试（安全设置）」，开成功按确认继续启动 */
    ENABLE_ADB_INPUT_WITH_ROOT(R.string.task_start_enable_adb_input_with_root),
    OPEN_DEVELOPER_SETTINGS(
        R.string.task_start_fix_open_developer_settings,
        Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
    ),
    OPEN_DISPLAY_SETTINGS(R.string.task_start_fix_open_display_settings, Settings.ACTION_DISPLAY_SETTINGS),
}

/** 确认按钮动作仅由对应后端消费。 */
enum class PanelDialogConfirmAction {
    DISMISS_ONLY,
    CONFIRM_PENDING_START,
    GO_LOG,
    GO_LOG_AND_STOP
}

/** 向应用与悬浮面板传递同一套本地化弹窗信息。 */
@Stable
data class PanelDialogUiState(
    val type: PanelDialogType,
    val title: UiText,
    val message: UiText,
    val confirmText: UiText = UiText.Empty,
    val dismissText: UiText? = null,
    val confirmAction: PanelDialogConfirmAction = PanelDialogConfirmAction.DISMISS_ONLY,
    val fixAction: PanelDialogFixAction? = null,
    val dontRemindText: UiText? = null,
)
