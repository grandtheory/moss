#!/usr/bin/env python3
"""ADR 编号：打印下一个空号，或检查指定编号是否已被占用。

扫描范围包括工作区与所有本地/远端分支里出现过的 docs/decisions/NNNN-*.md。
其他工作区未提交的文件、未 fetch 的远端分支、浅克隆历史都看不到，
所以定号前先确认没有并行改动；git 不可用时脚本直接失败，不当作空历史。
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DECISIONS = ROOT / "docs" / "decisions"
FILE_PATTERN = re.compile(r"docs/decisions/(\d{4})-[^/]*\.md$")
NAME_PATTERN = re.compile(r"^(\d{4})-[^/]*\.md$")


def numbers_in_working_tree() -> set[int]:
    if not DECISIONS.exists():
        return set()
    numbers = set()
    for path in DECISIONS.glob("*.md"):
        match = NAME_PATTERN.match(path.name)
        if match:
            numbers.add(int(match.group(1)))
    return numbers


def numbers_in_history() -> set[int]:
    result = subprocess.run(
        ["git", "-C", str(ROOT), "log", "--all", "--name-only", "--pretty=format:"],
        capture_output=True,
        text=True,
        check=False,
    )
    if result.returncode != 0:
        print("git 历史不可用，无法确认其他分支是否已占用编号", file=sys.stderr)
        raise SystemExit(2)
    numbers = set()
    for line in result.stdout.splitlines():
        match = FILE_PATTERN.search(line.strip())
        if match:
            numbers.add(int(match.group(1)))
    return numbers


def main() -> int:
    parser = argparse.ArgumentParser(description="ADR 编号检查")
    parser.add_argument("--claim", metavar="NNNN", help="检查这个四位编号是否已被占用")
    args = parser.parse_args()

    used = sorted(numbers_in_working_tree() | numbers_in_history())

    if args.claim is not None:
        if not re.fullmatch(r"\d{4}", args.claim):
            print(f"编号必须是四位数字: {args.claim}")
            return 2
        claimed = int(args.claim)
        if claimed in used:
            print(f"{claimed:04d} 已被占用")
            return 1
        print(f"{claimed:04d} 可用")
        return 0

    next_number = (max(used) + 1) if used else 1
    print(f"下一个 ADR 编号: {next_number:04d}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
