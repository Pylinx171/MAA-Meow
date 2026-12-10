package com.aliothmoon.maameow.maa.task

import com.aliothmoon.maameow.utils.i18n.UiText

/** AsstAppendTask 票根；[slot] 由 Analyze 注入，链外路径为 null。 */
data class MaaTaskParams(
    val type: MaaTaskType,
    val params: String,
    val slot: TaskSlot? = null,
    val logName: UiText? = null,
    /** 仓库识别完成后、基建启动前，按同一配置档的新库存重算安全参数。 */
    val afterDepotParams: (() -> String)? = null,
)
