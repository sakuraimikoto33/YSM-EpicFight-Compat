#!/usr/bin/env python3
"""Publish a verified mod distribution JAR to CurseForge via the Upload API."""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
import os
from pathlib import Path
import re
import sys
import time
from typing import Any, Callable, Iterable
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
import uuid

from release_version import SemVer, read_gradle_property, render_release_notes


DEFAULT_CURSEFORGE_PROJECT_ID = 1682177
DEFAULT_CURSEFORGE_API_URL = "https://minecraft.curseforge.com/api"
DEFAULT_CURSEFORGE_PROJECT_URL = (
    "https://www.curseforge.com/minecraft/mc-mods/ysm-epic-fight-compat"
)
USER_AGENT = (
    "YSM-EpicFight-Compat-Release/1.0 "
    "(+https://github.com/sakuraimikoto33/YSM-EpicFight-Compat)"
)

JAVA_TOOLCHAIN_PATTERN = re.compile(
    r"JavaLanguageVersion\.of\(\s*(?P<version>[1-9][0-9]*)\s*\)"
)

REQUIRED_CURSEFORGE_SLUGS: tuple[str, ...] = (
    "epic-fight-mod",
    "ysm-mapping-api",
)


class CurseForgePublishError(RuntimeError):
    """Raised when CurseForge metadata resolution or upload fails."""

    def __init__(
        self,
        message: str,
        *,
        status_code: int | None = None,
        response_body: str = "",
    ) -> None:
        super().__init__(message)
        self.status_code = status_code
        self.response_body = response_body


@dataclass(frozen=True)
class TargetEnvironment:
    mod_version: str
    minecraft_version: str
    loader: str
    java_version: str
    release_type: str
    mapping_api_minimum_version: str


@dataclass(frozen=True)
class UploadResult:
    file_id: int
    project_id: int
    file_name: str
    game_version_ids: tuple[int, ...]


def read_optional_gradle_property(path: Path, key: str) -> str | None:
    values: list[str] = []
    for raw_line in path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        candidate_key, candidate_value = line.split("=", 1)
        if candidate_key.strip() == key:
            value = candidate_value.strip()
            if value:
                values.append(value)

    if not values:
        return None
    if len(values) > 1:
        raise ValueError(f"{path} defines {key} more than once")
    return values[0]


def detect_loader(properties_path: Path) -> str:
    has_forge = read_optional_gradle_property(properties_path, "forge_version") is not None
    has_neoforge = (
        read_optional_gradle_property(properties_path, "neoforge_version") is not None
    )
    if has_forge and not has_neoforge:
        return "Forge"
    if has_neoforge and not has_forge:
        return "NeoForge"
    raise ValueError(
        f"{properties_path} must define exactly one of forge_version or neoforge_version"
    )


def detect_java_version(build_gradle_path: Path) -> str:
    text = build_gradle_path.read_text(encoding="utf-8")
    matches = JAVA_TOOLCHAIN_PATTERN.findall(text)
    unique = sorted(set(matches))
    if len(unique) != 1:
        raise ValueError(
            f"expected exactly one JavaLanguageVersion.of(<N>) in {build_gradle_path}"
        )
    return f"Java {unique[0]}"


def inspect_target_environment(
    properties_path: Path,
    build_gradle_path: Path,
    mapping_api_minimum_override: str | None = None,
) -> TargetEnvironment:
    mod_version = read_gradle_property(properties_path, "mod_version")
    minecraft_version = read_gradle_property(properties_path, "minecraft_version")
    mapping_api_minimum = (
        mapping_api_minimum_override
        if mapping_api_minimum_override
        else read_gradle_property(properties_path, "ysm_mapping_api_version_range")
    )
    parsed_mod = SemVer.parse(mod_version)
    SemVer.parse(mapping_api_minimum)
    loader = detect_loader(properties_path)
    java_version = detect_java_version(build_gradle_path)
    return TargetEnvironment(
        mod_version=mod_version,
        minecraft_version=minecraft_version,
        loader=loader,
        java_version=java_version,
        release_type=parsed_mod.curseforge_release_type,
        mapping_api_minimum_version=mapping_api_minimum,
    )


