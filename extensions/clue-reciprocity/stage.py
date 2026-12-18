#!/usr/bin/env python3
"""将礼尚往来扩展接入临时 MaaMeow 与 MaaCore 源码副本，默认仅预览。"""

import argparse
import os
import shutil
from pathlib import Path


HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
PACKAGE = Path("app/src/main/java/com/aliothmoon/maameow")
CORE_TASKS = Path("src/MaaCore/Task")
ABI_MACHINE = {"arm64-v8a": 183, "x86_64": 62}


def replace_once(text, old, new, path):
    """要求唯一接入点，避免上游结构变化后误替换多处。"""
    if text.count(old) != 1:
        raise ValueError(f"Expected one integration point in {path}: {old.splitlines()[0]}")
    return text.replace(old, new, 1)


def plan_app(root):
    """仅接入一键长草的原基建面板；定期除草保留独立面板与配置。"""
    config_path = root / PACKAGE / "presentation/view/panel/ConfigurationPanel.kt"
    panel_path = root / PACKAGE / "presentation/view/panel/InfrastConfigPanel.kt"
    analyze_path = root / PACKAGE / "domain/usecase/AnalyzeTaskChainUseCase.kt"
    already_staged = (
        "reciprocityClientType = clientType" in config_path.read_text(),
        "extension.ClueReciprocitySetting(" in panel_path.read_text()
        and "rememberClueReciprocityEnabled(" in panel_path.read_text(),
        "extension.ClueReciprocity.taskParams(" in analyze_path.read_text(),
    )
    if all(already_staged):
        return {}
    if any(already_staged):
        raise ValueError("Incomplete app hooks. Use a fresh MaaMeow staging tree.")
    changes = {}
    changes[config_path] = replace_once(
        config_path.read_text(),
        "} else InfrastConfigPanel(\n                            config = cfg, onConfigChange = onConfigChange",
        """} else InfrastConfigPanel(
                            config = cfg, onConfigChange = onConfigChange,
                            reciprocityTaskId = selectedNode.id, reciprocityClientType = clientType""",
        config_path,
    )
    panel = patch_reciprocity_setting(panel_path)
    panel = patch_clue_exchange(panel, panel_path)
    panel = patch_clue_send(panel, panel_path)
    changes[panel_path] = panel
    changes[analyze_path] = replace_once(
        analyze_path.read_text(),
        "task.copy(slot = TaskSlot(node.id, index))",
        """com.aliothmoon.maameow.extension.ClueReciprocity.taskParams(
                    node.config, node.id, runProfileId, clientType, task
                ).copy(slot = TaskSlot(node.id, index))""",
        analyze_path,
    )
    return changes


def patch_reciprocity_setting(panel_path):
    """注入礼尚往来开关及其响应式状态，不改原始源码树。"""
    panel = replace_once(
        panel_path.read_text(),
        "config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit, modifier: Modifier = Modifier",
        'config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit, modifier: Modifier = Modifier,\n'
        '    reciprocityTaskId: String? = null, reciprocityClientType: String = ""',
        panel_path,
    )
    panel = replace_once(
        panel,
        "        val coroutineScope = rememberCoroutineScope()",
        "        val coroutineScope = rememberCoroutineScope()\n"
        "        val reciprocityActive = com.aliothmoon.maameow.extension.rememberClueReciprocityEnabled(\n"
        "            reciprocityTaskId, reciprocityClientType\n"
        "        )",
        panel_path,
    )
    panel = replace_once(
        panel,
        "                            item {\n"
        "                                ReceptionClueExchangeSection(config, onConfigChange)\n"
        "                            }\n"
        "                            item {\n"
        "                                ReceptionSendClueSection(config, onConfigChange)\n"
        "                            }",
        "                            item {\n"
        "                                ReceptionClueExchangeSection(config, onConfigChange, enabled = !reciprocityActive)\n"
        "                            }\n"
        "                            item {\n"
        "                                ReceptionSendClueSection(config, onConfigChange, enabled = !reciprocityActive)\n"
        "                            }\n"
        "                            if (reciprocityTaskId != null) {\n"
        "                                item {\n"
        "                                    com.aliothmoon.maameow.extension.ClueReciprocitySetting(\n"
        "                                        reciprocityTaskId, reciprocityClientType\n"
        "                                    )\n"
        "                                }\n"
        "                            }",
        panel_path,
    )
    return panel


