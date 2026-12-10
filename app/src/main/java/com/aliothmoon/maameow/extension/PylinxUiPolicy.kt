package com.aliothmoon.maameow.extension

/**
 * Pylinx171 fork 界面精简策略：
 * 隐藏所有公告弹窗（重要公告、更新公告）、新手引导提示以及需滚动到底部/倒计时才可确认的阻断弹窗，
 * 仅保留应用本体与资源更新提示。
 */
internal object PylinxUiPolicy {
    const val HIDE_ANNOUNCEMENTS_AND_ONBOARDING = true
}
