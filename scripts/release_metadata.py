#!/usr/bin/env python3
"""Release metadata helpers for Discord-Bot container and GitHub Release workflows."""

from __future__ import annotations

import argparse
import json
import re
import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable

STABLE_TAG_RE = re.compile(r"^v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$")
PRERELEASE_TAG_RE = re.compile(
    r"^v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)-rc\.([1-9][0-9]*)$"
)
DIGEST_RE = re.compile(r"^sha256:[0-9a-f]{64}$")
METADATA_START = "<!-- container-image-metadata:start -->"
METADATA_END = "<!-- container-image-metadata:end -->"
MAVEN_NS = {"m": "http://maven.apache.org/POM/4.0.0"}
REQUIRED_PLATFORMS = ("linux/amd64", "linux/arm64")


@dataclass(frozen=True, order=True)
class ParsedTag:
    sort_key: tuple[int, int, int, int, int]
    raw: str
    kind: str  # "stable" or "prerelease"
    version: str  # without leading "v"
    base_version: str  # X.Y.Z without -rc.N
    rc: int | None


def parse_tag(tag: str) -> ParsedTag:
    raw = tag.strip()
    stable = STABLE_TAG_RE.match(raw)
    if stable:
        major, minor, patch = (int(part) for part in stable.groups())
        base = f"{major}.{minor}.{patch}"
        return ParsedTag(
            sort_key=(major, minor, patch, 1, 0),
            raw=raw,
            kind="stable",
            version=base,
            base_version=base,
            rc=None,
        )

    prerelease = PRERELEASE_TAG_RE.match(raw)
    if prerelease:
        major, minor, patch, rc = (int(part) for part in prerelease.groups())
        base = f"{major}.{minor}.{patch}"
        return ParsedTag(
            sort_key=(major, minor, patch, 0, rc),
            raw=raw,
            kind="prerelease",
            version=f"{base}-rc.{rc}",
            base_version=base,
            rc=rc,
        )

    raise ValueError(
        f"Release tag '{raw}' must be strict semver vX.Y.Z or vX.Y.Z-rc.N (N >= 1)."
    )


def try_parse_tag(tag: str) -> ParsedTag | None:
    try:
        return parse_tag(tag)
    except ValueError:
        return None


def validate_pom_version(tag: str, pom_xml: str) -> str:
    parsed = parse_tag(tag)
    root = ET.fromstring(pom_xml)
    version_text = root.findtext("m:version", namespaces=MAVEN_NS)
    if not version_text:
        version_text = root.findtext("version")
    if not version_text or not version_text.strip():
        raise ValueError("Could not read project <version> from pom.xml.")
    pom_version = version_text.strip()

    if parsed.kind == "stable":
        if pom_version != parsed.base_version:
            raise ValueError(
                f"pom.xml version '{pom_version}' does not match stable release tag "
                f"'{parsed.raw}' (expected '{parsed.base_version}')."
            )
    else:
        allowed = (f"{parsed.base_version}-SNAPSHOT", parsed.base_version)
        if pom_version not in allowed:
            raise ValueError(
                f"pom.xml version '{pom_version}' does not match prerelease tag "
                f"'{parsed.raw}' (expected '{allowed[0]}' or '{allowed[1]}')."
            )

    return pom_version


def extract_changelog_section(tag: str, changelog_text: str) -> str:
    parsed = parse_tag(tag)
    if parsed.kind != "stable":
        raise ValueError(f"Changelog extraction applies only to stable tags, got '{parsed.raw}'.")

    heading_re = re.compile(
        rf"^## \[{re.escape(parsed.raw)}\](?:\s+-\s+.*)?\s*$"
    )
    lines = changelog_text.splitlines()
    start_idx: int | None = None
    for idx, line in enumerate(lines):
        if heading_re.match(line):
            start_idx = idx + 1
            break

    if start_idx is None:
        raise ValueError(
            f"CHANGELOG.md does not contain a '## [{parsed.raw}]' section."
        )

    section_lines: list[str] = []
    for line in lines[start_idx:]:
        if line.startswith("## ") or re.match(r"^\[[^\]]+\]:\s+\S+", line):
            break
        section_lines.append(line)

    body = "\n".join(section_lines).strip()
    without_comments = re.sub(r"<!--.*?-->", "", body, flags=re.DOTALL).strip()
    if not without_comments:
        raise ValueError(f"CHANGELOG.md section '## [{parsed.raw}]' must not be empty.")

    return body


