#!/usr/bin/env python3
"""检查 Markdown 里的相对链接是否指向存在的文件。

范围：仓库根 *.md、docs/、.dev-sop/、.github/、core/、deploy/、services/ 下的 .md。
支持内联链接（可带 title）与引用式定义；跳过围栏代码（``` 与 ~~~）、
缩进代码、行内代码，以及 http(s)/mailto/tel/data 与页内锚点。
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
INLINE_LINK = re.compile(r"\[[^\]]*\]\(\s*<?([^)\s>]+)>?(?:\s+\"[^\"]*\")?\s*\)")
REF_DEF = re.compile(r"^\s{0,3}\[([^\]]+)\]:\s*<?(\S+?)>?(?:\s+.*)?$")
INLINE_CODE = re.compile(r"`[^`]*`")
SKIP_PREFIXES = ("http://", "https://", "mailto:", "tel:", "data:", "#")


def markdown_files() -> list[Path]:
    files = list(ROOT.glob("*.md"))
    for folder in ("docs", ".dev-sop", ".github", "core", "deploy", "services"):
        base = ROOT / folder
        if base.exists():
            files.extend(base.rglob("*.md"))
    return sorted({path for path in files if path.is_file()})


def resolve(path: Path, number: int, target: str) -> list[str]:
    if target.startswith(SKIP_PREFIXES):
        return []
    file_part = target.split("#", 1)[0]
    if not file_part:
        return []
    if (path.parent / file_part).resolve().exists():
        return []
    return [f"{path.relative_to(ROOT)}:{number} -> {file_part}"]


def check(path: Path) -> list[str]:
    problems: list[str] = []
    in_fence: str | None = None
    for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        stripped = line.lstrip()
        if in_fence is not None:
            if stripped.startswith(in_fence):
                in_fence = None
            continue
        if stripped.startswith("```") or stripped.startswith("~~~"):
            in_fence = "```" if stripped.startswith("```") else "~~~"
            continue
        if line.startswith("    ") or line.startswith("\t"):
            continue

        code_free = INLINE_CODE.sub("", line)
        definition = REF_DEF.match(code_free)
        if definition:
            problems.extend(resolve(path, number, definition.group(2)))
            continue
        for target in INLINE_LINK.findall(code_free):
            problems.extend(resolve(path, number, target))
    return problems


def main() -> int:
    problems = [problem for path in markdown_files() for problem in check(path)]
    if problems:
        print("文档断链:")
        print("\n".join(problems))
        return 1
    print("文档链接检查通过")
    return 0


if __name__ == "__main__":
    sys.exit(main())
