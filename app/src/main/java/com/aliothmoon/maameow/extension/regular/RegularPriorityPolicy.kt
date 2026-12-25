package com.aliothmoon.maameow.extension.regular

import com.aliothmoon.maameow.data.model.*

/** 定期除草固定优先级与重启过滤；只影响运行副本，不改变用户配置顺序。 */
object RegularPriorityPolicy {
    fun nodePriority(node: TaskChainNode): Int = when (node.config) {
        is WakeUpConfig -> 10
        is RecruitConfig -> 20
        is InfrastConfig -> 30
        is FightConfig -> 40
        is MallConfig -> 50
        is AwardConfig -> 60
        is UserDataUpdateConfig, is OperProgressConfig, is DepotMaintainConfig -> 70
        is RoguelikeConfig -> 90
        else -> 80
    }

    /** 只排序运行副本并重编号，不回写用户的配置顺序。 */
    fun sortRegularChainByPriority(nodes: List<TaskChainNode>): List<TaskChainNode> =
        nodes.sortedBy(::nodePriority).mapIndexed { index, node -> node.copy(order = index) }

    /** 倒计时模块沿用相同业务权重，公招优先于基建、作战、信用与领奖。 */
    fun modulePriority(module: RegularCountdownModule): Int = when (module) {
        RegularCountdownModule.RECRUIT -> 20
        RegularCountdownModule.INFRAST -> 30
        RegularCountdownModule.FIGHT -> 40
        RegularCountdownModule.MALL -> 50
        RegularCountdownModule.AWARD -> 60
    }

    /** 肉鸽总是让出已支持的高优定时模块，不依赖用户的强制启动开关。 */
    fun canPreemptRoguelike(isRunning: Boolean, module: RegularCountdownModule): Boolean =
        isRunning && modulePriority(module) < 90

    /** 重启仅运行尚无定时跟踪的模块，唤醒节点随其余立即任务一起保留。 */
    fun filterNodesForRestartFlow(
        nodes: List<TaskChainNode>,
        activeItems: List<RegularCountdownItem>,
    ): List<TaskChainNode> {
        val modules = activeItems.mapTo(HashSet()) { it.module }
        return nodes.filter { node ->
            node.enabled && when (node.config) {
                is RecruitConfig -> RegularCountdownModule.RECRUIT !in modules
                is InfrastConfig -> RegularCountdownModule.INFRAST !in modules
                is FightConfig -> RegularCountdownModule.FIGHT !in modules
                is MallConfig -> RegularCountdownModule.MALL !in modules
                is AwardConfig -> RegularCountdownModule.AWARD !in modules
                else -> true
            }
        }
    }

    /** 已到期条目优先按业务权重，同权重再按原始时刻，避免旧的低优任务挡住公招。 */
    fun nextDue(items: List<RegularCountdownItem>, nowMs: Long): RegularCountdownItem? =
        items.filter { it.triggerAtMs <= nowMs }
            .minWithOrNull(compareBy<RegularCountdownItem> { modulePriority(it.module) }.thenBy { it.triggerAtMs })
}
