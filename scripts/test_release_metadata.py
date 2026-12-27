import json
import unittest

import release_metadata as rm


SAMPLE_POM_SNAPSHOT = """<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>4.1.2</version>
    </parent>
    <groupId>com.github.lucasskywalker64</groupId>
    <artifactId>DiscordBot</artifactId>
    <version>6.0.0-SNAPSHOT</version>
</project>
"""

SAMPLE_POM_RELEASE = SAMPLE_POM_SNAPSHOT.replace("6.0.0-SNAPSHOT", "6.0.0")

SAMPLE_CHANGELOG = """# Changelog

## [Unreleased]

- Pending work

## [v6.1.0] - 2026-12-27

### Added
- Multi-arch container images.

## [v6.0.0]

### Changed
- First production rewrite release.

## [v5.9.0]

<!-- empty comment only -->

[Unreleased]: https://example.com/compare/v6.1.0...HEAD
"""


class ReleaseMetadataTests(unittest.TestCase):
    def test_parse_tag_valid_stable_and_prerelease(self) -> None:
        stable = rm.parse_tag("v6.0.0")
        self.assertEqual(stable.kind, "stable")
        self.assertEqual(stable.version, "6.0.0")
        self.assertEqual(stable.base_version, "6.0.0")
        self.assertIsNone(stable.rc)

        rc1 = rm.parse_tag("v6.0.0-rc.1")
        rc2 = rm.parse_tag("v6.0.0-rc.2")
        rc10 = rm.parse_tag("v6.0.0-rc.10")
        self.assertEqual(rc1.kind, "prerelease")
        self.assertEqual(rc1.version, "6.0.0-rc.1")
        self.assertEqual(rc1.base_version, "6.0.0")
        self.assertEqual(rc1.rc, 1)
        self.assertLess(rc1, rc2)
        self.assertLess(rc2, rc10)
        self.assertLess(rc10, stable)

    def test_parse_tag_rejects_invalid_formats(self) -> None:
        for bad in (
            "6.0.0",
            "v6.0",
            "v06.0.0",
            "v6.0.0-rc.0",
            "v6.0.0-rc.01",
            "v6.0.0-alpha.1",
            "v6.0.0-SNAPSHOT",
            "v6.0.0+build1",
            "",
        ):
            with self.subTest(bad=bad):
                with self.assertRaises(ValueError):
                    rm.parse_tag(bad)

    def test_validate_pom_version(self) -> None:
        self.assertEqual(rm.validate_pom_version("v6.0.0", SAMPLE_POM_RELEASE), "6.0.0")
        self.assertEqual(
            rm.validate_pom_version("v6.0.0-rc.1", SAMPLE_POM_SNAPSHOT),
            "6.0.0-SNAPSHOT",
        )
        self.assertEqual(
            rm.validate_pom_version("v6.0.0-rc.1", SAMPLE_POM_RELEASE),
            "6.0.0",
        )

        with self.assertRaises(ValueError):
            rm.validate_pom_version("v6.0.0", SAMPLE_POM_SNAPSHOT)
        with self.assertRaises(ValueError):
            rm.validate_pom_version("v6.1.0-rc.1", SAMPLE_POM_SNAPSHOT)

    def test_extract_changelog_section(self) -> None:
        dated = rm.extract_changelog_section("v6.1.0", SAMPLE_CHANGELOG)
        self.assertEqual(dated, "### Added\n- Multi-arch container images.")

        undated = rm.extract_changelog_section("v6.0.0", SAMPLE_CHANGELOG)
        self.assertEqual(undated, "### Changed\n- First production rewrite release.")

        with self.assertRaises(ValueError):
            rm.extract_changelog_section("v5.9.0", SAMPLE_CHANGELOG)
        with self.assertRaises(ValueError):
            rm.extract_changelog_section("v6.2.0", SAMPLE_CHANGELOG)
        with self.assertRaises(ValueError):
            rm.extract_changelog_section("v6.0.0-rc.1", SAMPLE_CHANGELOG)

    def test_compute_channel_tags_for_prerelease_and_stable(self) -> None:
        # First RC promotes develop only.
        self.assertEqual(
            rm.compute_channel_tags("v6.0.0-rc.1", []),
            {"promote_latest": False, "promote_develop": True, "channels": ["develop"]},
        )

        # Higher RC (numeric comparison: rc.10 > rc.2) promotes develop only.
        self.assertEqual(
            rm.compute_channel_tags("v6.0.0-rc.10", ["v6.0.0-rc.2", "legacy-tag"]),
            {"promote_latest": False, "promote_develop": True, "channels": ["develop"]},
        )

        # Older RC does not move develop when a higher RC or stable exists.
        self.assertEqual(
            rm.compute_channel_tags("v6.0.0-rc.1", ["v6.0.0-rc.2"]),
            {"promote_latest": False, "promote_develop": False, "channels": []},
        )
        self.assertEqual(
            rm.compute_channel_tags("v6.0.0-rc.2", ["v6.0.0"]),
            {"promote_latest": False, "promote_develop": False, "channels": []},
        )

        # Stable release >= all existing tags moves both latest and develop.
        self.assertEqual(
            rm.compute_channel_tags("v6.0.0", ["v6.0.0-rc.1", "v6.0.0-rc.2"]),
            {"promote_latest": True, "promote_develop": True, "channels": ["latest", "develop"]},
        )

        # Maintenance patch v6.0.1 while v6.1.0-rc.1 exists moves latest, NOT develop.
        self.assertEqual(
            rm.compute_channel_tags("v6.0.1", ["v6.0.0", "v6.1.0-rc.1"]),
            {"promote_latest": True, "promote_develop": False, "channels": ["latest"]},
        )

        # Backport patch v6.0.1 while stable v6.1.0 exists moves neither channel.
        self.assertEqual(
            rm.compute_channel_tags("v6.0.1", ["v6.0.0", "v6.1.0"]),
            {"promote_latest": False, "promote_develop": False, "channels": []},
        )

    def test_render_and_upsert_release_notes_preserves_manual_edits(self) -> None:
        draft_block = rm.render_metadata_block(
            tag="v6.0.0",
            commit_sha="a" * 40,
            image_repo="ghcr.io/lucasskywalker64/discord-bot",
            image_digest=None,
        )
        draft_notes = rm.upsert_metadata_block("### Added\n- Browser setup.", draft_block)
        self.assertIn("### Added\n- Browser setup.", draft_notes)
        self.assertIn("Published automatically to GHCR", draft_notes)

        # Simulate maintainer adding a highlight to the draft before publishing.
        edited_draft = "### Highlights\n- Welcome to v6!\n\n" + draft_notes
        published_digest = "sha256:" + "b" * 64
        published_block = rm.render_metadata_block(
            tag="v6.0.0",
            commit_sha="a" * 40,
            image_repo="ghcr.io/lucasskywalker64/discord-bot",
            image_digest=published_digest,
        )
        final_notes = rm.upsert_metadata_block(edited_draft, published_block)
        self.assertIn("### Highlights\n- Welcome to v6!", final_notes)
        self.assertIn(f"`ghcr.io/lucasskywalker64/discord-bot@{published_digest}`", final_notes)
        self.assertNotIn("Published automatically to GHCR", final_notes)
        self.assertEqual(final_notes.count(rm.METADATA_START), 1)

    def test_parse_oci_index_platforms(self) -> None:
        amd64 = "sha256:" + "1" * 64
        arm64 = "sha256:" + "2" * 64
        index = json.dumps(
            {
                "mediaType": "application/vnd.oci.image.index.v1+json",
                "manifests": [
                    {"digest": amd64, "platform": {"os": "linux", "architecture": "amd64"}},
                    {"digest": arm64, "platform": {"os": "linux", "architecture": "arm64"}},
                    {"digest": "sha256:" + "3" * 64, "platform": {"os": "unknown", "architecture": "unknown"}},
                ],
            }
        )
        self.assertEqual(
            rm.parse_oci_index_platforms(index),
            {"linux/amd64": amd64, "linux/arm64": arm64},
        )

        missing_arm = json.dumps(
            {
                "manifests": [
                    {"digest": amd64, "platform": {"os": "linux", "architecture": "amd64"}},
                ]
            }
        )
        with self.assertRaises(ValueError):
            rm.parse_oci_index_platforms(missing_arm)


if __name__ == "__main__":
    unittest.main()
