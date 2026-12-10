package com.aliothmoon.maameow.presentation.view.panel

import android.provider.Settings
import androidx.annotation.StringRes
import androidx.compose.runtime.Stable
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
    private var wasBusy = false
    val owner: kotlinx.coroutines.flow.StateFlow<PanelTab?> = current

    fun blocked(tab: PanelTab, owner: PanelTab? = current.value): Boolean =
        owner != null && tab in listOf(PanelTab.TASKS, PanelTab.REGULAR_WEEDING) && tab != owner

    fun claim(tab: PanelTab, continuation: Boolean = false): Boolean =
        (continuation && current.value == tab) || current.compareAndSet(null, tab)

    fun release(tab: PanelTab) { current.compareAndSet(tab, null) }

    /** 由页面后端订阅真实执行状态，兼容定时启动和应用返回前台。 */
    suspend fun observe(states: kotlinx.coroutines.flow.StateFlow<com.aliothmoon.maameow.domain.state.MaaExecutionState>) {
        states.collect { state ->
            // 多个页面后端可同时订阅，同一结束事件只释放一次，避免清掉下一轮的新锁。
            synchronized(this) {
                val busy = state != com.aliothmoon.maameow.domain.state.MaaExecutionState.IDLE &&
                    state != com.aliothmoon.maameow.domain.state.MaaExecutionState.ERROR
                if (busy && current.value == null) {
                    current.compareAndSet(null, if (com.aliothmoon.maameow.data.preferences.TaskChainState.executionState
                        ?.isRegularWeeding == true) PanelTab.REGULAR_WEEDING else PanelTab.TASKS)
                }
                if (wasBusy && !busy) current.value = null
                wasBusy = busy
            }
        }
    }
}

@Stable
data class FloatingPanelState(
    val isExpanded: Boolean = false,
    val currentTab: PanelTab = PanelTab.TASKS,
    val selectedNodeId: String? = null,
    val isEditMode: Boolean = false,
    val isAddingTask: Boolean = false,
    val isProfileMode: Boolean = false,
    val dialog: PanelDialogUiState? = null
)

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

enum class PanelDialogConfirmAction {
    DISMISS_ONLY,
    CONFIRM_PENDING_START,
    GO_LOG,
    GO_LOG_AND_STOP
}

@Stable
data class PanelDialogUiState(
    val type: PanelDialogType,
    val title: UiText,
    val message: UiText,
    val confirmText: UiText = UiText.Empty,
    val dismissText: UiText? = null,
    val confirmAction: PanelDialogConfirmAction = PanelDialogConfirmAction.DISMISS_ONLY,
    val fixAction: PanelDialogFixAction? = null,
)