def patch_clue_exchange(panel, panel_path):
    """礼尚往来开启时禁用原有线索交流，避免两条流程同时运行。"""
    panel = replace_once(
        panel,
        "private fun ReceptionClueExchangeSection(\n"
        "    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit\n"
        ") {\n"
        "    Row(\n"
        "        modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top\n"
        "    ) {\n"
        "        Checkbox(\n"
        "            checked = config.receptionClueExchange,\n"
        "            onCheckedChange = { onConfigChange(config.copy(receptionClueExchange = it)) },\n"
        "            modifier = Modifier.size(20.dp)\n"
        "        )\n"
        "        Spacer(modifier = Modifier.width(8.dp))\n"
        "        Text(\n"
        "            text = stringResource(R.string.panel_infrast_reception_clue_exchange),\n"
        "            style = MaterialTheme.typography.bodyMedium,\n"
        "            lineHeight = MaterialTheme.typography.bodyMedium.lineHeight\n"
        "        )\n"
        "    }\n"
        "}",
        "private fun ReceptionClueExchangeSection(\n"
        "    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit, enabled: Boolean = true\n"
        ") {\n"
        "    Row(\n"
        "        modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top\n"
        "    ) {\n"
        "        Checkbox(\n"
        "            checked = config.receptionClueExchange,\n"
        "            onCheckedChange = { if (enabled) onConfigChange(config.copy(receptionClueExchange = it)) },\n"
        "            enabled = enabled,\n"
        "            modifier = Modifier.size(20.dp)\n"
        "        )\n"
        "        Spacer(modifier = Modifier.width(8.dp))\n"
        "        Text(\n"
        "            text = stringResource(R.string.panel_infrast_reception_clue_exchange),\n"
        "            style = MaterialTheme.typography.bodyMedium,\n"
        "            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),\n"
        "            lineHeight = MaterialTheme.typography.bodyMedium.lineHeight\n"
        "        )\n"
        "    }\n"
        "}",
        panel_path,
    )
    return panel


def patch_clue_send(panel, panel_path):
    """礼尚往来开启时禁用原有赠送入口，保留收取信用。"""
    panel = replace_once(
        panel,
        "private fun ReceptionSendClueSection(\n"
        "    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit\n"
        ") {\n"
        "    Row(\n"
        "        modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top\n"
        "    ) {\n"
        "        Checkbox(\n"
        "            checked = config.receptionSendClue,\n"
        "            onCheckedChange = { onConfigChange(config.copy(receptionSendClue = it)) },\n"
        "            modifier = Modifier.size(20.dp)\n"
        "        )\n"
        "        Spacer(modifier = Modifier.width(8.dp))\n"
        "        Text(\n"
        "            text = stringResource(R.string.panel_infrast_reception_send_clue),\n"
        "            style = MaterialTheme.typography.bodyMedium,\n"
        "            lineHeight = MaterialTheme.typography.bodyMedium.lineHeight\n"
        "        )\n"
        "    }\n"
        "}",
        "private fun ReceptionSendClueSection(\n"
        "    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit, enabled: Boolean = true\n"
        ") {\n"
        "    Row(\n"
        "        modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top\n"
        "    ) {\n"
        "        Checkbox(\n"
        "            checked = config.receptionSendClue,\n"
        "            onCheckedChange = { if (enabled) onConfigChange(config.copy(receptionSendClue = it)) },\n"
        "            enabled = enabled,\n"
        "            modifier = Modifier.size(20.dp)\n"
        "        )\n"
        "        Spacer(modifier = Modifier.width(8.dp))\n"
        "        Text(\n"
        "            text = stringResource(R.string.panel_infrast_reception_send_clue),\n"
        "            style = MaterialTheme.typography.bodyMedium,\n"
        "            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),\n"
        "            lineHeight = MaterialTheme.typography.bodyMedium.lineHeight\n"
        "        )\n"
        "    }\n"
        "}",
        panel_path,
    )
    return panel


