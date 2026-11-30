#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""
场景工作台状态色静态门禁（P5，可执行检查）。

规则：
  1. sceneworkbench 模块内禁止硬编码 Compose 色值字面量 `Color(0x…)`；
  2. 禁止 `android.graphics.Color.*` 字面量（nativeCanvas 场景一律经语义 token 的
     `toArgb()` / token 常量换算）；
  3. 允许例外逐条登记在 tools/workbench_colors_baseline.txt（file:line:rule），
     baseline 收敛时清空即收紧全仓。

用法：python3 tools/check_workbench_colors.py
退出码 0=通过，1=存在违规（新增未登记字面量）。
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TARGET_DIR = ROOT / "app/src/main/java/dev/nymph/auto/ui/sceneworkbench"
BASELINE = ROOT / "tools/workbench_colors_baseline.txt"

RULE_COLOR_LITERAL = "color_literal"          # Color(0x…)
RULE_PLATFORM_COLOR = "platform_color"        # android.graphics.Color.*

PATTERNS = {
    RULE_COLOR_LITERAL: re.compile(r"\bColor\(0x[0-9A-Fa-f]{6,8}\)"),
    RULE_PLATFORM_COLOR: re.compile(r"android\.graphics\.Color\.[A-Z_]+"),
}

# token 换算出口（白名单文件级）：Theme.kt 的映射层允许出现字面量投影。
ALLOWED_FILES = {
    "app/src/main/java/dev/nymph/auto/ui/compose/Theme.kt",
}


def rel(p: Path) -> str:
    return p.relative_to(ROOT).as_posix()


def main() -> int:
    baseline_lines = set()
    if BASELINE.exists():
        for line in BASELINE.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if line and not line.startswith("#"):
                baseline_lines.add(line)

    violations = []
    for kt in sorted(TARGET_DIR.rglob("*.kt")):
        text = kt.read_text(encoding="utf-8")
        for i, line in enumerate(text.splitlines(), start=1):
            stripped = line.strip()
            if stripped.startswith("//") or stripped.startswith("*") or stripped.startswith("/*"):
                continue  # 注释中的示例不构成硬编码
            for rule, pat in PATTERNS.items():
                if pat.search(line):
                    entry = f"{rel(kt)}:{i}:{rule}"
                    if rel(kt) in ALLOWED_FILES or entry in baseline_lines:
                        continue
                    violations.append(entry)

    # baseline 中已失效的条目（文件/行已不存在）要求清理，防止 baseline 腐化。
    valid_entries = set()
    for kt in sorted(TARGET_DIR.rglob("*.kt")):
        text = kt.read_text(encoding="utf-8")
        for i, _ in enumerate(text.splitlines(), start=1):
            for rule in PATTERNS:
                valid_entries.add(f"{rel(kt)}:{i}:{rule}")
    stale = sorted(baseline_lines - valid_entries)

    if stale:
        print("[baseline-cleanup] 以下 baseline 条目已失效，请删除：")
        for s in stale:
            print("  -", s)

    if violations:
        print("[FAIL] 发现未登记的硬编码状态色（规则：色值必须绑定语义 token）：")
        for v in violations:
            print("  -", v)
        print("修复：改用 MaterialTheme.colorScheme.* 或 sceneStatusColors()；确需例外请登记 baseline。")
        return 1

    print("[PASS] sceneworkbench 模块无硬编码状态色；baseline 条目有效。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
