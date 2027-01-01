#!/usr/bin/env python3
"""将已验收的定期除草内核接入临时 MaaCore，缺失或半注入时停止。"""

import argparse
import shutil
import subprocess
from pathlib import Path

HERE = Path(__file__).resolve().parent
CORE_TASKS = Path("src/MaaCore/Task/Infrast/Pylinx")
REQUIRED_MARKERS = (
    b"PylinxClueReciprocity", b"scheduled_shift_mode", b"RegularInfrastShiftResult",
    b"drone_assist", b"harvest_only", b"scan_drone_products", b"RegularRecruitCountdowns",
    b"InfrastTeamScanTask", b"orundum_exact", b"shift_evidence_version", b"MallPackCountdown",
    b"RoguelikeExitTask",
)


def verify_library(path):
    """能力检查针对真实编译产物；不能用礼尚往来单一标记代替全部定制功能。"""
    data = path.read_bytes()
    if data[:6] != b"\x7fELF\x02\x01" or int.from_bytes(data[18:20], "little") != 183:
        raise ValueError(f"Not an ARM64 MaaCore library: {path}")
    missing = [marker.decode() for marker in REQUIRED_MARKERS if marker not in data]
    if missing:
        raise ValueError(f"Incomplete custom MaaCore, missing capabilities: {missing}")
    print("Complete custom ARM64 MaaCore capabilities verified")


def patch_check(root, reverse=False):
    """只检查当前礼尚往来基线上补丁能否完整应用，不自动修复冲突。"""
    args = ["git", "-C", str(root), "apply", "--check"]
    if reverse:
        args.append("--reverse")
    return subprocess.run(args + [str(HERE / "core.patch")], capture_output=True, text=True)


def stage_core(root, apply):
    """首次接入必须整组成功；已接入时还核对源文件，避免陈旧或残缺副本。"""
    root = root.resolve()
    files = sorted((HERE / "core").glob("*"))
    if not (root / ".git").exists():
        raise ValueError("Use a temporary MaaCore Git checkout")
    staged = patch_check(root, reverse=True).returncode == 0
    if staged:
        for source in files:
            target = root / CORE_TASKS / source.name
            if not target.is_file() or source.read_bytes() != target.read_bytes():
                raise ValueError(f"Incomplete or outdated regular Core source: {target}")
        print("Regular Core already staged, no changes")
        return
    check = patch_check(root)
    if check.returncode:
        raise ValueError("Regular Core integration changed or is partial:\n" + check.stderr)
    for source in files:
        target = root / CORE_TASKS / source.name
        if target.exists() and target.read_bytes() != source.read_bytes():
            raise ValueError(f"Refusing to overwrite a different Core source: {target}")
    if apply:
        subprocess.run(["git", "-C", str(root), "apply", str(HERE / "core.patch")], check=True)
        for source in files:
            target = root / CORE_TASKS / source.name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, target)
    print("Regular Core integration " + ("applied" if apply else "verified without changes"))


def main():
    """源码接入和编译产物检查分开执行；所有写入都要求显式传入 --apply。"""
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--core-tree", type=Path)
    mode.add_argument("--library", type=Path)
    parser.add_argument("--apply", action="store_true")
    args = parser.parse_args()
    if args.library:
        verify_library(args.library)
    else:
        stage_core(args.core_tree, args.apply)


if __name__ == "__main__":
    main()