def compute_channel_tags(tag: str, existing_tags: Iterable[str]) -> dict[str, object]:
    current = parse_tag(tag)
    valid_tags = [parsed for item in existing_tags if (parsed := try_parse_tag(item)) is not None]
    all_tags = [*valid_tags, current]

    highest_all = max(all_tags)
    promote_develop = current >= highest_all

    stable_tags = [item for item in all_tags if item.kind == "stable"]
    if current.kind == "stable":
        highest_stable = max(stable_tags)
        promote_latest = current >= highest_stable
    else:
        promote_latest = False

    channels: list[str] = []
    if promote_latest:
        channels.append("latest")
    if promote_develop:
        channels.append("develop")

    return {
        "promote_latest": promote_latest,
        "promote_develop": promote_develop,
        "channels": channels,
    }


def render_metadata_block(
    *,
    tag: str,
    commit_sha: str,
    image_repo: str,
    image_digest: str | None,
    platforms: str = "linux/amd64, linux/arm64",
) -> str:
    parsed = parse_tag(tag)
    bundle_name = f"discord-bot-{parsed.raw}-deploy.tar.gz"
    lines = [
        METADATA_START,
        "## Container image",
        "",
        f"- **Version:** `{parsed.raw}`",
        f"- **Commit:** `{commit_sha}`",
        f"- **Platforms:** `{platforms}`",
        f"- **Tag:** `{image_repo}:{parsed.raw}`",
    ]
    if image_digest:
        if not DIGEST_RE.match(image_digest):
            raise ValueError(f"Invalid image digest: '{image_digest}'")
        lines.append(f"- **Digest:** `{image_repo}@{image_digest}`")
    else:
        lines.append("- **Digest:** _Published automatically to GHCR when this draft release is published._")

    lines.extend(
        [
            "",
            "## Deployment bundle",
            "",
            f"Download `{bundle_name}`, verify it with `SHA256SUMS.txt`, and follow the included "
            "`README.md` to deploy with Docker Compose, Dockge, or `docker run`.",
            METADATA_END,
        ]
    )
    return "\n".join(lines)


def upsert_metadata_block(body: str, metadata_block: str) -> str:
    block_re = re.compile(
        rf"{re.escape(METADATA_START)}.*?{re.escape(METADATA_END)}",
        flags=re.DOTALL,
    )
    cleaned_body = body.strip()
    if block_re.search(cleaned_body):
        return block_re.sub(metadata_block, cleaned_body).strip() + "\n"
    if not cleaned_body:
        return metadata_block + "\n"
    return f"{cleaned_body}\n\n{metadata_block}\n"


def parse_oci_index_platforms(
    raw_index_json: str, required_platforms: Iterable[str] = REQUIRED_PLATFORMS
) -> dict[str, str]:
    try:
        doc = json.loads(raw_index_json)
    except json.JSONDecodeError as exc:
        raise ValueError("Registry manifest is not valid JSON.") from exc

    manifests = doc.get("manifests")
    if not isinstance(manifests, list) or not manifests:
        raise ValueError("Expected a multi-arch OCI/Docker image index with a non-empty manifests list.")

    found: dict[str, str] = {}
    for entry in manifests:
        if not isinstance(entry, dict):
            continue
        platform = entry.get("platform")
        digest = entry.get("digest")
        if not isinstance(platform, dict) or not isinstance(digest, str):
            continue
        os_name = platform.get("os")
        arch = platform.get("architecture")
        if not os_name or not arch or os_name == "unknown" or arch == "unknown":
            continue
        key = f"{os_name}/{arch}"
        if not DIGEST_RE.match(digest):
            raise ValueError(f"Invalid digest '{digest}' for platform '{key}'.")
        found[key] = digest

    missing = [plat for plat in required_platforms if plat not in found]
    if missing:
        raise ValueError(
            f"Multi-arch index is missing required platform(s): {', '.join(missing)} "
            f"(found: {', '.join(sorted(found)) or 'none'})."
        )

    return {plat: found[plat] for plat in required_platforms}