def build_relations() -> list[dict[str, str]]:
    return [
        {"slug": slug, "type": "requiredDependency"}
        for slug in REQUIRED_CURSEFORGE_SLUGS
    ]


def resolve_game_version_ids(
    version_types: Iterable[dict[str, Any]],
    versions: Iterable[dict[str, Any]],
    *,
    minecraft_version: str,
    loader: str,
    java_version: str,
    environments: tuple[str, ...] = ("Client", "Server"),
) -> tuple[int, ...]:
    type_ids_by_category: dict[str, set[int]] = {
        "minecraft": set(),
        "modloader": set(),
        "java": set(),
        "environment": set(),
    }
    for entry in version_types:
        if not isinstance(entry, dict):
            continue
        type_id = entry.get("id")
        slug = entry.get("slug")
        if not isinstance(type_id, int) or not isinstance(slug, str):
            continue
        normalized_slug = slug.lower()
        for prefix in type_ids_by_category:
            if normalized_slug.startswith(prefix):
                type_ids_by_category[prefix].add(type_id)

    def find_id(category: str, expected_name: str, *, required: bool = True) -> int | None:
        allowed_type_ids = type_ids_by_category[category]
        expected_lower = expected_name.lower()
        matches: list[int] = []
        for version in version_list:
            if not isinstance(version, dict):
                continue
            vid = version.get("id")
            vtype = version.get("gameVersionTypeID")
            vname = version.get("name")
            if (
                isinstance(vid, int)
                and isinstance(vtype, int)
                and vtype in allowed_type_ids
                and isinstance(vname, str)
                and vname.strip().lower() == expected_lower
            ):
                matches.append(vid)
        if not matches:
            if required:
                raise CurseForgePublishError(
                    f"CurseForge game version '{expected_name}' (category '{category}') was not found"
                )
            return None
        return max(matches)

    version_list = list(versions)
    resolved: list[int] = []
    mc_id = find_id("minecraft", minecraft_version, required=True)
    loader_id = find_id("modloader", loader, required=True)
    assert mc_id is not None and loader_id is not None
    resolved.extend([mc_id, loader_id])

    java_id = find_id("java", java_version, required=False)
    if java_id is not None:
        resolved.append(java_id)

    for env_name in environments:
        env_id = find_id("environment", env_name, required=False)
        if env_id is not None:
            resolved.append(env_id)

    deduped: list[int] = []
    seen_ids: set[int] = set()
    for item in resolved:
        if item not in seen_ids:
            seen_ids.add(item)
            deduped.append(item)
    return tuple(deduped)


def build_upload_metadata(
    *,
    changelog: str,
    display_name: str,
    release_type: str,
    game_version_ids: Iterable[int],
    relations: list[dict[str, str]],
) -> dict[str, Any]:
    metadata: dict[str, Any] = {
        "changelog": changelog,
        "changelogType": "markdown",
        "displayName": display_name,
        "gameVersions": list(game_version_ids),
        "releaseType": release_type,
    }
    if relations:
        metadata["relations"] = {"projects": relations}
    return metadata


def encode_multipart_formdata(
    metadata: dict[str, Any],
    jar_path: Path,
    boundary: str | None = None,
) -> tuple[bytes, str]:
    chosen_boundary = boundary or f"----CurseForgeUpload{uuid.uuid4().hex}"
    metadata_bytes = json.dumps(metadata, ensure_ascii=False).encode("utf-8")
    jar_bytes = jar_path.read_bytes()
    safe_filename = jar_path.name.replace('"', "_")

    parts = [
        f"--{chosen_boundary}\r\n".encode("ascii"),
        b'Content-Disposition: form-data; name="metadata"\r\n',
        b"Content-Type: application/json; charset=utf-8\r\n\r\n",
        metadata_bytes,
        b"\r\n",
        f"--{chosen_boundary}\r\n".encode("ascii"),
        f'Content-Disposition: form-data; name="file"; filename="{safe_filename}"\r\n'.encode(
            "utf-8"
        ),
        b"Content-Type: application/java-archive\r\n\r\n",
        jar_bytes,
        b"\r\n",
        f"--{chosen_boundary}--\r\n".encode("ascii"),
    ]
    content_type = f"multipart/form-data; boundary={chosen_boundary}"
    return b"".join(parts), content_type


