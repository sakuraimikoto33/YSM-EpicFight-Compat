#!/usr/bin/env python3

import json
from pathlib import Path
import tempfile
import unittest

from publish_curseforge import (
    CurseForgePublishError,
    build_relations,
    encode_multipart_formdata,
    inspect_target_environment,
    publish_to_curseforge,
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


class TargetInspectionTest(unittest.TestCase):
    def test_forge_1_20_1_inspection(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            props = root / "gradle.properties"
            props.write_text(
                "minecraft_version=1.20.1\n"
                "forge_version=47.4.10\n"
                "ysm_mapping_api_version_range=0.1.8\n"
                "mod_version=1.1.0\n",
                encoding="utf-8",
            )
            build_gradle = root / "build.gradle"
            build_gradle.write_text(
                "java.toolchain.languageVersion = JavaLanguageVersion.of(17)\n",
                encoding="utf-8",
            )

            target = inspect_target_environment(props, build_gradle)
            self.assertEqual("1.20.1", target.minecraft_version)
            self.assertEqual("Forge", target.loader)
            self.assertEqual("Java 17", target.java_version)
            self.assertEqual("release", target.release_type)
            self.assertEqual("0.1.8", target.mapping_api_minimum_version)

    def test_neoforge_1_21_1_prerelease_inspection(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            props = root / "gradle.properties"
            props.write_text(
                "minecraft_version=1.21.1\n"
                "neoforge_version=21.1.235\n"
                "ysm_mapping_api_version_range=0.1.8\n"
                "mod_version=1.2.0-beta.1\n",
                encoding="utf-8",
            )
            build_gradle = root / "build.gradle"
            build_gradle.write_text(
                "java.toolchain.languageVersion = JavaLanguageVersion.of(21)\n",
                encoding="utf-8",
            )

            target = inspect_target_environment(props, build_gradle)
            self.assertEqual("1.21.1", target.minecraft_version)
            self.assertEqual("NeoForge", target.loader)
            self.assertEqual("Java 21", target.java_version)
            self.assertEqual("beta", target.release_type)


class GameVersionAndRelationsTest(unittest.TestCase):
    def test_resolves_non_bukkit_version_ids(self) -> None:
        ids = resolve_game_version_ids(
            SAMPLE_VERSION_TYPES,
            SAMPLE_VERSIONS,
            minecraft_version="1.20.1",
            loader="Forge",
            java_version="Java 17",
        )
        self.assertEqual((9990, 7498, 8326, 9638, 9639), ids)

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

    def test_publish_uploads_required_relations_only_and_retries_transient_503(
        self,
    ) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            props = root / "gradle.properties"
            props.write_text(
                "minecraft_version=1.21.1\n"
                "neoforge_version=21.1.235\n"
                "ysm_mapping_api_version_range=0.1.8\n"
                "mod_version=1.1.0\n",
                encoding="utf-8",
            )
            build_gradle = root / "build.gradle"
            build_gradle.write_text(
                "java.toolchain.languageVersion = JavaLanguageVersion.of(21)\n",
                encoding="utf-8",
            )
            jar = root / "ysm-epicfight-compat-mc1.21.1-1.1.0-all.jar"
            jar.write_bytes(b"PK\x03\x04jarcontent")

            target = inspect_target_environment(props, build_gradle)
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

            result = publish_to_curseforge(
                api_url="https://minecraft.curseforge.com/api",
                project_id=1682177,
                token="secret-token",
                jar_path=jar,
                target=target,
                changelog="## Required dependency\n",
                transport=fake_transport,
                sleep_fn=lambda _: None,
            )

            self.assertEqual(10299999, result.file_id)
            self.assertEqual(2, len(post_payloads))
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
                "ysm_mapping_api_version_range=0.1.8\n"
                "mod_version=1.1.0\n",
                encoding="utf-8",
            )
            build_gradle = root / "build.gradle"
            build_gradle.write_text(
                "java.toolchain.languageVersion = JavaLanguageVersion.of(17)\n",
                encoding="utf-8",
            )
            jar = root / "ysm-epicfight-compat-mc1.20.1-1.1.0-all.jar"
            jar.write_bytes(b"PK\x03\x04jarcontent")
            target = inspect_target_environment(props, build_gradle)

            with self.assertRaisesRegex(CurseForgePublishError, "CURSEFORGE_TOKEN"):
                publish_to_curseforge(
                    api_url="https://minecraft.curseforge.com/api",
                    project_id=1682177,
                    token="",
                    jar_path=jar,
                    target=target,
                    changelog="notes",
                )


if __name__ == "__main__":
    unittest.main()