def _cmd_parse_tag(args: argparse.Namespace) -> int:
    parsed = parse_tag(args.tag)
    print(f"kind={parsed.kind}")
    print(f"version={parsed.version}")
    print(f"base_version={parsed.base_version}")
    return 0


def _cmd_validate_pom(args: argparse.Namespace) -> int:
    pom_xml = Path(args.pom).read_text(encoding="utf-8")
    version = validate_pom_version(args.tag, pom_xml)
    print(version)
    return 0


def _cmd_extract_changelog(args: argparse.Namespace) -> int:
    changelog_text = Path(args.changelog).read_text(encoding="utf-8")
    section = extract_changelog_section(args.tag, changelog_text)
    print(section)
    return 0


def _cmd_channel_tags(args: argparse.Namespace) -> int:
    if args.tags_file:
        existing = Path(args.tags_file).read_text(encoding="utf-8").splitlines()
    else:
        existing = sys.stdin.read().splitlines()
    result = compute_channel_tags(args.tag, existing)
    print(f"promote_latest={'true' if result['promote_latest'] else 'false'}")
    print(f"promote_develop={'true' if result['promote_develop'] else 'false'}")
    print(f"channels={','.join(result['channels'])}")
    return 0


def _cmd_render_notes(args: argparse.Namespace) -> int:
    existing_body = Path(args.body_file).read_text(encoding="utf-8") if args.body_file else ""
    block = render_metadata_block(
        tag=args.tag,
        commit_sha=args.commit_sha,
        image_repo=args.image_repo,
        image_digest=args.image_digest or None,
    )
    rendered = upsert_metadata_block(existing_body, block)
    if args.output:
        Path(args.output).write_text(rendered, encoding="utf-8")
    else:
        sys.stdout.write(rendered)
    return 0


def _cmd_parse_oci_index(args: argparse.Namespace) -> int:
    raw = Path(args.index_file).read_text(encoding="utf-8") if args.index_file else sys.stdin.read()
    platforms = parse_oci_index_platforms(raw)
    for plat, digest in platforms.items():
        print(f"{plat}={digest}")
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Discord-Bot release metadata CLI")
    sub = parser.add_subparsers(dest="command", required=True)

    p_tag = sub.add_parser("parse-tag")
    p_tag.add_argument("tag")
    p_tag.set_defaults(func=_cmd_parse_tag)

    p_pom = sub.add_parser("validate-pom")
    p_pom.add_argument("tag")
    p_pom.add_argument("pom")
    p_pom.set_defaults(func=_cmd_validate_pom)

    p_cl = sub.add_parser("extract-changelog")
    p_cl.add_argument("tag")
    p_cl.add_argument("changelog")
    p_cl.set_defaults(func=_cmd_extract_changelog)

    p_ch = sub.add_parser("channel-tags")
    p_ch.add_argument("tag")
    p_ch.add_argument("--tags-file")
    p_ch.set_defaults(func=_cmd_channel_tags)

    p_notes = sub.add_parser("render-notes")
    p_notes.add_argument("--tag", required=True)
    p_notes.add_argument("--commit-sha", required=True)
    p_notes.add_argument("--image-repo", required=True)
    p_notes.add_argument("--image-digest", default="")
    p_notes.add_argument("--body-file")
    p_notes.add_argument("--output")
    p_notes.set_defaults(func=_cmd_render_notes)

    p_idx = sub.add_parser("parse-oci-index")
    p_idx.add_argument("--index-file")
    p_idx.set_defaults(func=_cmd_parse_oci_index)

    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        return args.func(args)
    except ValueError as exc:
        print(f"release_metadata: error: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