HttpTransport = Callable[[str, str, dict[str, str], bytes | None], tuple[int, bytes]]


def default_http_transport(
    method: str, url: str, headers: dict[str, str], body: bytes | None
) -> tuple[int, bytes]:
    request = Request(url, data=body, headers=headers, method=method)
    try:
        with urlopen(request, timeout=60) as response:
            return response.status, response.read()
    except HTTPError as error:
        error_body = error.read().decode("utf-8", errors="replace")
        raise CurseForgePublishError(
            f"CurseForge API {method} {url} failed with HTTP {error.code}: {error_body}",
            status_code=error.code,
            response_body=error_body,
        ) from error
    except (URLError, TimeoutError) as error:
        raise CurseForgePublishError(
            f"CurseForge API {method} {url} transport error: {error}"
        ) from error


def publish_to_curseforge(
    *,
    api_url: str,
    project_id: int,
    token: str,
    jar_path: Path,
    target: TargetEnvironment,
    changelog: str,
    transport: HttpTransport = default_http_transport,
    max_attempts: int = 3,
    retry_delay_seconds: float = 5.0,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> UploadResult:
    if not jar_path.is_file():
        raise CurseForgePublishError(f"JAR file does not exist: {jar_path}")
    if project_id <= 0:
        raise CurseForgePublishError(f"invalid CurseForge project ID: {project_id}")
    if not token:
        raise CurseForgePublishError(
            "CurseForge API token is empty; configure the CURSEFORGE_TOKEN repository secret."
        )

    base = api_url.rstrip("/")
    common_headers = {
        "Accept": "application/json",
        "User-Agent": USER_AGENT,
        "X-Api-Token": token,
    }
    retryable_statuses = {408, 429, 500, 502, 503, 504}

    def get_json(endpoint: str) -> Any:
        last_err: CurseForgePublishError | None = None
        for attempt in range(1, max_attempts + 1):
            try:
                _, raw = transport("GET", f"{base}{endpoint}", dict(common_headers), None)
                return json.loads(raw.decode("utf-8"))
            except json.JSONDecodeError as error:
                raise CurseForgePublishError(
                    f"CurseForge returned non-JSON for {endpoint}: {error}"
                ) from error
            except CurseForgePublishError as error:
                last_err = error
                retryable = (
                    error.status_code is None or error.status_code in retryable_statuses
                )
                if not retryable or attempt >= max_attempts:
                    raise
                sleep_fn(retry_delay_seconds)
        assert last_err is not None
        raise last_err

    version_types = get_json("/game/version-types?cache=true")
    versions = get_json("/game/versions?cache=true")
    if not isinstance(version_types, list) or not isinstance(versions, list):
        raise CurseForgePublishError(
            "CurseForge game version endpoints returned unexpected payload types"
        )

    game_version_ids = resolve_game_version_ids(
        version_types,
        versions,
        minecraft_version=target.minecraft_version,
        loader=target.loader,
        java_version=target.java_version,
    )

    relations = build_relations()
    metadata = build_upload_metadata(
        changelog=changelog,
        display_name=jar_path.name,
        release_type=target.release_type,
        game_version_ids=game_version_ids,
        relations=relations,
    )

    upload_url = f"{base}/projects/{project_id}/upload-file"
    last_upload_error: CurseForgePublishError | None = None
    for attempt in range(1, max_attempts + 1):
        body, content_type = encode_multipart_formdata(metadata, jar_path)
        upload_headers = {
            **common_headers,
            "Content-Type": content_type,
            "Content-Length": str(len(body)),
        }
        try:
            _, raw_response = transport("POST", upload_url, upload_headers, body)
            try:
                payload = json.loads(raw_response.decode("utf-8"))
            except json.JSONDecodeError as error:
                raise CurseForgePublishError(
                    f"CurseForge upload returned invalid JSON: {error}"
                ) from error
            file_id = payload.get("id") if isinstance(payload, dict) else None
            if not isinstance(file_id, int) or file_id <= 0:
                raise CurseForgePublishError(
                    f"CurseForge upload response did not contain a valid file id: {payload}"
                )
            return UploadResult(
                file_id=file_id,
                project_id=project_id,
                file_name=jar_path.name,
                game_version_ids=game_version_ids,
            )
        except CurseForgePublishError as error:
            last_upload_error = error
            retryable = (
                error.status_code is None or error.status_code in retryable_statuses
            )
            if not retryable or attempt >= max_attempts:
                raise
            sleep_fn(retry_delay_seconds)

    assert last_upload_error is not None
    raise last_upload_error


def append_step_summary(
    summary_path: Path,
    result: UploadResult,
    target: TargetEnvironment,
    project_url: str,
) -> None:
    file_url = f"{project_url.rstrip('/')}/files/{result.file_id}"
    with summary_path.open("a", encoding="utf-8", newline="\n") as summary:
        summary.write("## CurseForge publication\n\n")
        summary.write(f"- File: `{result.file_name}`\n")
        summary.write(
            f"- Target: Minecraft `{target.minecraft_version}` / `{target.loader}` / `{target.java_version}`\n"
        )
        summary.write(f"- Release channel: `{target.release_type}`\n")
        summary.write(f"- CurseForge file: [{result.file_id}]({file_url})\n\n")


def parse_args(arguments: Iterable[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--project-id", type=int, default=DEFAULT_CURSEFORGE_PROJECT_ID
    )
    parser.add_argument("--api-url", default=DEFAULT_CURSEFORGE_API_URL)
    parser.add_argument("--project-url", default=DEFAULT_CURSEFORGE_PROJECT_URL)
    parser.add_argument("--token-env", default="CURSEFORGE_TOKEN")
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument(
        "--properties", type=Path, default=Path("gradle.properties")
    )
    parser.add_argument(
        "--build-gradle", type=Path, default=Path("build.gradle")
    )
    parser.add_argument("--changelog-file", type=Path)
    parser.add_argument("--changelog-url")
    parser.add_argument("--mapping-api-minimum-version")
    parser.add_argument("--github-output", type=Path)
    parser.add_argument("--github-step-summary", type=Path)
    return parser.parse_args(list(arguments) if arguments is not None else None)


def main(arguments: Iterable[str] | None = None) -> int:
    args = parse_args(arguments)
    try:
        target = inspect_target_environment(
            args.properties,
            args.build_gradle,
            mapping_api_minimum_override=args.mapping_api_minimum_version,
        )
        if args.changelog_file is not None:
            changelog = args.changelog_file.read_text(encoding="utf-8")
        elif args.changelog_url:
            changelog = render_release_notes(
                args.changelog_url,
                target.mapping_api_minimum_version,
                target.minecraft_version,
            )
        else:
            raise ValueError(
                "either --changelog-file or --changelog-url must be provided"
            )

        token = os.environ.get(args.token_env, "").strip()
        result = publish_to_curseforge(
            api_url=args.api_url,
            project_id=args.project_id,
            token=token,
            jar_path=args.jar,
            target=target,
            changelog=changelog,
        )

        if args.github_output is not None:
            with args.github_output.open("a", encoding="utf-8", newline="\n") as out:
                out.write(f"curseforge_file_id={result.file_id}\n")
        if args.github_step_summary is not None:
            append_step_summary(
                args.github_step_summary, result, target, args.project_url
            )

        print(
            f"Published {result.file_name} to CurseForge project {result.project_id} "
            f"(file ID: {result.file_id})."
        )
        return 0
    except (CurseForgePublishError, OSError, ValueError) as error:
        print(f"::error::{error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
