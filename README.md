# YSM Epic Fight Compat

[日本語](README.ja.md)

Renders the player model selected in official **Yes Steve Model (YSM)** through **Epic Fight**'s combat animation system. Outside Epic Fight's combat renderer, official YSM retains ownership of normal player rendering.

## Contents

- [Version branches](#version-branches)
- [Features](#features)
- [Installation and multiplayer](#installation-and-multiplayer)
- [Optional integrations](#optional-integrations)
- [Configuration](#configuration)
- [Model, equipment, and format notes](#model-equipment-and-format-notes)
- [Building](#building)
- [Documentation](#documentation)
- [Shared asset policy](#shared-asset-policy)
- [Credits](#credits)
- [License](#license)

## Version branches

| Minecraft | Loader | Java | Status | Branch |
| --- | --- | --- | --- | --- |
| 1.20.1 | Forge 47.4.10+ | 17 | Implemented | `mc/1.20.1` |
| 1.21.1 | NeoForge 21.1.235+ | 21 | Implemented | `mc/1.21.1` |

The `main` branch maintains project-wide documentation, maintenance policies, licensing, and reusable project assets. Buildable mod sources and exact dependency ranges are maintained on each `mc/<minecraft-version>` branch—switch to the matching branch before building or checking target-specific requirements.

## Features

- **Combat model rendering**: Displays official YSM player models in Epic Fight's first- and third-person combat rendering, falling back cleanly to Epic Fight's default mesh if a model cannot be converted.
- **Model formats**: Loads manifest folders (`ysm.json`), legacy flat folders (`main.json` + `arm.json` + PNG textures), and `.ysm` V2/V3 packages (including encrypted packages).
- **Animations, Molang, and effects**: Evaluates model-authored locomotion, secondary physics (`ysm.first_order`, `ysm.second_order`, `ysm.perlin_noise`), item-switch poses, Bedrock animation controllers, Molang scripts/functions, roulette/extra animations, sounds, and particles (including 1.20.1 legacy particle command syntax on 1.21.1).
- **Weapons, two-handed grips, and sub-entities**: Supports model-authored custom weapons, bows, projectiles, fishing hooks, and vehicles, plus analytical two-bone arm IK coupling that keeps two-handed weapons and sheathed blades (such as katanas, tachi, and battojutsu/iaido stances) aligned on YSM shoulder proportions.
- **Third-party renderer coexistence**: Works alongside cosmetic equipment renderers (such as Armourer's Workshop) that wrap Epic Fight's mesh draw calls or collapse occluded limb poses in first and third person.
- **Multiplayer synchronization**: Synchronizes selected models, textures, session configuration variables, script sync events (`ysm.sync`), weapon swing sound overrides, shield-block cooldowns, and owner-resolved cosmetic display policies, with bounded server-to-client model streaming and integrity-checked disk caches.
- **Optional mod integrations**: Integrates with Configured, Touhou Little Maid + EpicFight：TouhouLittleMaid (1.20.1), ParCool!, \[Official\] Epic ParCool, SWEM, and Oculus (1.20.1) / Iris Shaders (1.21.1).

## Installation and multiplayer

- **Required mods (both client and server)**: Official **Yes Steve Model** (`2.6.0+`), **Epic Fight** (`20.14.17+` on 1.20.1 Forge; `21.17.3.1+` below `21.18` on 1.21.1 NeoForge), and **[YSM Mapping API](https://github.com/sakuraimikoto33/YSM-Mapping-API)** (`0.1.8+` for the matching Minecraft version).
- **Dedicated server model delivery**: When a client does not have another player's (or supported maid's) selected model locally, the dedicated server streams a compressed, validated model bundle from its `config/yes_steve_model/` catalogs (`builtin`, `built`, `custom`, `auth`). Original `.ysm` archives and model-local audio bytes are never transmitted by this mod.
- **First-launch compatibility notice**: Official YSM registers a startup mod-loading warning when Epic Fight is present. On your **first launch**, this mod intentionally leaves that warning visible once so upstream's notice is acknowledged, sets `epicFightCompatibilityWarningShown = true`, and suppresses only that specific warning on subsequent launches.

## Optional integrations

These mods are optional for player-model compatibility. Install each integration's own required libraries when using it.

| Mod | Target | Integration behavior |
| --- | --- | --- |
| [Configured](https://www.curseforge.com/minecraft/mc-mods/configured) | Both | Client-only in-game configuration UI with an animation rate slider and per-model exclusion editors. |
| [Touhou Little Maid](https://www.curseforge.com/minecraft/mc-mods/touhou-little-maid) (`1.5.x`) + [EpicFight：TouhouLittleMaid](https://modrinth.com/mod/epicfight_touhoulittlemaid) (`1.1.x–1.3.x`) | 1.20.1 Forge | Renders maids with their selected YSM models during the Epic Fight task, including synchronized owner display policies and maid roulette audio. |
| [ParCool! ~ Minecraft Parkour ~](https://www.curseforge.com/minecraft/mc-mods/parcool) | Both | Plays matching `parcool:*` clips from the selected YSM model during supported parkour actions. |
| [\[Official\] Epic ParCool](https://www.curseforge.com/minecraft/mc-mods/official-epic-fight-x-parcool) | Both | Preserves Epic ParCool's own Chain movement and Wall movement animations, and stows held items / hides YSM replacement props when Epic ParCool's `fast_run` stows weapons on the back. |
| [Star Worm Equestrian (Upgrading Horses)](https://www.curseforge.com/minecraft/mc-mods/swem) (SWEM) | Both | Plays matching `swem:*` rider clips from the YSM model while riding a SWEM horse; horse rendering and mechanics are unchanged. |
| [Oculus](https://www.curseforge.com/minecraft/mc-mods/oculus) / [Iris Shaders](https://www.irisshaders.dev/) | Oculus (1.20.1)<br>Iris (1.21.1) | Exposes LabPBR normal/specular companion textures on fallback and server-streamed combat textures. On 1.21.1 Iris, also recovers combat PBR when resource reloads invalidate official YSM's PBR companions. |

- **1.21.1 maid status**: EpicFight：TouhouLittleMaid has no 1.21.1 release. Its adapter source is retained on `mc/1.21.1` for a future port and stays inactive without both mods installed; this does not establish compatibility with an unreleased port.
- **Cosmetic-only parkour and riding**: ParCool and SWEM integrations affect only the player's visual pose when matching clips exist in the YSM model. Hitboxes, movement, and combat mechanics are unchanged, and Epic Fight attacks, guarding, and hit reactions always take priority.

## Configuration

Configuration files are stored under `config/ysm_epicfight_compat/`:

| File | Scope |
| --- | --- |
| `ysm_epicfight_compat-client.toml` | Client display, evaluation rate, animation toggles, model replacement toggles, per-model exclusions, and client caches (`[client]`, `[client.cache]`, and all `[common.*]` tables). |
| `ysm_epicfight_compat-common.toml` | Global server transfer-cache settings (`[server.cache]`) for integrated and dedicated servers (not a per-world `serverconfig` file). |

Edit settings through Configured or directly in TOML; saved or reloaded changes apply immediately without restarting the game. Owner preferences and exclusion lists remain private to the owner's client—multiplayer synchronizes only the resolved display/pose decisions for the current state.

### Client display and evaluation — `[client]`

| Key | Default | Allowed values | Description |
| --- | --- | --- | --- |
| `suppressBattleModeOverlay` | `true` | `true` / `false` | Hides official YSM's top-left paper-doll overlay while Epic Fight battle mode is active. |
| `animationEvaluationRateLimitHz` | `60` | `30–240` or `0` (Unlimited) | Target maximum YSM animation, Molang script, and controller evaluations per second per model context. State changes can trigger earlier updates. |
| `epicFightCompatibilityWarningShown` | `false` | `true` / `false` | Automatically managed flag recording whether official YSM's startup Epic Fight notice has been shown once. Modpacks may pre-set `true` to skip the first-launch notice. |

- `animationEvaluationRateLimitHz` does **not** cap rendering FPS, cap game ticks, or alter animation playback speed; frames between evaluations reuse the latest YSM output composed against live Epic Fight combat joints.
- In Configured, the slider runs from **30 Hz through 240 Hz**, with **Unlimited (`0`) at the far right** (arrow keys step by `1 Hz`). Resetting restores `60`. Distance-based scheduling for eligible remote models (`16` / `32` / `64` blocks) still applies when set to `0`.

### Animation behavior — `[common.animations]`

| Key | Default | Description |
| --- | --- | --- |
| `useYsmHeldItemSwitchAnimations` | `true` | Plays YSM draw/switch poses when switching ordinary items rendered by Epic Fight. Model-authored replacement items follow `useYsmHeldItemModels` instead. |
| `useYsmMovementAnimations` | `true` | Uses YSM full-body locomotion animations when Epic Fight combat actions do not own the pose. |
| `useNaturalLadderAnimations` | `true` | Uses both arms to climb when a YSM dedicated ladder clip animates the arms, stowing ordinary items and hiding YSM replacement props. Requires `useYsmMovementAnimations` to be active and ladder states not excluded; applies to players. |
| `useYsmParCoolAnimations` | `true` | Enables supported `parcool:*` animations in battle mode (independent of ordinary movement settings). |
| `useYsmSwemAnimations` | `true` | Enables supported `swem:*` rider animations in battle mode (independent of ordinary movement and vehicle settings). |

ParCool and SWEM options (and their Configured editors) appear only when the corresponding mod is installed. Saved values in TOML are preserved—even across Configured's global Reset—when those mods are absent.

### Model replacements — `[common.models]`

| Key | Default | Description |
| --- | --- | --- |
| `useYsmHeldItemModels` | `true` | Uses model-authored custom weapons/tools and their hold/use/swing animations. Items without a model replacement remain rendered by Epic Fight. |
| `useYsmProjectileModels` | `true` | Uses model-authored projectile geometry when not governed by a held-item replacement. |
| `useYsmVehicleModels` | `true` | Uses model-authored vehicle geometry and matching YSM riding poses. Disabling this also returns vehicle riding poses and passenger offsets to Epic Fight. |

- **Sub-entity policy routing**: Fishing hooks always follow the fishing rod's held-item policy. Bow and trident projectiles follow the held-item policy when the model defines a steady held replacement for that weapon; otherwise (and for all crossbow projectiles) they follow `useYsmProjectileModels`.

### Model-specific exclusions — `[common.*.exclusions.*]`

All seven exclusion tables default to empty (`{}`). Each entry maps a **quoted YSM model ID** to selectors that disable an otherwise enabled feature for that model (exclusions never enable a feature whose main toggle is `false`).

| Table in `ysm_epicfight_compat-client.toml` | Accepted values per model | Max selectors / model |
| --- | --- | --- |
| `common.models.exclusions.heldItemModelExclusions` | Item IDs or `#item_tags` | `256` |
| `common.models.exclusions.projectileModelExclusions` | Entity-type IDs or `#entity_type_tags` | `256` |
| `common.models.exclusions.vehicleModelExclusions` | Entity-type IDs or `#entity_type_tags` | `256` |
| `common.animations.exclusions.heldItemSwitchAnimationExclusions` | Item IDs or `#item_tags` (`minecraft:air` = switching to empty hand) | `256` |
| `common.animations.exclusions.movementAnimationExclusions` | Movement state names listed below | `14` |
| `common.animations.exclusions.parcoolAnimationExclusions` | Short ParCool action names listed below (no `parcool:` prefix) | `37` |
| `common.animations.exclusions.swemAnimationExclusions` | Short SWEM rider names listed below (no `swem:` prefix) | `11` |

#### Rules and validation

- **Quoting & normalization**: Always quote model IDs (e.g., `"example/model"`) so `/` and `.` are not parsed as nested TOML keys. Model IDs are trimmed and matched case-insensitively (`Locale.ROOT`), up to `256` models per table and `256` characters per ID/selector. Wildcards (`*`) are not supported.
- **Namespaces & tags**: Item and entity IDs/tags without a namespace default to `minecraft:`. Use loader-appropriate item tags for your target—for example, `"#forge:tools/bows"` on **1.20.1 Forge** vs `"#c:tools/bow"` (or vanilla tags such as `"#minecraft:swords"`) on **1.21.1 NeoForge**.
- **Whole-table validation**: If a hand-edited table contains an unknown movement/ParCool/SWEM name, an invalid selector, control characters, duplicate case-insensitive model keys, or exceeds its selector limit, that exclusion table falls back to empty until corrected.
- **Configured UI tip**: Open Configured **while inside a world** so your currently selected YSM model is automatically added as an editable row (opening from the title screen shows only previously saved non-empty model rows). Empty rows are omitted on save.

#### Example (`ysm_epicfight_compat-client.toml`)

```toml
[common.models.exclusions.heldItemModelExclusions]
# Use "#forge:tools/bows" on 1.20.1 Forge, or "#c:tools/bow" on 1.21.1 NeoForge
"example/model" = ["minecraft:diamond_sword", "#minecraft:swords"]

[common.models.exclusions.projectileModelExclusions]
"example/model" = ["minecraft:arrow", "#minecraft:arrows"]

[common.models.exclusions.vehicleModelExclusions]
"example/model" = ["minecraft:boat"]

[common.animations.exclusions.heldItemSwitchAnimationExclusions]
"example/model" = ["minecraft:air"]

[common.animations.exclusions.movementAnimationExclusions]
"example/model" = ["run", "ladder_up"]

[common.animations.exclusions.parcoolAnimationExclusions]
"example/model" = ["fast_running", "roll_front"]

[common.animations.exclusions.swemAnimationExclusions]
"example/model" = ["gallop", "jump_lv2"]
```

#### Allowed state and action names

- **Movement (`movementAnimationExclusions`)**:
  ```text
  walk, run, sneak_idle, sneak_move, jump, creative_flight, elytra_flight,
  swim, water_idle, crawl_idle, crawl_move, ladder_idle, ladder_up, ladder_down
  ```
- **ParCool (`parcoolAnimationExclusions`)**:
  ```text
  backward_wall_jump, cat_leap, climb_up, cling_to_cliff,
  cling_to_cliff_left, cling_to_cliff_right, dive_animation_host, dive_into_water,
  dodge_front, dodge_back, dodge_left, dodge_right, fast_running, fast_swim,
  flipping_front, flipping_back, horizontal_wall_run_right, horizontal_wall_run_left,
  vertical_wall_run, jump_from_bar, hang, hang_vertical, kong_vault,
  speed_vault_left, speed_vault_right, roll_front, roll_back, roll_left, roll_right,
  sliding, tap, wall_jump_left, wall_jump_right, wall_slide_left, wall_slide_right,
  jump_charging, charge_jump, ride_zipline
  ```
- **SWEM (`swemAnimationExclusions`)**:
  ```text
  idle, walk, trot, canter, canter_ext, gallop,
  jump_lv1, jump_lv2, jump_lv3, jump_lv4, jump_lv5
  ```

### Caches — `[client.cache]` and `[server.cache]`

| File & table | Key | Default | Range | Effect |
| --- | --- | --- | --- | --- |
| Client (`[client.cache]`) | `clientModelMemoryCacheTargetCount` | `64` | `8–512` | Soft target for converted models kept in RAM. Active and pending models are protected from eviction. |
| Client (`[client.cache]`) | `clientModelDiskCacheMiB` | `64` | `0–4096` MiB | Disk cap for parsed local models (`cache/client`). `0` disables and clears it. |
| Client (`[client.cache]`) | `remoteModelDiskCacheMiB` | `64` | `0–4096` MiB | Disk cap for server-streamed models (`cache/remote`). `0` disables and clears it. |
| Common (`[server.cache]`) | `serverModelDiskCacheEnabled` | `true` | `true` / `false` | Persists encoded transfer bundles (`cache/server`). `false` bypasses disk I/O without deleting existing files while keeping the bounded in-memory cache active. |
| Common (`[server.cache]`) | `serverModelDiskCacheMiB` | `256` | `0–4096` MiB | Disk cap for server transfer bundles. `0` disables persistence and clears entries during maintenance while `serverModelDiskCacheEnabled` is `true`. |

Disk caches live under `config/ysm_epicfight_compat/cache/{client,remote,server}` as hashed, integrity-checked binary envelopes and are pruned lazily during cache access or maintenance.

## Model, equipment, and format notes

- **Catalog discovery & geometry scope**: Models are resolved from `config/yes_steve_model/{builtin,built,custom,auth}` (and `/ysm reload` or `/ysm model reload` refreshes cached combat conversions automatically after reload completion). Bedrock `1.12.0+` `minecraft:geometry` cube meshes, subpixel box UVs, `ysmGlow*` full-bright bones, `all_cutout`, and `render_layers_first` are supported; JSON `poly_mesh`, per-face `uv_rotation`, and legacy `1.8.0`/`1.10.0` schemas are not parsed.
- **Armor, elytra, and held items**: Converted player meshes hide standard armor and head-equipment layers; elytra render only when the model provides a single unambiguous `ElytraLocator` bone. Ordinary held items follow displayed hands (or unambiguous form-specific `RightHandLocator`/`LeftHandLocator` bones up to `*8` on non-humanoid forms) and stow/align cleanly during coupled two-handed combat stances.
- **Non-humanoid forms**: Structurally recognized non-humanoid roots and companion subtrees preserve their model-authored motion; this mod does not synthesize new combat animations for non-humanoid rigs.
- **Session variables & UI input**: Ordinary configuration variables (`v.*`) set via YSM's extra-animation/config UI are synchronized for the current session, preserved when returning from the End, and reset upon player death or dimension change. Closing a GUI screen (such as YSM's roulette wheel) consumes the closing click so it does not trigger an unintended weapon swing.

## Building

Switch to the target branch (`mc/1.20.1` with **Java 17**, or `mc/1.21.1` with **Java 21**) with **Git** available on `PATH`:

```powershell
./gradlew.bat build
```

- **Distributable artifact**: `build/libs/ysm-epicfight-compat-mc<mc-version>-<mod-version>-all.jar` (bundles `zstd-jni` via Jar-in-Jar; `YSM Mapping API` remains an external runtime dependency). On `mc/1.20.1`, always distribute the `-all.jar` rather than the unshaded slim `.jar`.
- **YSM Mapping API resolution**: By default, `settings.gradle` queries `YSM-Mapping-API` Git tags to select the latest compatible release for the branch's Minecraft target. For offline builds, `--configuration-cache`, or local cross-repository development, pass an explicit local checkout with `-PysmMappingApiPath=<path-to-YSM-Mapping-API>`.
- **Verification & benchmarks**: `./gradlew.bat check` runs unit tests and `verifyDistributions` bytecode/metadata audits; `./gradlew.bat animationBenchmark` runs the opt-in synthetic animation benchmark suite.

## Documentation

- [Implementation details](docs/implementation.md)

## Shared asset policy

Project artwork, screenshots, documentation templates, and other files reused across Minecraft versions belong in `assets/` on `main` when such files are added.

- Keep editable source files when they are required to update a generated asset.
- Record the author, license, and source for third-party material.
- Use stable, descriptive file names and avoid Minecraft-version-specific content.
- Do not store dependency jars, build outputs, game files, or model packages in shared assets.
- Keep assets used by only one Minecraft version on that version branch.

## Credits

- [Yes Steve Model](https://modrinth.com/mod/yes-steve-model) — YesSteveModel team.
- [Epic Fight](https://www.curseforge.com/minecraft/mc-mods/epic-fight-mod) — Antikythera Studios.

## License

This project is licensed under the [MIT License](LICENSE).
