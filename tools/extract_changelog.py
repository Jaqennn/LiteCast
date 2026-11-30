#!/usr/bin/env python3
"""Extract a version section from CHANGELOG.md and render GitHub Release notes."""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path


def extract_section(changelog_text: str, version: str) -> str:
    """Return the markdown body under `## <version>` (without the heading line)."""
    escaped = re.escape(version)
    header_re = re.compile(
        rf"^##\s+(?:\[?v?{escaped}\]?)(?:\s|$|—|-|\()",
        re.IGNORECASE,
    )
    lines = changelog_text.splitlines()
    start_idx = None
    for idx, line in enumerate(lines):
        if header_re.match(line.strip()):
            start_idx = idx + 1
            break
    if start_idx is None:
        raise ValueError(f'Section "## {version}" not found in CHANGELOG.md')

    end_idx = len(lines)
    for idx in range(start_idx, len(lines)):
        if re.match(r"^##\s+", lines[idx]):
            end_idx = idx
            break

    body = "\n".join(lines[start_idx:end_idx]).strip()
    if not body:
        raise ValueError(f'Section "## {version}" in CHANGELOG.md is empty')
    return body


def render_release_notes(
    changelog_text: str,
    version: str,
    version_code: str,
    repo: str = "Jaqennn/LiteCast",
) -> str:
    section = extract_section(changelog_text, version)
    header = (
        f"# 轻投 {version}\n\n"
        f"**[下载 LiteCast.apk](https://github.com/{repo}/releases/download/v{version}/LiteCast.apk)**\n\n"
        f"沿用原正式签名，版本号 {version_code}，可直接覆盖此前正式版，保留所有设置。"
        "支持 Android 5.0 及以上，包含 ARM32 与 ARM64。"
    )
    return f"{header}\n\n{section}\n"


def _self_test() -> None:
    sample = (
        "# 更新日志\n\n"
        "## 0.2.8\n\n"
        "- **问题现象**：测试现象\n"
        "- **涉及机型与系统**：Sony Android 8.0\n"
        "- **解决方式**：测试修复\n\n"
        "## 0.2.7\n\n"
        "- 旧版本内容\n"
    )
    extracted = extract_section(sample, "0.2.8")
    assert "测试现象" in extracted and "旧版本内容" not in extracted
    rendered = render_release_notes(sample, "0.2.8", "14")
    assert "# 轻投 0.2.8" in rendered
    assert "releases/download/v0.2.8/LiteCast.apk" in rendered
    assert "版本号 14" in rendered
    try:
        extract_section(sample, "9.9.9")
    except ValueError:
        pass
    else:
        raise AssertionError("Expected ValueError for missing version")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("changelog", nargs="?", default="CHANGELOG.md")
    parser.add_argument("version", nargs="?")
    parser.add_argument("version_code", nargs="?", default="")
    parser.add_argument("--repo", default="Jaqennn/LiteCast")
    parser.add_argument("--output", "-o", help="Write rendered notes to file instead of stdout")
    parser.add_argument("--self-test", action="store_true", help="Run built-in unit checks")
    args = parser.parse_args()

    if args.self_test:
        _self_test()
        print("extract_changelog.py self-test OK")
        return 0

    if not args.version:
        parser.error("version is required unless --self-test is given")

    text = Path(args.changelog).read_text(encoding="utf-8")
    try:
        rendered = render_release_notes(text, args.version, args.version_code, repo=args.repo)
    except ValueError as exc:
        print(f"::error::{exc}", file=sys.stderr)
        return 1

    if args.output:
        Path(args.output).write_text(rendered, encoding="utf-8")
    else:
        sys.stdout.write(rendered)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
