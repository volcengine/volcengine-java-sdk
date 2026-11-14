#!/usr/bin/env python3
"""发布前 POM 元数据卡点。

遍历根 POM 与全部子模块 POM，校验：
1. XML 良构；
2. 字面包含指向官方 GitHub 仓库的 <url>（禁止 API 端点 open.volcengineapi.com
   与数字 ID 文档地址）；
3. <scm> 字面包含 git connection。
任一不过退出 1。修复：python3 scripts/sync_pom_metadata.py（子模块），
根 POM 手工维护。
"""

import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
NS = "{http://maven.apache.org/POM/4.0.0}"
EXPECTED_REPO = "https://github.com/volcengine/volcengine-java-sdk"
FORBIDDEN_URL_PARTS = ("open.volcengineapi.com", "/docs/")


def all_poms():
    poms = [ROOT / "pom.xml"]
    poms.extend(
        path / "pom.xml"
        for path in sorted(ROOT.iterdir())
        if path.is_dir() and path.name.startswith("volcengine-java-sdk-")
        and (path / "pom.xml").is_file()
    )
    return poms


def check_one(pom_path, errors):
    rel = pom_path.relative_to(ROOT)
    try:
        tree = ET.parse(pom_path)
    except ET.ParseError as exc:
        errors.append("{}: malformed XML: {}".format(rel, exc))
        return

    project = tree.getroot()
    url = project.find(NS + "url")
    if url is None or not (url.text or "").strip():
        errors.append("{}: missing <url>".format(rel))
    else:
        value = url.text.strip()
        if any(part in value for part in FORBIDDEN_URL_PARTS):
            errors.append("{}: forbidden <url> value: {}".format(rel, value))
        elif value != EXPECTED_REPO:
            errors.append(
                "{}: <url> must be {} (got {})".format(rel, EXPECTED_REPO, value)
            )

    scm = project.find(NS + "scm")
    connection = scm.find(NS + "connection") if scm is not None else None
    if connection is None or not (connection.text or "").strip().startswith(
        "scm:git:"
    ):
        errors.append("{}: missing <scm><connection>".format(rel))


def main():
    errors = []
    poms = all_poms()
    for pom_path in poms:
        check_one(pom_path, errors)
    if errors:
        print(
            "[pom-metadata-check] FAILED with {} issue(s) across {} POM(s):".format(
                len(errors), len(poms)
            ),
            file=sys.stderr,
        )
        for issue in errors:
            print("  - {}".format(issue), file=sys.stderr)
        return 1
    print("[pom-metadata-check] OK: {} POM(s)".format(len(poms)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
