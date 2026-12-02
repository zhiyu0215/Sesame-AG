#!/usr/bin/env python3
"""把提交列表整理成 Release 说明用的精简条目。

用法：
    git log --pretty=format:'%s' <range> | python3 customizations/ci/format_changes.py \
        [--limit 12] [--empty "无改动"]

规则：
  - 去掉行首短哈希与行尾「[skip ci]」
  - 过滤杂项提交（merge/revert/chore/ci/build/style/test/docs/wip/release）
  - 按原顺序去重
  - 单条超过 72 字截断并以「…」结尾（按字符截断，不会切坏中文）
  - 超过 --limit 条时追加「… 等共 N 项」
  - 无有效条目时输出 --empty 指定的兜底文案
"""
import argparse
import re
import sys

# 杂项提交：对使用者没有参考价值，不进入构建说明
NOISE = re.compile(
    r"^(merge|revert|chore|ci|build|style|test|docs|doc|wip|release)(\(|:|!|\s|$)",
    re.IGNORECASE,
)
HASH_PREFIX = re.compile(r"^[0-9a-f]{7,40}\s+")
SKIP_CI = re.compile(r"\s*\[skip ci\]\s*$", re.IGNORECASE)
MAX_LEN = 72


def clean(line: str) -> str:
    """去掉哈希前缀与 [skip ci] 后缀。"""
    text = HASH_PREFIX.sub("", line.strip())
    return SKIP_CI.sub("", text).strip()


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--limit", type=int, default=12, help="最多显示的条目数")
    parser.add_argument("--empty", default="无代码改动", help="无有效条目时的兜底文案")
    args = parser.parse_args()

    entries: list[str] = []
    seen: set[str] = set()
    for raw in sys.stdin:
        text = clean(raw)
        if not text or NOISE.match(text) or text in seen:
            continue
        seen.add(text)
        entries.append(text[:MAX_LEN] + "…" if len(text) > MAX_LEN else text)

    if not entries:
        print(f"- {args.empty}")
        return 0

    for text in entries[: args.limit]:
        print(f"- {text}")
    if len(entries) > args.limit:
        print(f"- … 等共 {len(entries)} 项")
    return 0


if __name__ == "__main__":
    sys.exit(main())
