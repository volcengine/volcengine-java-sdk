#!/usr/bin/env python3
"""给全部子模块 POM 注入或同步显式 url/scm。

背景：子 POM 仅靠 parent 继承 url/scm，发布到 Maven Central 的制品 POM
不含字面字段，基线审计（与 Maven Central 检索）按缺失计。本脚本以根
pom.xml 的 <url>/<scm> 为单一事实源，同步写入每个子 POM，使发布制品自描述。

幂等：已与根 POM 完全一致的 POM 跳过；缺失或失配时原地更新 <url>/<scm>，
其余内容逐字节不动。
"""

import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
NS = "{http://maven.apache.org/POM/4.0.0}"
TOP_URL_RE = re.compile(r"(?ms)^    <url>.*?</url>")
TOP_SCM_RE = re.compile(r"(?ms)^    <scm>.*?</scm>")


def load_root_metadata():
    root = ET.parse(ROOT / "pom.xml").getroot()
    repo_url = (root.findtext(NS + "url") or "").strip()
    scm = root.find(NS + "scm")
    scm_url = (scm.findtext(NS + "url") or "").strip() if scm is not None else ""
    scm_conn = (scm.findtext(NS + "connection") or "").strip() if scm is not None else ""
    scm_dev = (
        (scm.findtext(NS + "developerConnection") or "").strip()
        if scm is not None
        else ""
    )
    if not all((repo_url, scm_url, scm_conn, scm_dev)):
        raise SystemExit("pom.xml: missing <url> or <scm> fields in root POM")
    return {
        "repo_url": repo_url,
        "scm_url": scm_url,
        "scm_conn": scm_conn,
        "scm_dev": scm_dev,
    }


def child_poms():
    return sorted(
        path / "pom.xml"
        for path in ROOT.iterdir()
        if path.is_dir() and path.name.startswith("volcengine-java-sdk-")
        and (path / "pom.xml").is_file()
    )


def matches_expected(project, meta):
    url = project.find(NS + "url")
    scm = project.find(NS + "scm")
    if url is None or scm is None:
        return False
    return (
        (url.text or "").strip() == meta["repo_url"]
        and (scm.findtext(NS + "url") or "").strip() == meta["scm_url"]
        and (scm.findtext(NS + "connection") or "").strip() == meta["scm_conn"]
        and (scm.findtext(NS + "developerConnection") or "").strip() == meta["scm_dev"]
        and len(list(scm)) == 3
    )


def sync_one(pom_path, meta):
    text = pom_path.read_text(encoding="utf-8")
    try:
        project = ET.fromstring(text)
    except ET.ParseError as exc:
        raise SystemExit("{}: malformed XML: {}".format(pom_path, exc))

    if matches_expected(project, meta):
        return "skipped"

    url_block = "    <url>{repo_url}</url>".format(**meta)
    scm_block = (
        "    <scm>\n"
        "        <url>{scm_url}</url>\n"
        "        <connection>{scm_conn}</connection>\n"
        "        <developerConnection>{scm_dev}</developerConnection>\n"
        "    </scm>"
    ).format(**meta)

    has_url = project.find(NS + "url") is not None
    has_scm = project.find(NS + "scm") is not None
    updated = text

    if has_url:
        updated, count = TOP_URL_RE.subn(lambda _: url_block, updated, count=1)
        if count != 1:
            raise SystemExit("{}: failed to locate top-level <url> block".format(pom_path))
    if has_scm:
        updated, count = TOP_SCM_RE.subn(lambda _: scm_block, updated, count=1)
        if count != 1:
            raise SystemExit("{}: failed to locate top-level <scm> block".format(pom_path))

    if not has_url and not has_scm:
        anchor = "</description>\n"
        if updated.count(anchor) != 1:
            raise SystemExit(
                "{}: unexpected POM layout (single description anchor missing)".format(
                    pom_path
                )
            )
        updated = updated.replace(
            anchor, anchor + url_block + "\n" + scm_block + "\n", 1
        )
    elif not has_url:
        anchor = "</description>\n"
        if updated.count(anchor) != 1:
            raise SystemExit(
                "{}: unexpected POM layout (single description anchor missing)".format(
                    pom_path
                )
            )
        updated = updated.replace(anchor, anchor + url_block + "\n", 1)
    elif not has_scm:
        anchor = url_block + "\n"
        if updated.count(anchor) != 1:
            raise SystemExit(
                "{}: unexpected POM layout (single top-level <url> anchor missing)".format(
                    pom_path
                )
            )
        updated = updated.replace(anchor, anchor + scm_block + "\n", 1)

    verified = ET.fromstring(updated)
    if not matches_expected(verified, meta):
        raise SystemExit("{}: post-sync verification failed".format(pom_path))

    pom_path.write_text(updated, encoding="utf-8")
    return "updated"


def main():
    meta = load_root_metadata()
    poms = child_poms()
    counts = {"updated": 0, "skipped": 0}
    for pom_path in poms:
        counts[sync_one(pom_path, meta)] += 1
    print(
        "[sync-pom] updated {updated}, already in sync {skipped}, "
        "total {total}".format(total=len(poms), **counts)
    )


if __name__ == "__main__":
    sys.exit(main())
