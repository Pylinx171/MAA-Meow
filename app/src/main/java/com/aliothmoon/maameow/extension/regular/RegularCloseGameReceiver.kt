package com.aliothmoon.maameow.extension.regular

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.aliothmoon.maameow.BuildConfig
import com.aliothmoon.maameow.schedule.service.mainActivityPendingIntent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext
import timber.log.Timber

/** 独立每日策略闹钟；无论页面、任务或暂停状态如何，都只切换勾选并重排下一次。 */
class RegularCloseGameReceiver : BroadcastReceiver() {
    /** 接收系统恢复广播或应用内显式闹钟，禁止启动任何游戏任务。 */
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                GlobalContext.get().get<RegularCountdownScheduler>().sync(forceRecompute = intent.action == Intent.ACTION_TIMEZONE_CHANGED)
            } catch (error: Exception) {
                Timber.e(error, "恢复关闭游戏每日闹钟失败")
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val ACTION = "${BuildConfig.APPLICATION_ID}.REGULAR_CLOSE_GAME_SWITCH"
        private const val REQUEST_CODE = 0x434C4F

        /** 每次只挂最近一个边界；沿用定期执行已验证的系统精确闹钟机制。 */
        suspend fun sync(context: Context, store: RegularCountdownStore) {
            val now = System.currentTimeMillis()
            val policy = store.refreshCloseGameSchedule(now)
            val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, RegularCloseGameReceiver::class.java).setAction(ACTION)
            val pending = PendingIntent.getBroadcast(context, REQUEST_CODE, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val next = policy.closeGameBoundaries(now).firstOrNull { it.first > now }
            if (next == null) { alarm.cancel(pending); return }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarm.canScheduleExactAlarms()) {
                Timber.w("关闭游戏每日切换缺少精确闹钟权限，暂不能注册")
                return
            }
            runCatching {
                alarm.setAlarmClock(AlarmManager.AlarmClockInfo(next.first, mainActivityPendingIntent(context)), pending)
            }.onFailure { Timber.w(it, "注册关闭游戏每日闹钟失败") }
        }

    }
}
