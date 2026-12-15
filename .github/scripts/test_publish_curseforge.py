#!/usr/bin/env python3

import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from publish_curseforge import (
    CurseForgePublishError,
    build_relations,
    encode_multipart_formdata,
    inspect_target_environment,
    main,
    publish_to_curseforge,
    render_curseforge_changelog,
    resolve_game_version_ids,
)


SAMPLE_VERSION_TYPES = [
    {"id": 1, "name": "Bukkit", "slug": "bukkit"},
    {"id": 68441, "name": "Modloader", "slug": "modloader"},
    {"id": 73242, "name": "Java", "slug": "java"},
    {"id": 73250, "name": "Environment", "slug": "environment"},
    {"id": 75125, "name": "Minecraft 1.20", "slug": "minecraft-1-20"},
    {"id": 77784, "name": "Minecraft 1.21", "slug": "minecraft-1-21"},
]

SAMPLE_VERSIONS = [
    {"id": 9990, "gameVersionTypeID": 75125, "name": "1.20.1", "slug": "1-20-1"},
    {"id": 11779, "gameVersionTypeID": 77784, "name": "1.21.1", "slug": "1-21-1"},
    {"id": 7498, "gameVersionTypeID": 68441, "name": "Forge", "slug": "forge"},
    {"id": 10150, "gameVersionTypeID": 68441, "name": "NeoForge", "slug": "neoforge"},
    {"id": 8326, "gameVersionTypeID": 73242, "name": "Java 17", "slug": "java-17"},
    {"id": 11135, "gameVersionTypeID": 73242, "name": "Java 21", "slug": "java-21"},
    {"id": 9638, "gameVersionTypeID": 73250, "name": "Client", "slug": "client"},
    {"id": 9639, "gameVersionTypeID": 73250, "name": "Server", "slug": "server"},
    # Bukkit entry with identical version name must NOT collide with Minecraft game versions.
    {"id": 99999, "gameVersionTypeID": 1, "name": "1.20.1", "slug": "1-20-1"},
]