def plan_core(root):
    """生成 Core 接入补丁；任一入口不匹配即停止，不猜测上游结构。"""
    reception = root / CORE_TASKS / "Infrast/InfrastReceptionTask.cpp"
    header = reception.with_suffix(".h")
    interface = root / CORE_TASKS / "Interface/InfrastTask.cpp"
    startup = root / CORE_TASKS / "Interface/StartUpTask.cpp"
    already_staged = (
        '#include "Pylinx/ClueReciprocityTask.h"' in reception.read_text(),
        "set_clue_reciprocity_config(" in header.read_text(),
        "set_clue_reciprocity_config(" in interface.read_text(),
        "PlayerIdCapturePlugin" in startup.read_text(),
    )
    if all(already_staged):
        return {}
    if any(already_staged):
        raise ValueError("Incomplete native hooks. Use a fresh MaaCore staging tree.")
    source = replace_once(
        reception.read_text(), '#include "InfrastReceptionTask.h"',
        '#include "InfrastReceptionTask.h"\n#include "Pylinx/ClueReciprocityTask.h"', reception
    )
    start = source.index("    get_friend_clue();\n")
    end = source.index("    // 线索交流关闭时", start)
    stock_path = source[start:end].rstrip()
    native_hook = """    if (!m_clue_reciprocity_key.empty()) {
        const bool clue_steps_complete = clue_reciprocity::ClueReciprocityTask(*this).run(
            m_clue_reciprocity_key,
            m_clue_reciprocity_client,
            m_clue_reciprocity_epoch,
            [this] { return get_self_clue(); });
        if (need_exit()) {
            return false;
        }
        if (!clue_steps_complete) {
            Log.warn("PylinxClueReciprocity", "clue step stopped; not reentering reception");
            return true;
        }
        set_product("General");
        if (!m_skip_shift && !shift() && !need_exit()) {
            discard_pending_selection();
            Log.warn("PylinxClueReciprocity", "staff selection incomplete; not rerunning clues");
        }
        return !need_exit();
    }
    else {
""" + "\n".join("    " + line if line else "" for line in stock_path.splitlines()) + "\n    }\n\n"
    return {
        reception: source[:start] + native_hook + source[end:],
        header: patch_core_header(header),
        interface: patch_core_interface(interface),
        startup: patch_core_startup(startup),
    }


def patch_core_startup(startup):
    """将账号捕获插件挂到唤醒流程，在离开登录页前识别。"""
    startup_src = replace_once(
        startup.read_text(),
        '#include "Task/ProcessTask.h"',
        '#include "Task/ProcessTask.h"\n#include "Task/Infrast/Pylinx/ClueReciprocityPlayerStore.h"',
        startup,
    )
    return replace_once(
        startup_src,
        "m_account_switch_task_ptr->set_retry_times(0);",
        "m_account_switch_task_ptr->set_retry_times(0);\n"
        "    m_start_up_task_ptr->register_plugin<clue_reciprocity::PlayerIdCapturePlugin>();",
        startup,
    )


def patch_core_interface(interface):
    """基建入口仅传递礼尚往来配置，不在首页捕获账号。"""
    return replace_once(
        interface.read_text(),
        "    m_reception_task_ptr->set_send_clue(reception_send_clue);",
        "    m_reception_task_ptr->set_send_clue(reception_send_clue);\n"
        "    m_reception_task_ptr->set_clue_reciprocity_config(\n"
        '        params.get("reception_clue_reciprocity", std::string {}),\n'
        '        params.get("reception_clue_reciprocity_client", std::string {}),\n'
        '        params.get("reception_clue_reciprocity_epoch", 0LL));',
        interface,
    )


