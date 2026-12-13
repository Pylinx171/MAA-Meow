# 定期除草原生内核接入

本目录保存已在本机定制 MaaCore 使用的队伍扫描、定时换班、宿舍补位、无人机与公招回调接入。上游基线为 MaaCore `v6.23.2` / `7980fa9260dd472e4c66098ba2366919986f1e25`。

`core.patch` 必须在现有 `extensions/clue-reciprocity/stage.py --apply` 之后应用；不直接修改本机长期使用的 Core 缓存。接入点缺失、部分应用、陈旧源码均停止，不做模糊匹配。

```sh
python3 extensions/regular-core/stage.py --core-tree <临时Core树>
python3 extensions/regular-core/stage.py --core-tree <临时Core树> --apply
python3 extensions/regular-core/stage.py --library <实际编译的libMaaCore.so>
```

最终 APK 在 `extensions/pylinx-release/pipeline.py` 重新核对同一组必需能力，避免只包含礼尚往来却遗漏定期功能。标记检查只是接入完整性检查，不能替代 K60 的实际队伍扫描、收菜、加速、换班和公招回调验收。

换班实现仅拆分文件和原流程内的辅助步骤，坐标、识别阈值、队列顺序及回调时序沿用原实现；资源与上游原生依赖保持原版本。`InfrastScheduledShiftTask.cpp` 负责规划/分派，`InfrastScheduledShiftInteractions.cpp` 负责既有交互/扫描。
