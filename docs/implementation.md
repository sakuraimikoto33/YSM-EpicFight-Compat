# Implementation details

[日本語](implementation.ja.md)

User-facing options, defaults, value ranges, and exclusion syntax are documented in [README: Configuration](../README.md#configuration).

> **Note on maid integration**: `EpicFight_TouhouLittleMaid` has no `1.21.1` release. Maid integration is unavailable on this target; maid-related references below document the retained, inactive adapter code preserved for a future port.

## Contents

1. [Target baseline and build contracts](#1-target-baseline-and-build-contracts)
2. [Rendering ownership and third-party coexistence](#2-rendering-ownership-and-third-party-coexistence)
3. [Model loading, package decoders, and input boundaries](#3-model-loading-package-decoders-and-input-boundaries)
4. [Mesh compilation, structural rigging, and pose composition](#4-mesh-compilation-structural-rigging-and-pose-composition)
5. [Animation selection, ownership priority, and transitions](#5-animation-selection-ownership-priority-and-transitions)
6. [Molang engine, controllers, and script runtime](#6-molang-engine-controllers-and-script-runtime)
7. [Sounds, particles, and inventory preview isolation](#7-sounds-particles-and-inventory-preview-isolation)
8. [Evaluation scheduling and secondary motion](#8-evaluation-scheduling-and-secondary-motion)
9. [Held items, two-handed IK coupling, and equipment layers](#9-held-items-two-handed-ik-coupling-and-equipment-layers)
10. [Textures, materials, GPU skinning, and Iris PBR](#10-textures-materials-gpu-skinning-and-iris-pbr)
11. [Multiplayer synchronization and model transfers](#11-multiplayer-synchronization-and-model-transfers)
12. [Persistent caches, lifecycle, optional adapters, and source layout](#12-persistent-caches-lifecycle-optional-adapters-and-source-layout)

---

## 1. Target baseline and build contracts

This branch targets **Minecraft 1.21.1** on **NeoForge `21.1.235+`** (**Java 21**), compiled against **Epic Fight `21.17.3.1+` (`< 21.18`)** and **`YSM-Mapping-API` `0.1.8+`** using ModDevGradle `2.0.141` (exact ranges in `gradle.properties`).

- **YSM Mapping API resolution**: `YSM-Mapping-API` (`side="BOTH"`) is a required external runtime dependency (`compileOnly`, never embedded). During `settings.gradle` evaluation, `gradle/ysm-mapping-api.settings.gradle` verifies `ysm_mapping_api_version == ysm_mapping_api_version_range`, queries remote tags (`git ls-remote --refs --tags`) for the highest stable `<semver>-mc1.21.1` tag at or above that floor, and registers a Gradle `sourceControl` module (`net.okitsu.ysmmapping:api`). Passing `-PysmMappingApiPath=<dir>` switches to `includeBuild` for offline builds, `--configuration-cache`, or local cross-repository changes.
- **Packaging, official-name refmap, and distribution checks**: `com.github.luben:zstd-jni:1.5.6-3` is bundled via ModDevGradle `jarJar` directly into `ysm-epicfight-compat-mc1.21.1-<mod-version>-all.jar` (`archiveClassifier = 'all'`). Because NeoForge uses official Mojang names in production, `src/main/resources/ysm_epicfight_compat.refmap.json` remains empty for vanilla accessors while `YsmReferenceMapper` resolves official-YSM aliases dynamically at runtime. `verifyDistributions` (attached to `check`) audits optional-mod bytecode isolation, empty vanilla refmaps, absence of YSM/Mapping API classes, and `requests-v1.json` contracts.
- **Side parity**: Required dependencies (`yes_steve_model`, `epicfight`, `ysm_mapping_api`) declare `type="required"`, `side="BOTH"`, and `ordering="AFTER"` in `META-INF/neoforge.mods.toml`, and `CompatNetwork` registers all 24 `CustomPacketPayload` types on a mandatory `PayloadRegistrar` (`PROTOCOL = "1"`, rejecting unilateral client-only or server-only connections).

---

## 2. Rendering ownership and third-party coexistence

### Combat render handoff

- Official Yes Steve Model (YSM) owns normal player rendering. When Epic Fight's player patch enables `overrideRender()` (excluding Epic Fight's vanilla-model debugging mode), `CombatRenderInterceptor` (`RenderPlayerEvent.Pre` at `HIGHEST` priority) routes the player through Epic Fight's patched renderer (`RenderEngine.getInstance()`) and cancels the normal pass. For GUI local-player draws (`partialTick == 0.0F || 1.0F`), `CombatRenderInterceptor` temporarily applies `setModelYRotInGui` and a `+0.1Y` offset while rendering the armature model.
- `CombatPlayerRenderer` (registered on `EpicFightClientEventHooks.Registry.ADD_PATCHED_ENTITY` at `Integer.MIN_VALUE` priority) supplies a converted `CompatHumanoidMesh` (`HumanoidMesh` subclass) via `CombatMeshResolver` using the player's resolved model and texture (`PlayerSelectionResolver`, cached for `20` ticks per `(UUID, Level)`). Any missing, pending, or failed conversion falls back to Epic Fight's default slim/wide mesh (`getSkin().model().id()`). `CombatFirstPersonMixin` binds the same resolver to Epic Fight's `FirstPersonRenderer`.
- Official YSM's obfuscated classes and members are accessed solely through semantic `YSM-Mapping-API` contracts (`src/main/resources/META-INF/ysm-mapping-api/requests-v1.json`), `ysmref/*Alias` stubs, `YsmMappingMixinPlugin`, and `YsmReferenceMapper`. Optional third-party integrations use scoped adapters, `MethodHandles`/reflection, and string-targeted `@Pseudo` Mixins so absent mods never enter ordinary class linkage.

### Non-`@Redirect` primary body-draw arming and zero-scale limb recovery

To coexist with third-party cosmetic/armor renderers (such as Armourer's Workshop) that `@Redirect` `SkinnedMesh#draw` in `PatchedLivingEntityRenderer#render` and replace armor-occluded joints in `overridePoses` with zero-scale matrices:

- **One-shot primary draw claim (`ModelLayerOrder`)**: Rather than redirecting `SkinnedMesh#draw`, `PatchedLivingEntityRendererMixin` `@Inject`s immediately before `getOverlayCoord` (invoked only for the primary body pass; decoration overlays pass `NO_OVERLAY`), recording `patch.getArmature().getPoseMatrices()` as `canonicalBodyPoses` and arming `RenderFrameContext.armPrimaryBodyDraw`. Inside `CompatHumanoidMesh#draw`, `claimPrimaryBodyDraw(this)` consumes that token once so decoration overlays or nested draws cannot re-trigger `render_layers_first` or inherit `all_cutout` primary-body culling. If a wrapper skips `CompatHumanoidMesh#draw`, `disarmPrimaryBodyDraw` clears the token before `EntityDecorations#listDecorationOverlays`, at `renderLayer`, and at `render` `RETURN`.
- **Canonical pose restoration**: `AttachmentArmatureMixin` captures pre-wrapper first-person poses (`recordFirstPersonBodyPoses`) on `Armature#getPoseAsTransformMatrix`. When `CompatHumanoidMesh#draw` receives a shallow-copied `overridePoses` array (`canonicalBodyPoses != suppliedPoses`, matching length `>= 20`, all finite, at least one shared matrix reference `candidate == expected`, and every replaced slot collapsed with `|det3x3| < 1.0E-8F`), `RenderFrameContext.resolveBodyInputPoses` restores `canonicalBodyPoses` so connected YSM bone hierarchies do not collapse and `sameBodyPoseSource` layer attachment tracking stays intact.

### First-person camera-relative root basis correction

- When Epic Fight's first-person `PovSettings` are `null` or use `RootTransformation.CAMERA`, Epic Fight 21.17's camera-relative root (`incoming * T(-eye)`) omits camera pitch and view-relative yaw compared to its world-facing root (`incoming * Rx(pitch) * Ry(relYaw) * T(-eye)`), whereas canonical full-body YSM poses (custom-bow draw/release, custom-bow ending blends, and unanchored model-space `AUTHORED_SUBTREE` branches) are authored in world-facing model space around the standing eye pivot.
- `FirstPersonRenderScopeMixin` (`RenderEngine#epicfight$renderHand`) wraps first-person hand rendering in `RenderFrameContext.pushFirstPerson` and computes `FirstPersonPoseTransform.forCameraRelativePose` (`T(0, eye, 0) * Rx(pitch) * Ry(relYaw) * T(0, -eye, 0)` after validating finite non-singular `incoming`, with double-precision `wrapDegrees((double) viewYaw - modelYaw)`).
- `AuxiliaryPoseMatrices` applies `fullBodyPoseTransform` only to canonical YSM full-body skins, custom-bow ending blend sources, and model-space authored roots—never to Epic Fight's native first-person arms. When `DisplayedBoneQueries` requires bone publication in first person, `CompatHumanoidMesh#draw` composes an untransformed model-space pose first without re-running scripts or sampling.

---

## 3. Model loading, package decoders, and input boundaries

### Catalogs and folder / package formats

`LocalModelRepository` discovers models from `config/yes_steve_model/{builtin,built,custom,auth}` and converges all supported formats onto `ModelBundle`:

- **Manifest folders (`ysm.json`)**: Supports structured geometry, animation/controller maps, `files.function_path` (default `functions`), LabPBR `_n`/`_s` texture companions, scale, and `merge_multiline_expr`, `all_cutout`, and `render_layers_first` properties.
- **Legacy flat folders**: Require `main.json`, `arm.json` (presence-checked to distinguish player model folders), and at least one `.png` other than `arrow.png` (`arrow.png` is excluded from selectable player textures). Optional `ysm_width_scale` / `ysm_height_scale` are read from `minecraft:geometry[0].description` (default `0.7`).
- **Legacy `YSGP` V2 `.ysm` packages (`V2PackageDecoder`)**: Validates the 24-byte header (`MAGIC = 0x59534750` `"YSGP"`, `version == 2`, 16-byte `MD5` body checksum; unknown `YSGP` versions are rejected without falling through to V3), decrypts named entries in memory (`AES/CBC/PKCS5Padding` with MD5-seeded `java.util.Random` key unwrapping + zlib `Inflater`), and applies flat-folder rules. Cache digests hash canonical decoded asset names and bytes, independent of archive entry order or random encryption IVs.
- **V3 `.ysm` packages (`V3PackageDecoder` & `V3BinaryPackageParser`)**: Verifies the crypto-v3 envelope and 64-byte trailer (`City64`-seeded `RollingXChaCha` + `Twister64` whitening removal + 10-bit padding skip + normalized Zstandard block headers `^ 0xD4E9` expanded via `ZstdInputStream`). `V3BinaryPackageParser` supports all three binary schema generations: `< 4` (early legacy), `4..15` (adding `render_layers_first` at `> 4`, controllers/sounds at `> 9`, PBR companions, and `all_cutout` at `>= 15`), and `>= 16` (Molang functions, split vehicle/projectile sections at `>= 26`, controller sounds at `> 26`, and `merge_multiline_expr` at `>= 32`).

### Geometry scope, default animation inheritance, and bounds

- **Bedrock geometry rules (`BedrockGeometryParser`)**: Parses `minecraft:geometry[0]` (`1.12.0+` schema) `cubes` with box UVs or per-face `{uv, uv_size}`. Subpixel cube dimensions whose box UV rounds down to zero width/height still retain geometrically non-zero faces (sampling a texel point/row rather than hiding the cube), while explicit per-face zero `uv_size` omits that face. Zero-thickness planes (`extent <= 1e-8`) emit one side when `all_cutout == false` to avoid z-fighting, and both opposite-winding sides when `all_cutout == true` so back-face-culled models stay two-sided. Legacy `1.8.0`/`1.10.0` root `"geometry.*"` objects, JSON `poly_mesh`, per-face `uv_rotation`, and Bedrock JSON `"locators"` maps are not parsed (`ElytraLocator` and `Tool`/`HandLocator` anchors are matched as bones).
- **Default animation inheritance (`OfficialDefaultAnimationLibrary`)**: Fills missing animation clips in non-primary models from official YSM's primary `default/ysm.json` (resolved from the `yes_steve_model` mod file via `ModList`, then classloader resources, then disk `builtin/default`), preserving `default`'s own `merge_multiline_expr` mode on inherited clips.
- **Validation caps**: Manifest `<= 4 MiB`; geometry/animation JSON `<= 64 MiB`; single texture `<= 128 MiB`; `.ysm` archive `<= 256 MiB`; V2/V3 expanded package bytes `<= 512 MiB`; flat directory files `<= 4,096`; Molang functions (`ModelFunctionAssets`) `<= 4,096` files (walk depth `16`, `<= 1 MiB` per source, `<= 16 MiB` total); controllers `<= 4,096` (`<= 65,536` states, `<= 1,000,000` entries). Invalid models fail closed in isolation and never write raw `.ysm` archives or model-local audio bytes to caches or network payloads.

---

## 4. Mesh compilation, structural rigging, and pose composition

### Vertex compilation and humanoid / auxiliary bone layout

- **`SkinMeshCompiler`**: Accumulates Bedrock bone transforms, deduplicates vertices at `1/1000` position, `1/100` normal, and `1/4096` UV precision together with joint index (preserving UV seams), pre-populates 12 empty vanilla part stubs (`head`..`rightPants`), and separates geometry directly attached to case-sensitive `ysmGlow*` bones into a full-bright submesh (not inherited by child bones).
- **`HumanoidRig` & `ModelJointPivots`**: Maps normalized bone roles to Epic Fight's `20` humanoid joints (`0..19`; `AllHead` is chest-anchored so head skinning starts at `MHead`/`Head`; accessory aliases such as `skirt` -> `TORSO` and `breast`/`cape`/`elytra*` -> `CHEST` inherit skinning without acting as major rig controls). Standard 20-joint player armatures estimate upper-limb pivots from primary segment vertex top rings (`0.05F` epsilon), whereas extended armatures (`> 20` joints, retained for the maid adapter contract) use authored Bedrock `RightArm`/`LeftArm` pivots. Spine pivots (`TORSO`, `CHEST`, `HEAD`) use clustered central bone anchors (`0.0025F` squared tolerance), and `Tool` pivots fall back through `RankedAnchors` (faced `Hand` centroid -> `Forearm` distal ring -> empty `Hand` pivot -> `Arm` distal ring).
- **`AuxiliaryBoneLayout`**: Assigns parent-first skinning indices within Epic Fight's `1,000`-pose palette (`20` humanoid + up to `980` auxiliary bones). Models exceeding `980` bones are not rejected: overflow bones past index `979` fall back to their nearest ancestor's humanoid joint (`0..19`, default `ROOT`), and structural rig analysis falls back to `legacyPlan`.

### Structural non-humanoid / hybrid subtrees (`RigBindingPlan`)

`RigBindingPlan` enforces an adversarial budget of `MAX_ANALYSIS_STEPS = 1,000,000` (clearing automatic `AUTHORED_SUBTREE` assignments on overflow) to separate humanoid combat branches from connected model-authored subtrees:

1. **Pure non-humanoid rigs**: When no anatomical major bone (`HEAD`, `TORSO`, `CHEST`, `ARM`, `FOREARM`, `THIGH`, `LEG`) exists, root branches (`directJoint < 0 || ROOT`) stay model-space `AUTHORED_SUBTREE`, while isolated `Hand`/`Tool` islands remain `EPIC_RETARGETED` for sparse first-person rigs.
2. **Companion / head-held subtrees**: Alongside humanoid anatomy, a `TORSO`-rooted 5-limb branch whose `LEFT_TOOL` and `RIGHT_TOOL` both sit under `HEAD -> HAND -> TOOL` with neither hand under an arm marks its unshared root `AUTHORED_SUBTREE` (anchored to its parent humanoid skin via `parentDisplayedSkin * inv(nativeParent) * nativePose`, collapsing cleanly if `|det(nativeParent)| <= 1e-12`).
3. **Dataflow preservation (`BoneSelection.AUTHORED_ONLY`)**: On hybrid rigs, even when humanoid `HOLD` clips/controllers are suppressed during combat or natural ladder climbing, their keyframe expressions still evaluate via `PoseOnlyEnvironment` so variable assignments flow into non-humanoid branches without emitting humanoid bone writes, sounds, particles, or `ysm.sync`.

### Pose domains and affine blending (`AuxiliaryPoseMatrices`)

`ParallelAnimationProgram` evaluates model animations independently of Epic Fight's animator, and `AuxiliaryPoseMatrices` composes four pose domains:

| Pose domain | Composition rule |
| --- | --- |
| Epic Fight-owned humanoid | Live Epic Fight major joints (`0..19`) composed with compatible auxiliary bone deltas and visibility scales (`< 0.01` hides geometry). |
| YSM-owned full body | Connected model-authored pose covering root, torso, head, limbs, and descendants. |
| Authored subtree | Model-space hierarchy, or rebased onto a single parent Epic Fight joint anchor. |
| Model-authored held prop | Required authored parent chain rebased onto the active `Tool` joint. |

- **Shear-free attachment rotation**: Up to `12` Newton-Schulz polar decomposition iterations extract pure orthonormal rotations from `(C * S)` (correcting negative determinants) so non-uniform model scales (`widthScale != heightScale`) never shear held items or equipment layers.
- **Full-body blend decomposition**: `MovementPoseTransition` blends full-body poses in unscaled model space (`S^-1 * world * S`) across three independent per-entity channels (`firstPerson`, `thirdPerson`, `inventory`), decomposing pivot-centered matrices into `(translation, shortestPathQuaternion, linearResidual)` so mirror scales remain continuous. Blends run over `3` ticks on entering, leaving, or switching YSM/mod locomotion states (preserving the active blend origin on rapid state alternation to prevent pose pinning, and resetting after `> 20` unobserved ticks), while Epic Fight combat actions take ownership immediately.

---

## 5. Animation selection, ownership priority, and transitions

### Selector precedence and main-state priority

- **Item & entity selectors (`AnimationConditionMatcher`)**: Item condition clips (`hold_*`, `use_*`, `swing*`, `armor_*`, and `ctrl.*` queries) resolve in strict order: `$exact_item_id` > lexicographic `#item_tag` > `:category` (`empty`; `charged_crossbow`/`crossbow` via `DataComponents.CHARGED_PROJECTILES`; `fishing`/`fishing_rod`; `sword` > `axe` > `pickaxe` > `shovel` > `hoe` > `shield` > `throwable_potion`; `UseAnim` categories) > `:default` > unqualified hand fallback (`hold_mainhand`, `swing_hand`, etc.). Undamaged item change detection uses `ItemStack.matches` across `DataComponentMap`s (`isSameItem` when damaged). Vehicle/passenger clips resolve `$entity_id` then `#entity_tag`. DataComponent (`[...]`) and NBT (`{...}`) predicates are intentionally not parsed in clip/controller condition names.
- **Main-clip priority (`AutomaticAnimationSelector`)**: `death` -> `riptide` -> `sleep` -> `attacked` (hurt-edge window) -> optional mod clip (`swem:*` over `parcool:*`, when `hurtTime <= 0` and unblocked) -> mounted (`boat` / `ride_pig` / `ride` / `sit`, or `idle` when `useYsmVehicleModels` is disabled) -> `MovementAnimationType` (`swim` > `crawl_move`/`crawl_idle` at `|walkSpeed| > 0.05` > `ladder_up`/`ladder_down`/`ladder_stillness` from `y - yo` > `fly` > `elytra_fly` > `swim_stand` > `jump` > `sneak`/`sneaking` > `run` > `walk` > `idle`/`new_idle_empty`).
- **Roulette / extra & mounted full-body composition**: Every non-automatic clip is indexed in `rouletteClips` by full name and `.`-suffix fallback (e.g., `animation.model.extra0` -> `extra0`). Pose-bearing roulette (`extra*`) and mounted (`boat`, `ride_pig`, `ride`, `sit`, `vehicle*`, and `player.vehicle`) states compose `pre_parallel*`, main/hold/passenger/armor/controller layers, and post-`parallel*` in one unified `wholeModelPose` hierarchy (`replaceEpicFightPose = true`) with `3`-tick `MovementPoseTransition` keys while yielding immediately to Epic Fight combat actions (`epicFightActionActive`); timeline-only `extra*` clips fire without replacing Epic Fight's body pose. While active, `ctrl.playing_extra_animation == 1.0`; when a local player's one-shot (`ONCE`) roulette clip finishes outside inventory preview, `OfficialRoamingVariables` dispatches official YSM's stop packet once.

### Combat priority, orientation, ladders, bows, and Epic ParCool `fast_run`

- **Pose ownership split (`EpicFightPoseOwnership`)**: `actionOwnsPose` gates general YSM locomotion, mounted, roulette, and item-switch ownership (checking exact `ACTION_MOTIONS` membership so Epic Fight's `IDLE`/`INACTION` alias does not block creative flight, while allowing passive `CLIMB` locks on ladders). `combatActionOwnsPose` gates ParCool/SWEM poses (ignoring `INACTION`, `LANDING_RECOVERY`, and movement locks, while unwrapping `LinkAnimation#getRealAnimation` to catch `AttackAnimation`/`GuardAnimation` startup frames).
- **Body orientation & head tracking**: Aligns outer body yaw (`officialBodyYaw`) on YSM-owned creative-flight, crawl, mod, mounted, and roulette states and wall-facing yaw on ladders without double-applying Epic Fight's swim pitch. Reproduces official YSM's terminal `Head` post-layer (`+ysm.head_pitch`, `+ysm.head_yaw`) across custom full-body actions, crawl, mod, mounted, roulette, and stationary item-switch states (both tracking camera look and canceling authored `+ysm.head_*` head-lock tracks), while suppressing head tracking in `swim`/`water_idle`, restricting ladders to unauthored pitch, and restricting land/flight locomotion to unauthored axes.
- **Ladders & ordinary main-hand bows**: Natural ladder climbing requires a dedicated YSM ladder clip with left-arm motion, removing `HOLD` layers, synthesizing a mirrored right climbing arm when absent, stowing ordinary items, and hiding custom held props. Because Epic Fight attaches ordinary main-hand bows to the left `Tool` joint, non-replaced `hold_mainhand:bow` / `hold_mainhand$minecraft:bow` poses are X-mirrored (`MIRROR_X`) during item switches and non-natural ladder climbs (synthesizing a mirrored right climbing arm on ladders even when `useNaturalLadderAnimations = false`).
- **Epic ParCool `fast_run` back-stowed weapons**: When `epicparcool:biped/fast_run` is active/queued and Epic Fight's `SET_TOOLS_BACK` attaches both hands to `ToolHolderArmature#backToolJoint()`, YSM `parcool:fast_running` and fallback `RUN` poses suppress `HOLD` arm layers and hide active YSM held-item replacement geometry so weapons stay stowed on the back without duplicate hand props.
- **Swing & custom-bow release latching**: `AnimationConditionMatcher` maps `AttackAnimation` phases and non-bow `ReboundAnimation`s to `SWING` (excluding ordinary bow rebounds). For custom full-body bows (`swing:bow` / `swing$minecraft:bow`), `FullBodySwingState` latches release playback across its full duration, guarantees at least one sample at exact `elapsed == duration`, and then blends back over `3` ticks.

---

## 6. Molang engine, controllers, and script runtime

### Typed and imperative `ExpressionEngine`

`ExpressionEngine` implements an isolated, bounded Molang and YSM script evaluator (`65,536` max source chars; `16,384` max tokens, string chars, and runtime AST operations per evaluation scope; `128` max AST depth and call arguments; `1,024` max loop iterations and list literal length; `4,096` compiled-expression cache entries and per-entity typed variable slots):

- **Values & operators**: Supports finite `double` numbers (`NaN`/`Infinity` and `/ 0` sanitize to `0.0`; `==`/`!=` use `1e-6` tolerance), booleans, `null`, strings (which map to deterministic negative numeric markers `-1e18 - slot * 4096` in legacy numeric comparisons), immutable `List` (`[...]`) and `Map` structs (max `4,096` total elements, depth `16`), postfix `expr[i]` and `expr.member` (copy-on-write writable on `v.*`/`t.*` roots, plus automatic nested map lookup/assignment on dotted `v.foo.bar`), `??` (presence coalescing), compound assignments (`+=`, `-=`, `*=`, `/=`, `%=`), `loop`, `for_each`, `break`, `continue`, and `return`.
- **Math & trigonometry**: `math.sin`/`math.cos` take **degrees**, whereas `math.asin`/`math.acos`/`math.atan`/`math.atan2` return **radians**; RNG helpers (`math.random`, `math.randomi`, `math.die_roll`, `math.die_roll_integer`) run synchronously seeded per entity UUID.
- **Variable resolution order (`EntityAnimationEnvironment`)**:
  1. Active Bedrock controller `StateVariable` (`remap_curve` output)
  2. Function-local temporary (`t.*` / `temp.*`, isolated per `fn.*` call frame)
  3. Inventory preview roaming override (`preview` mode)
  4. Official YSM live roaming variable (`v.roaming.*` / `variable.roaming.*` via `OfficialRoamingVariables`)
  5. Synchronized configuration variable override (`OfficialConfigurationVariables`, up to `256` non-roaming `v.*` entries)
  6. Model-local assigned variable (`typedVariables` / `variables`)
  7. Read-only fallback to non-zero official YSM provider values
  8. Default `0.0` (`hasVariable == false`)
- **Remote roaming write guard (`RoamingProviderWriteGuard`)**: When Epic Fight combat rendering owns a remote player, `YsmRoamingProviderBindingMixin` wraps official YSM's roaming provider in a dynamic `Proxy` that drops background native YSM `valueSetter` writes while preserving network packet updates on the backing provider; remote `v.roaming.*` writes in the compat evaluator are likewise blocked.

### Queries (`query.*`, `ysm.*`, `ctrl.*`, and `->`)

- **Entity, world, and combat queries**: Standard `query.*` scalars/functions (`position`, `rotation_to_camera`, `biome_has_*`, `relative_block_has_*` within `+-8` blocks, `is_item_name_any`, `equipped_item_*`, durability) and `ysm.*` queries (`head_yaw`/`pitch`, `person_view`, `is_close_eyes`, `weather`, `elytra_rot_*`, shoulder parrots, vanilla 1.21 `BLOCK_INTERACTION_RANGE` / `ENTITY_INTERACTION_RANGE` / `GRAVITY` + `NeoForgeMod` `SWIM_SPEED` / `NAMETAG_DISTANCE` attributes, `ysm.step_height_addition` computed by subtracting `DefaultAttributes` base step height from `Attributes.STEP_HEIGHT` so unmodified players retain `0.0`, `mod_version`, data-driven `equipped_enchantment_level` via `entity.registryAccess()`, `effect_level`, `relative_block_name*`).
- **Special runtime queries**:
  - `ysm.bone_rot`, `ysm.bone_pos`, `ysm.bone_scale`, `ysm.bone_pivot_abs`: Read exact-name `{x, y, z}` snapshots (`DisplayedBoneQueries`, up to `1,000` bones, degrees and model units, first-person view transforms excluded) from the previous completed frame; bone capture runs lazily only after a bone query is requested.
  - `ysm.ground_speed2`: Reads official YSM's float query through a `MappedMolangQuery` dynamic proxy on available client players (`0.0` otherwise).
  - `ysm.in_shield_block_cooldown`: Active for `5` entity ticks after an identity-verified server shield-block event (`ShieldBlockObserverMixin` on `CommonHooks.onDamageBlock` checking `LivingShieldBlockEvent#getBlocked` -> `ServerShieldBlockObserver` -> `ShieldBlockMessage` -> `ClientShieldBlockState`).
  - `ysm.keyboard`, `ysm.mouse` (`0..7`), `ysm.hit_target_id`, `ysm.hit_target_type`: Active only for the local player during focused gameplay with `screen == null`.
  - Typed entity references (`ysm.projectile_owner -> expr`): Evaluates `expr` against a read-only `EntityReferenceEnvironment` allowlist while keeping `t.*`, `c.*`/`context.*`, and `args` bound to the caller (`null` target short-circuits to `0.0`).

### Animation controllers, script hooks, and `ysm.sync`

- **Bedrock controllers (`AnimationControllerProgram` & `ControllerOrder`)**: Supports initial states, ordered transitions, curve-remapped blend weights (`1.0 - curveValue`), shortest-path rotation blending, `on_entry`/`on_exit`, and bounded empty/`ysm-builtin` state chaining (`<= min(256, states.size())` with cycle checks). `ControllerOrder` stages execute in order: `pre_parallel*` (`0`) -> `pre_main*` (`5`) -> `main` (`10`) -> `post_main*` (`15`) -> `pre_hold*` (`20`) -> `hold_*` (`25`) -> `post_hold*` (`30`) -> `pre_swing*` (`35`) -> `swing*` (`40`) -> `post_swing*` (`45`) -> `pre_use*` (`50`) -> `use*` (`55`) -> `post_use*` (`60`) -> `passenger` (`65`) -> other/`vehicle`/`armor` (`70`) -> `parallel*` (`100`, including dynamic suffixes and `parallel0..7`).
- **Affine operator transitions (`ScriptPoseTransition` & `ControllerScaleTransition`)**: Rather than freezing composed world poses, controller and script transitions interpolate per-bone affine operators (`output = base * coeff + offset`) so underlying layers keep animating cleanly; `ctrl.state_stop` fades out over `0.15s`, `ctrl.reset` discards the prior operator, and `ysm-builtin` switches bone scales immediately (`1.0F`) while Bedrock states blend scales smoothly.
- **Molang scripts & `ysm.sync` (`MolangScriptRuntime`, `ClientScriptEvents`, `ServerScriptEvents`)**: Compiles `fn.<name>` functions (`MAX_CALL_DEPTH = 32`), `@player_init`, `@player_update`, `@sync`, and `36` `@player_ctrl_<slot>` hooks (`ctrl.set_animation`, `ctrl.indicate_reload`, `ctrl.reset`, `ctrl.set_beginning_transition_length`, returning `ctrl.state_continue`/`stop`/`pause`/`bypass`). `ysm.sync` sends up to `16` finite `double` arguments (`ScriptSyncRequestMessage`), rate-limited to `8` events per rolling `20` ticks (`ScriptSyncRateLimiter`) on both client and server; the sender waits for the server-relayed `ScriptSyncSnapshotMessage` (`<= 32` queued snapshots, `100`-tick TTL) rather than executing a local echo.

---

## 7. Sounds, particles, and inventory preview isolation

- **Model and vanilla sounds (`ClientSoundOutput`)**: Resolves un-namespaced sound keys from official YSM's in-memory decoded audio cache (`yes_steve_model:custom`, reopening streams when looping) and namespaced keys as Minecraft `SoundEvent`s (`<= 64` active sounds per entity; `ysm.play_sound` bitflags: `1` = force replace, `2` = global scope, `4` = loop; scoped sounds stop on state/clip exit).
- **Multiplayer attack-swing sound routing (`AttackAnimationSoundMixin` -> `ServerAttackSoundRouter` -> `AttackSwingSoundMessage` -> `ClientAttackSoundRouter`)**: On the server, `AttackAnimationSoundMixin` intercepts weapon swing sounds (leaving hit/impact sounds untouched) for players (and the retained maid path) and broadcasts `AttackSwingSoundMessage` with attacker identity, hand, and monotonic sequence. Each receiving client suppresses Epic Fight's fallback swing sound only if a converted YSM mesh replaces that hand's item and either claims ownership (`AttackSoundOwnership`, `6`-tick window) or declares an active `swing*` sound route within a `1`-tick client discovery window; otherwise the fallback swing sound plays locally.
- **Particles & legacy 1.20.1 syntax compatibility (`ClientParticleOutput` & `ParticleCommandParser`)**: Supports `ysm.particle` / `ysm.abs_particle` (`count == 0` spawns one directional-velocity particle; `count > 0` spawns `count` Gaussian-spread particles; capped at `256` count, `1,200`-tick lifetime, `+-64` offset/delta, `16` speed, `16 KiB` command length, and a `128`-entry LRU cache cleared across reloads/world switches) and declarative `particle_effects` with humanoid locator approximations. Alongside native 1.21.1 SNBT/component particle syntax, `ParticleCommandParser` parses legacy 1.20.1 space-separated particle commands (`dust`, `dust_color_transition`, `block`, `block_marker`, `falling_dust`, `sculk_charge`, `shriek`, `vibration`), migrates legacy `item` `{...}` SNBT tags from DataVersion `3465` (1.20.1) via vanilla `DataFixers` so `CustomModelData` survives, and maps `entity_effect` and removed `ambient_entity_effect` velocity RGB values onto 1.21.1 `ColorParticleOption` tinting.
- **Inventory preview isolation (`InventoryRenderScope`)**: `InventoryRenderScopeMixin` wraps `InventoryScreen#renderEntityInInventory`'s `RenderSystem.runAsFancy` with a single-claim thread-local token so nested world renders cannot inherit preview state. Preview evaluations maintain separate clocks, variables, controllers, bone snapshots, and transitions, expose `ysm.rendering_in_inventory == 1.0`, and silence world sounds, particles, official YSM roaming writes, and `ysm.sync`.

---

## 8. Evaluation scheduling and secondary motion

- **Track & controller compilation caches**: `CompiledAnimationTrack` binary-searches ordered keyframes (retaining source order when unordered) and caches up to `1,024` exact-time expression-free numeric XYZ samples per scratch buffer without memoizing expressions or side effects. `AnimationControllerProgram` retains lazily compiled expression handles for its lifetime across runtime resets even after `ExpressionEngine`'s `4,096`-entry global cache fills.
- **Configurable evaluation rate (`AnimationEvaluationRateLimiter`)**: Bounds full YSM evaluations per entity/render context (`30–240 Hz` or `0` Unlimited), coalescing missed deadlines without batch-replaying skipped samples while advancing `query.delta_time` up to `0.25 + 1/rateHz` seconds (`DeltaTracker.getGameTimeDeltaPartialTick(false)`). Context/item changes, clip restarts, pending `@sync` callbacks, and transition endpoints force immediate evaluation.
- **Secondary motion filters (`AuxiliaryPhysicsRuntime`)**: Maintains up to `256` stateful filters per entity (`MAX_DELTA_SECONDS = 0.25s`): `ysm.first_order`, `ysm.second_order` (frequency clamped to `[0, 5]`, damping `[0, 1]`, semi-implicit Euler substepping up to `1,024` substeps for numerical stability), and `ysm.perlin_noise` (`STBPerlin`). For rate-limited models rendered in the current or previous tick, the next render frame supplies the orientation basis so `ClientMaintenanceEvents`'s end-of-tick pass never alternates Epic Fight render yaw with tick-only entity yaw.
- **Asynchronous remote pose worker & distance intervals**: Local players, inventory previews, scripts, RNG, and side-effecting expressions run synchronously on the render thread. Eligible side-effect-free remote evaluations run on a bounded daemon pool (`ysm-ef-molang-evaluator`, `1..2` threads, max `1` pending task per runtime) over an immutable `SnapshotExpressionEnvironment`, subject to independent camera-distance intervals:

| Camera distance | Minimum remote scheduling interval |
| --- | --- |
| `<= 16` blocks | No additional distance interval |
| `> 16` to `32` blocks | `1` tick |
| `> 32` to `64` blocks | `2` ticks |
| `> 64` blocks | `4` ticks |

---

## 9. Held items, two-handed IK coupling, and equipment layers

### Custom vs ordinary held items and attachment scopes

- **Authored item detection (`CustomHeldItemPolicy` & `PatchedItemInHandLayerMixin`)**: Detects model-authored weapon/tool replacements from geometry visibility and `hold`/`use`/`swing` animation semantics rather than a hardcoded model allowlist (effect-only bow geometry can augment an ordinary bow without replacing it). `PatchedItemInHandLayerMixin` suppresses Epic Fight's item draw only for the replaced hand within the converted-mesh scope. Custom bows keep their authored right-hand convention and full-body draw/release poses; ordinary main-hand bows route item-switch ownership and kept ladder attachments to the off-arm `Tool` joint (`HeldItemCorrectionMixin`).
- **Action-time & form-held `Tool` alignment (`HeldItemPoseResolver`, `TridentHeldItemCorrectionMixin`, `HandLocatorSelection`)**: Bridges Epic Fight 21.17's `T(0, 0, -0.13) * Rx(-90)` and official YSM's `T(0, -1/16, -0.1) * Rx(-90)` via `YSM_ITEM_ORIGIN_ADJUSTMENT = T(0, -1/16, +0.03)` (`TridentHeldItemCorrectionMixin` intercepts aimed tridents where `RenderTrident` bypasses `RenderItemBase#getCorrectionMatrix`). During Epic Fight actions, each held-item draw opens a temporary pose scope aligning `Tool` translations with the displayed hands while preserving `Tool` rotation, scale, and independent weapon motion—serving both direct pose consumers and custom addon weapon renderers that re-query `Armature`. On non-humanoid forms in third person, `HandLocatorSelection` routes items to a single visible, non-collapsed `RightHandLocator`/`LeftHandLocator` candidate (`*locator` through `*locator8`), suppressing the item if all candidates are hidden.
- **Equipment layers & `AttachmentArmatureScope`**: Standard armor and head layers (`ConvertedArmorLayer`, `ConvertedHeadLayer`, and `FirstPersonArmorGateMixin` in first person) are suppressed for converted player meshes; `ConvertedElytraLayer` renders elytra (`180°` Z rotation, `-0.125Z` vanilla offset cancellation) only when exactly one usable `ElytraLocator` bone exists. Capes, stuck arrows/stingers, and ordinary items run inside `AttachmentArmatureScope`, which blocks layer `Armature#setPose` writes from mutating gameplay poses and overlays displayed YSM joints `0..19` while preserving add-on joints `>= 20`.

### Two-handed and sheathed weapon grip coupling (`TwoHandGripCoupler`)

Epic Fight's humanoid armature places `Shoulder_R`/`Shoulder_L` near the neck midline so clavicle rotation translates an across-chest reaching arm by ~`0.40 m`, whereas YSM models bind upper arms at outer shoulder sockets (`ModelJointPivots` co-locates `Shoulder` and `Arm` to avoid sleeve tearing). In addition, sheathed katana poses orient `Tool_R` (hilt) and `Tool_L` (scabbard) with opposite local Z axes, causing independent `YSM_ITEM_ORIGIN_ADJUSTMENT` shifts to separate blade and scabbard.

When Epic Fight owns a canonical 20+-joint humanoid pose, both hands hold full Epic Fight grip ownership (no detached custom prop, item-switch override, or non-humanoid `AUTHORED_SUBTREE` hand), and elbow seams are intact (`<= 0.01 m`):

1. **Continuous coupling weight**: Combines close-grip proximity (`1 - smoothstep(0.84 * span, 0.96 * span, ||Tool_L - Tool_R||)`) and coaxial blade-in-scabbard slide alignment (`axial` in `[-1.75, -0.05]`, `radial` within `[0.30, 0.42]` along `Tool_R` local Z), fading smoothly during `MovementPoseTransition` blends.
2. **Clavicle-shift-weighted two-ball projection**: Solves for the coupled fist delta using entity `translationScale`, anchors the target toward the hand with smaller suppressed clavicle shift (`anchorLeftWeight` biased by `0.02F` so a hip scabbard stays steady while the opposite hand reaches across), and projects onto the intersection of both shoulder reach spheres (`0.998` safety factor).
3. **Analytical 2-bone arm IK & Tool alignment**: Solves upper/lower arm rotations via law of cosines while preserving the retargeted elbow bend plane, discounts `ikHandRotation` before extracting held-item hand rotation so IK reach does not tilt the blade off axis, couples `LEFT_TOOL` translation to exact `Tool_R - Tool_L` spacing, and interpolates `LEFT_TOOL`'s world-space `YSM_ITEM_ORIGIN_ADJUSTMENT` toward `RIGHT_TOOL`'s world-space shift by `couplingWeight`.

---

## 10. Textures, materials, GPU skinning, and Iris PBR

- **Texture resolution, PBR reload recovery, and frame-budgeted uploads (`OfficialTextureResolver`, `CombatMeshCache`, `FrameUploadQueue`)**: Prefers official YSM's live client texture when usable. When no official location exists—or when `OculusPbrBridge.hasInvalidCompanion` (`PBRTextureManager` + `GL11::glIsTexture`) detects that a resource reload invalidated official YSM's Iris normal/specular GL companions—`CombatMeshCache` (`PBR_RECOVERY_LOCATIONS`) decodes retained PNG fallback bytes off-thread (`FrameUploadQueue`: max `8` concurrent claims, `128 MiB` soft RGBA peak-memory target pre-sized via `STBImage.stbi_info_from_memory`, `10 ms` per-frame GL upload budget at `RenderFrameEvent.Pre`), keeping the official base texture selected until the fallback PBR texture finishes uploading, and releasing duplicate GL registrations (`5`-tick delay) once recovery is no longer needed.
- **Material flags (`ModelRenderTypes` & `LayerBufferFlush`)**: `all_cutout` clones non-subclassed `CompositeRenderType`s (`512`-entry LRU, preserving shader, transparency, and `sortOnUpload` state) to enable back-face culling on primary body draws while leaving outline/extended render types untouched. `render_layers_first` renders third-person layers once before body geometry (flushing `MultiBufferSource.BufferSource` and `OutlineBufferSource` via `LayerBufferFlush`, skipped in spectator mode) using immutable `MeshDrawSnapshot`s.
- **Compute vs CPU skinning (`CompatHumanoidMesh`)**: Uses Epic Fight 21.17's compute shader backend when `poses.length + partCount` fits Epic Fight's joint palette on both base and `ysmGlow*` submeshes. With Iris loaded or nonpersistent buffer uploads, each submesh must also fit the `256`-part (`8 * 32` bits) visibility buffer limit; persistent mapping without Iris retains dynamically sized visibility storage. Over-capacity or unavailable compute paths fall back to `EpicFightRenderTypes.makeTriangulated` CPU skinning.
- **Iris Shaders LabPBR bridge (`OculusPbrBridge` & `CompatPbrTexture`)**: Registers a `PBRTextureLoader` for `CompatPbrTexture` in Iris Shaders (`net.irisshaders.iris.pbr.loader` and legacy Iris PBR API namespaces) so fallback, server-streamed, and reload-recovered textures recreate LabPBR normal and specular companions across shader reloads.

---

## 11. Multiplayer synchronization and model transfers

### Protocol architecture and selection / variable / policy channels

`CompatNetwork` registers **24 mandatory `CustomPacketPayload` types** (`ysm_epicfight_compat:<type>`, `PROTOCOL = "1"`, `PayloadRegistrar` on `HandlerThread.NETWORK`) covering model selection, chunked geometry transfer, configuration variables, attack swing sounds, player/maid/sub-entity display policies, `ysm.sync` script events, and shield-block notifications:

- **Model selection (`PlayerSelectionNbt` & `SelectionBroadcaster`)**: Reads `yes_steve_model` selection IDs from serialized NeoForge player attachment NBT (`"neoforge:attachments"`). Integrated servers read the server player directly; dedicated servers poll every `20` ticks and broadcast identifier-only `SelectionUpdateMessage`s (`<= 4,096` chars).
- **Two-phase ACK configuration variables (`ConfigurationVariableBroadcaster`, `ConfigurationSyncSession`, `ConfigurationPlayerTransitions`)**: Local `YsmConfigurationExpressionMixin` edits evaluate once on the owner's client into finite `v.*` `double` deltas (`<= 256` vars, `VarInt(-1)` acknowledged wire format). Before sending updates, the client acquires a `serverScope` UUID (`ConfigurationVariableScopeRequestMessage` / `ReplyMessage`, retried every `20` ticks), then sends sequenced `ConfigurationVariableUpdateMessage`s and retires local predictions only when `ConfigurationVariableSnapshotMessage` acknowledges `throughSequence`. `ConfigurationPlayerTransitions` wipes variables immediately on death (`PlayerEvent.Clone(wasDeath = true)`, flushing respawn state on `ServerTickEvent.Post`), preserves variables across non-death End portal returns, and resets variables on dimension changes (`PlayerChangedDimensionEvent`).
- **Owner-resolved cosmetic policies & semantic movement (`HeldItem*`, `MovementAnimation*`, `SubEntity*`, `Maid*`)**: Exclusion tables never leave the owner's client.
  - *Movement*: `MovementAnimationDisplayState` synchronizes `movement`, `ysmOwned`, `naturalLadderPose`, and active `parcool:*`/`swem:*` authorization; even when `ysmOwned == false`, observing clients still consume the owner's authoritative `MovementAnimationType` (`remoteMovementOverride`) for temporary item-switch base poses.
  - *Projectiles, hooks, vehicles, and retained maid channels*: `ClientMaidPreferenceSync` hashes local settings, tag generations, and model definitions into opaque policy-epoch UUIDs (`OwnerPreferenceEpochMessage`, throttled by a `10`-tick server cooldown). `SubEntityPreferenceBroadcaster` snapshots projectile launch state and polls vehicle passengers (`<= 4,096` tracked sub-entities; client evaluates `<= 16` queries/tick while pinning pending models in `CombatMeshCache`), embedding a live server `epicFightRendering` bit so untracked distant projectiles/vehicles still enforce battle-mode gates (`SubEntityRenderPolicy`).

### Dedicated server model transfers (`ServerModelTransfers`, `ClientModelTransfers`, `GeometryTransferCodec`)

Clients missing a model selected by a tracked online player (or the retained maid path) send `ModelRequestMessage` (optionally carrying a cached SHA-256 for `UNCHANGED` conditional validation; replies are `DATA`, `UNCHANGED`, or `UNAVAILABLE`):

- **Server sender pipeline & payload sharing**: `ServerModelTransfers` verifies entity ID/UUID, tracking relation, and live selection both before background encoding (`ysm-ef-model-sender`, `2` threads, `8`-model / `128 MiB` session cache) and immediately before every tick's chunk submission (`<= 16` `DATA` chunks = `8 MiB/tick` round-robin; `512 KiB` chunk size, `<= 128` chunks; per-recipient `ModelTransferRateLimiter` of `16` requests and `128 MiB` per `10 s`). Sender workers slice payloads into immutable `ModelChunkMessage` records shared across recipients, and each recipient connection encodes its `StreamCodec` frames on its own Netty network thread. Preparation and queued delivery share a `32`-transfer cap and a `~129.5 MiB` (`135,806,976` B) byte budget.
- **Codec & unbounded duration preservation (`GeometryTransferCodec`)**: `"YEF2"` (`0x59454632`, `VERSION = 1` + `UNBOUNDED_DURATION_MARKER = 0x7FC05945`) GZIP-encodes geometry (`<= 65,536` bones, `<= 2,000,000` faces, depth `<= 1,024`), animations, controllers, Molang functions, sound/particle references, and base/LabPBR textures (`<= 64 MiB` compressed, `<= 256 MiB` expanded, `<= 128 MiB` cumulative texture bytes). Explicit `Float.POSITIVE_INFINITY` animation durations are preserved end-to-end across transfer and remote disk caching (`0.0F` represents key-derived duration; `NaN`, `-Infinity`, and non-finite values on all other fields are rejected).
- **Client reservation & coalescing (`ClientModelTransfers`)**: Reserves capacity before disk lookup or network request (`<= 2` concurrent reservations, `256 MiB` total compressed budget held through GPU mesh publication or disposal; cancelled workers hold their slot until completion). Demand is capped at `256` model IDs and `1,024` entity sources, coalescing duplicate requests, retrying after `5 s`, and expiring after `30 s` without `DATA` progress.

---

## 12. Persistent caches, lifecycle, optional adapters, and source layout

### Persistent caches and reload lifecycle

`CombatMeshCache` (`2..4` worker threads, `Semaphore(2)` active bakes, two-stage `recordRenderCall` -> `Minecraft.tell` GPU VBO fence) pairs session memory retention with three independent LRU disk caches under `config/ysm_epicfight_compat/cache/`:

| Directory | Key namespace & validation |
| --- | --- |
| `client` | Local parsed bundles keyed by `"client\0" + modelId`, validated against source + inherited `default` SHA-256 digests. |
| `remote` | Server-streamed bundles keyed by `"remote\0unbounded-animation-duration-v1\0" + serverIpOrIntegrated + "\0" + modelId`, revalidated by server SHA-256 (`UNCHANGED` / `DATA`). |
| `server` | Server-encoded transfer payloads keyed by `"server\0" + modelId`, validated against server source digests (`serverModelDiskCacheEnabled = false` bypasses disk without deleting files). |

- **Binary envelope (`ModelDiskCache`)**: Uses `<sha256>.cache` files with an 84-byte `"YEC1"` (`0x59454331`, `VERSION = 1`) header storing `validationDigest` and `payloadDigest` (integrity verification, not DRM), written via temporary regular files with atomic replacement where supported and strict symlink rejection.
- **Maintenance & reload hooks (`ClientMaintenanceEvents`)**: Intercepts client `/ysm reload` and `/ysm model reload` commands (`CommandEvent`) to schedule a `40`-tick (`2 s`) delayed cache/selection flush after official YSM finishes reloading; polls failed local conversions every `100` ticks (`5 s`) against file metadata stamps; refreshes policy epochs on `TagsUpdatedEvent`; and invalidates all session state on resource reloads or disconnect using generation counters to discard late worker results.

### Optional adapters, warning filter, and UI safeguards

| Integration / component | Architectural boundary |
| --- | --- |
| Touhou Little Maid + EpicFight_TouhouLittleMaid *(inactive — retained for future port)* | Adapter source and optional `@Pseudo` Mixins (`TouhouMaidAnimationStateMixin`, `TouhouMaidRendererMixin`) are retained for a future `1.21.1` port and remain inactive while `ef_tlm` is absent. Contract: reads public `EntityMaid` YSM fields via `MethodHandles`, restricts mesh replacement to `PatchedLivingMaidRenderer`, compensates `0.8x` scale with a mesh-local `1.25x` push/pop and held-item translation scale, and skips humanoid index assignment on extension-only armature subtrees. |
| ParCool | Reflectively reads `24` native `Animator` classes (via NeoForge attachments) without advancing them, mapping active actions/clocks to `37` `parcool:*` clips (native `Crawl` stays under ordinary `crawl_*` rules). |
| Epic ParCool | Reserves `18` exact Chain movement (`hang_down_move_*`) and Wall movement (`cling_move_*`) animations, and exposes `fastRunToolsOnBack` (`epicparcool:biped/fast_run` + `backToolJoint()`) so YSM run poses stow weapons cleanly. |
| SWEM | Reads `PlayerAnimator`'s `swem:animations` layer on a live player directly mounted on a `LegacySwemHorse`, mapping `11` clips (`SWEM` takes priority over stale ParCool state). |
| Iris Shaders | Optional LabPBR `PBRTextureLoader` bridge plus `PBR_RECOVERY_LOCATIONS` combat companion recovery when resource reloads invalidate official YSM's Iris PBR textures. |
| Configured (`2.6.3+`) | Injects `ConfiguredAnimationRateSlider` (`30–240 Hz` + `Unlimited`), hides absent ParCool/SWEM entries in `NeoForgeConfig`/`NeoForgeFolderEntry` (preserving saved values across global Reset), populates in-world selected-model exclusion rows, and redirects `CommentedConfig#putAll` (`ConfiguredConfigUpdates`) so partial category saves merge cleanly without erasing unmodified sibling keys (preserving dirty state if `ActionResult#asBoolean()` reports failure). `DecodedRuleCache` reuses immutable decoded rule maps across unchanged `ModConfigSpec` snapshots. |
| Startup warning & UI input | `YSMCompatibilityWarningFilter` + `YSMCompatibilityWarningState` inspect `ModLoader.getLoadingIssues()` (`Severity.WARNING`) at `FMLLoadCompleteEvent` for `"yes_steve_model"` + `"error.yes_steve_model.incompatible_mod"` + `["Epic Fight"]`, leaving it visible on first launch (`epicFightCompatibilityWarningShown = true`) and removing only that entry on later launches. `ScreenInputEvents` + `ClosingScreenClickPolicy` (`LOWEST` priority) consume unhandled clicks (`Result.FORCE_HANDLED`) that close a GUI screen before they trigger gameplay attacks. |

### Source layout

Package names below are relative to `src/main/java/net/okitsu/ysmepicfightcompat` (`28` Mixin classes/accessors + `YsmReferenceMapper` live under `mixin`):

| Subsystem | Packages |
| --- | --- |
| Model discovery, V2/V3 package decoding, Bedrock geometry | `assets`, `assets.binary`, `geometry` |
| Animation selection, Molang/scripts, controllers, physics, audio/particles | `animation` |
| Skin mesh compilation, rig analysis, pose composition, two-hand IK, GPU cache | `mesh` |
| Versioned disk caches (`client`, `remote`, `server`) | `cache` |
| Combat render handoff, first-person/inventory scopes, item/elytra layers, Mixins | `render`, `render.layer`, `event`, `input`, `mixin` |
| Selection, acknowledged config vars, policy epochs, `ysm.sync`, model streaming | `network`, `network.geometry`, `network.message` |
| Optional mod bridges & Configured UI | `integration.tlm`, `integration.parcool`, `integration.swem`, `integration.oculus`, `integration.configured` |
| TOML specs, rule caching, startup warning filter | `config`, `compat` |
| Official-YSM semantic source aliases | `ysmref` (paired with `META-INF/ysm-mapping-api/requests-v1.json`) |