def patch_core_header(header):
    """为接待室任务增加账号配置及对应存储字段。"""
    return replace_once(
        header.read_text(), "protected:\n",
        "    void set_clue_reciprocity_config(std::string key, std::string client, long long epoch)\n"
        "    {\n"
        "        m_clue_reciprocity_key = std::move(key);\n"
        "        m_clue_reciprocity_client = std::move(client);\n"
        "        m_clue_reciprocity_epoch = epoch;\n"
        "    }\n\n"
        "protected:\n", header,
    ).replace(
        "    bool m_receive_message_board",
        "    std::string m_clue_reciprocity_key;\n"
        "    std::string m_clue_reciprocity_client;\n"
        "    long long m_clue_reciprocity_epoch = 0;\n"
        "    bool m_receive_message_board",
        1,
    )



def install_core(app, abi, library):
    """校验架构与扩展标记后复制到暂存树，不直接改写当前安装包。"""
    data = library.read_bytes()
    if (
        data[:6] != b"\x7fELF\x02\x01"
        or int.from_bytes(data[18:20], "little") != ABI_MACHINE[abi]
        or b"PylinxClueReciprocity" not in data
    ):
        raise ValueError(f"{library} is not a reciprocity-enabled {abi} MaaCore library")
    destination = app / "app/src/main/jniLibs" / abi / "libMaaCore.so"
    if not destination.is_file():
        raise ValueError("Run the app's standard MaaCore resource deployment in the staged tree first.")
    shutil.copyfile(library, destination)
    marker = app / f"app/src/main/assets/pylinx/clue-reciprocity-{abi}"
    marker.parent.mkdir(parents=True, exist_ok=True)
    marker.write_text("1\n")


def main():
    """校验临时树边界并执行预览或显式应用，资源同步覆盖三种语言。"""
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--app-tree", type=Path, required=True)
    cli.add_argument("--core-tree", type=Path)
    cli.add_argument("--install-core", nargs=2, metavar=("ABI", "LIBMAACORE"))
    cli.add_argument("--apply", action="store_true")
    cli.add_argument("--ci-checkout", action="store_true", help="Allow staging directly in a GitHub Actions checkout")
    args = cli.parse_args()
    app = args.app_tree.resolve()
    is_ci_checkout = (
        args.ci_checkout
        and os.environ.get("GITHUB_ACTIONS") == "true"
        and app == Path(os.environ["GITHUB_WORKSPACE"]).resolve()
    )
    if (app == REPO and not is_ci_checkout) or (args.core_tree and args.core_tree.resolve() == app):
        cli.error("Use separate staging trees. The source branch will not be rewritten.")
    if args.install_core:
        abi, library = args.install_core
        if args.core_tree or abi not in ABI_MACHINE or not args.apply:
            cli.error("--install-core requires --apply, a supported ABI, and no --core-tree")
        install_core(app, abi, Path(library))
        return

    plan = plan_app(app)
    if args.core_tree:
        plan.update(plan_core(args.core_tree))
    for path, content in plan.items():
        print(path)
        if args.apply:
            path.write_text(content)
    if args.apply:
        for relative in [
            PACKAGE / "extension/ClueReciprocity.kt",
            Path("app/src/main/res/values/pylinx_clue_reciprocity.xml"),
            Path("app/src/main/res/values-en/pylinx_clue_reciprocity.xml"),
            Path("app/src/main/res/values-ko/pylinx_clue_reciprocity.xml"),
        ]:
            destination = app / relative
            if app != REPO:
                destination.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(REPO / relative, destination)
        if args.core_tree:
            shutil.copytree(HERE / "core", args.core_tree / CORE_TASKS / "Infrast/Pylinx", dirs_exist_ok=True)


if __name__ == "__main__":
    main()