class TargetInspectionAndChangelogTest(unittest.TestCase):
    def test_forge_1_20_1_inspection(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            props = Path(directory) / "gradle.properties"
            props.write_text(
                "minecraft_version=1.20.1\n"
                "forge_version=47.4.10\n"
                "mod_version=1.1.0\n",
                encoding="utf-8",
            )

            target = inspect_target_environment(props)
            self.assertEqual("1.20.1", target.minecraft_version)
            self.assertEqual("Forge", target.loader)
            self.assertEqual("release", target.release_type)

    def test_neoforge_1_21_1_prerelease_inspection(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            props = Path(directory) / "gradle.properties"
            props.write_text(
                "minecraft_version=1.21.1\n"
                "neoforge_version=21.1.235\n"
                "mod_version=1.2.0-beta.1\n",
                encoding="utf-8",
            )

            target = inspect_target_environment(props)
            self.assertEqual("1.21.1", target.minecraft_version)
            self.assertEqual("NeoForge", target.loader)
            self.assertEqual("beta", target.release_type)

    def test_curseforge_changelog_contains_only_changelog_link(self) -> None:
        url = (
            "https://github.com/sakuraimikoto33/YSM-EpicFight-Compat/"
            "compare/1.0.0-mc1.21.1...1.1.0-mc1.21.1"
        )
        rendered = render_curseforge_changelog(url)
        self.assertEqual(f"[Full Changelog]({url})\n", rendered)
        self.assertNotIn("Required dependency", rendered)
        self.assertNotIn("YSM Mapping API", rendered)


class GameVersionAndRelationsTest(unittest.TestCase):
    def test_resolves_minecraft_loader_and_environment_without_java_versions(
        self,
    ) -> None:
        ids = resolve_game_version_ids(
            SAMPLE_VERSION_TYPES,
            SAMPLE_VERSIONS,
            minecraft_version="1.20.1",
            loader="Forge",
        )
        # Must NOT contain Java 17 (8326) or Bukkit 1.20.1 (99999)
        self.assertEqual((9990, 7498, 9638, 9639), ids)
        self.assertNotIn(8326, ids)
        self.assertNotIn(11135, ids)

    def test_includes_only_required_dependencies(self) -> None:
        relations = build_relations()
        self.assertEqual(
            [
                {"slug": "epic-fight-mod", "type": "requiredDependency"},
                {"slug": "ysm-mapping-api", "type": "requiredDependency"},
            ],
            relations,
        )


class PublishFlowTest(unittest.TestCase):
    def test_multipart_encoding_contains_metadata_and_jar(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            jar = Path(directory) / "ysm-epicfight-compat-mc1.20.1-1.1.0-all.jar"
            jar.write_bytes(b"PK\x03\x04dummyjar")
            body, content_type = encode_multipart_formdata(
                {"releaseType": "release", "gameVersions": [9990]},
                jar,
                boundary="FixedBoundary",
            )
            self.assertEqual("multipart/form-data; boundary=FixedBoundary", content_type)
            self.assertIn(b'name="metadata"', body)
            self.assertIn(b'filename="ysm-epicfight-compat-mc1.20.1-1.1.0-all.jar"', body)
            self.assertIn(b"PK\x03\x04dummyjar", body)

    def test_publish_uploads_changelog_only_no_java_and_retries_transient_503(
        self,
    ) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            props = root / "gradle.properties"
            props.write_text(
                "minecraft_version=1.21.1\n"
                "neoforge_version=21.1.235\n"
                "mod_version=1.1.0\n",
                encoding="utf-8",
            )
            jar = root / "ysm-epicfight-compat-mc1.21.1-1.1.0-all.jar"
            jar.write_bytes(b"PK\x03\x04jarcontent")
            out = root / "github_output.txt"
            summary = root / "summary.md"

            post_payloads: list[bytes] = []

            def fake_transport(
                method: str, url: str, headers: dict[str, str], body: bytes | None
            ) -> tuple[int, bytes]:
                self.assertEqual("secret-token", headers["X-Api-Token"])
                if method == "GET" and url.endswith("/game/version-types?cache=true"):
                    return 200, json.dumps(SAMPLE_VERSION_TYPES).encode("utf-8")
                if method == "GET" and url.endswith("/game/versions?cache=true"):
                    return 200, json.dumps(SAMPLE_VERSIONS).encode("utf-8")
                if method == "POST" and url.endswith("/projects/1682177/upload-file"):
                    assert body is not None
                    post_payloads.append(body)
                    if len(post_payloads) == 1:
                        raise CurseForgePublishError(
                            "HTTP 503",
                            status_code=503,
                            response_body="Service Unavailable",
                        )
                    return 200, b'{"id": 10299999}'
                raise AssertionError(f"Unexpected request: {method} {url}")

            compare_url = (
                "https://github.com/sakuraimikoto33/YSM-EpicFight-Compat/"
                "compare/1.0.0-mc1.21.1...1.1.0-mc1.21.1"
            )
            with (
                patch.dict(os.environ, {"CURSEFORGE_TOKEN": "secret-token"}),
                patch("publish_curseforge.default_http_transport", side_effect=fake_transport),
                patch("publish_curseforge.time.sleep"),
            ):
                # Re-bind default transport via publish_to_curseforge wrapper patch
                from publish_curseforge import publish_to_curseforge as real_pub

                def patched_pub(**kwargs):
                    kwargs["transport"] = fake_transport
                    kwargs["sleep_fn"] = lambda _: None
                    return real_pub(**kwargs)

                with patch("publish_curseforge.publish_to_curseforge", side_effect=patched_pub):
                    code = main(
                        [
                            "--project-id",
                            "1682177",
                            "--jar",
                            str(jar),
                            "--properties",
                            str(props),
                            "--changelog-url",
                            compare_url,
                            "--github-output",
                            str(out),
                            "--github-step-summary",
                            str(summary),
                        ]
                    )

            self.assertEqual(0, code)
            self.assertEqual(2, len(post_payloads))
            body_text = post_payloads[1].decode("utf-8", errors="replace")
            self.assertIn(
                f'"changelog": "[Full Changelog]({compare_url})\\n"', body_text
            )
            self.assertNotIn("Required dependency", body_text)
            self.assertNotIn("11135", body_text)  # No Java 21 version ID
            self.assertNotIn("Java", summary.read_text(encoding="utf-8"))
            self.assertIn(b'"slug": "epic-fight-mod"', post_payloads[1])
            self.assertIn(b'"slug": "ysm-mapping-api"', post_payloads[1])
            self.assertNotIn(b"optionalDependency", post_payloads[1])

    def test_missing_token_fails_clearly(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            props = root / "gradle.properties"
            props.write_text(
                "minecraft_version=1.20.1\n"
                "forge_version=47.4.10\n"
                "mod_version=1.1.0\n",
                encoding="utf-8",
            )
            jar = root / "ysm-epicfight-compat-mc1.20.1-1.1.0-all.jar"
            jar.write_bytes(b"PK\x03\x04jarcontent")
            target = inspect_target_environment(props)

            with self.assertRaisesRegex(CurseForgePublishError, "CURSEFORGE_TOKEN"):
                publish_to_curseforge(
                    api_url="https://minecraft.curseforge.com/api",
                    project_id=1682177,
                    token="",
                    jar_path=jar,
                    target=target,
                    changelog="[Full Changelog](https://example.com)\n",
                )


if __name__ == "__main__":
    unittest.main()
