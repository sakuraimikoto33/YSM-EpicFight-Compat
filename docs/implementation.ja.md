# 実装詳細

[English](implementation.md)

利用者向けの設定項目、初期値、指定範囲、除外指定の書式については [README の「設定」](../README.ja.md#設定)を参照してください。

> **メイド連携に関する注記**: `EpicFight_TouhouLittleMaid` には `1.21.1` 版が存在しないため、この版ではメイド連携は利用できません。以下のメイド関連の記述は、将来の移植に備えて保持している未有効のアダプター実装を説明するものです。

## 目次

1. [対象環境の基準とビルド契約](#1-対象環境の基準とビルド契約)
2. [描画の担当範囲とサードパーティ描画Modとの共存](#2-描画の担当範囲とサードパーティ描画modとの共存)
3. [モデル読み込み・パッケージ復号・入力境界](#3-モデル読み込みパッケージ復号入力境界)
4. [メッシュ変換・構造リグ解析・姿勢合成](#4-メッシュ変換構造リグ解析姿勢合成)
5. [アニメーション選択・優先度・状態遷移](#5-アニメーション選択優先度状態遷移)
6. [Molang評価器・コントローラー・スクリプトランタイム](#6-molang評価器コントローラースクリプトランタイム)
7. [音声・パーティクル・インベントリプレビュー分離](#7-音声パーティクルインベントリプレビュー分離)
8. [評価スケジューリングと補助物理](#8-評価スケジューリングと補助物理)
9. [手持ち品・両手持ちIK連結補正・装備レイヤー](#9-手持ち品両手持ちik連結補正装備レイヤー)
10. [テクスチャ・マテリアル・GPUスキニング・Iris PBR](#10-テクスチャマテリアルgpuスキニングiris-pbr)
11. [マルチプレイ同期プロトコルとモデル転送](#11-マルチプレイ同期プロトコルとモデル転送)
12. [永続キャッシュ・ライフサイクル・任意アダプター・ソース構成](#12-永続キャッシュライフサイクル任意アダプターソース構成)

---

## 1. 対象環境の基準とビルド契約

このブランチは **Minecraft 1.21.1**・**NeoForge `21.1.235+`**（**Java 21**）を対象とし、ModDevGradle `2.0.141` を用いて **Epic Fight `21.17.3.1+`（`< 21.18`）** および **`YSM-Mapping-API` `0.1.8+`** に対してビルドします（厳密なバージョン範囲は `gradle.properties` で定義）。

- **YSM-Mapping-API の動的解決**: `YSM-Mapping-API`（`side="BOTH"`）は外部必須 Mod として `compileOnly` で参照し、配布 JAR には埋め込みません。`gradle/ysm-mapping-api.settings.gradle` が `ysm_mapping_api_version == ysm_mapping_api_version_range` を検証したうえで、`git ls-remote --refs --tags` から `1.21.1` 向けの最新安定タグ（`<semver>-mc1.21.1`）を選択して Gradle `sourceControl`（`net.okitsu.ysmmapping:api`）へ登録します。オフライン環境・`--configuration-cache`・ローカル同時開発では `-PysmMappingApiPath=<dir>` により `includeBuild` へ切り替えられます。
- **パッケージング・空 refmap・配布物検査**: `com.github.luben:zstd-jni:1.5.6-3` を ModDevGradle の `jarJar` で `ysm-epicfight-compat-mc1.21.1-<mod-version>-all.jar`（`archiveClassifier = 'all'`）へ直接同梱します。NeoForge は本番環境でも公式 Mojang 名を使用するため、バニラ描画アクセサー用の `src/main/resources/ysm_epicfight_compat.refmap.json` は空のまま保持し、公式 YSM エイリアスのみ実行時に `YsmReferenceMapper` が解決します。`check` に接続された `verifyDistributions` タスクが、任意連携クラスのバイトコード境界隔離、空 refmap、YSM／Mapping API クラス非同梱、`requests-v1.json` のエイリアス契約を検査します。
- **クライアント・サーバー双方必須契約**: `META-INF/neoforge.mods.toml` で必須依存 Mod（`yes_steve_model` / `epicfight` / `ysm_mapping_api`）はすべて `type="required"`・`side="BOTH"`・`ordering="AFTER"` として宣言され、`CompatNetwork` は必須 `PayloadRegistrar`（`PROTOCOL = "1"`）に全 `24` 種の `CustomPacketPayload` を登録します（片側のみの導入はネゴシエーションで拒否されます）。

---

## 2. 描画の担当範囲とサードパーティ描画Modとの共存

### 戦闘描画への引き渡し

- 通常のプレイヤー描画は公式 Yes Steve Model（YSM）が担当します。Epic Fight のプレイヤーパッチが `overrideRender()` を有効にしている場合（バニラモデルデバッグモードを除く）、`CombatRenderInterceptor`（`RenderPlayerEvent.Pre`・`HIGHEST` 優先度）が Epic Fight のパッチ済みレンダラー（`RenderEngine.getInstance()`）へ処理を引き渡し、通常描画をキャンセルします。GUI 内のローカルプレイヤー描画（`partialTick == 0.0F || 1.0F`）では、`setModelYRotInGui` と `+0.1Y` オフセットを一時適用してアーマチュアを描画します。
- `CombatPlayerRenderer`（`EpicFightClientEventHooks.Registry.ADD_PATCHED_ENTITY` の `Integer.MIN_VALUE` 優先度で登録）は、`PlayerSelectionResolver`（`(UUID, Level)` 単位で `20` tick キャッシュ）が解決したモデル・テクスチャをもとに `CombatMeshResolver` から変換済み `CompatHumanoidMesh` を返します。未完了・失敗時は Epic Fight 標準のスリム／ワイドメッシュ（`getSkin().model().id()`）へフォールバックし、一人称（`CombatFirstPersonMixin`）も同じ解決経路を共有します。
- 公式 YSM の難読化クラス・メンバーはすべて `YSM-Mapping-API` の意味的契約（`META-INF/ysm-mapping-api/requests-v1.json`）、`ysmref/*Alias`、`YsmMappingMixinPlugin`、`YsmReferenceMapper` を経由して参照します。任意連携 Mod は専用アダプター、`MethodHandles`／リフレクション、文字列指定の `@Pseudo` Mixin に閉じ込め、未導入時に通常クラスロードへ影響させません。

### 非`@Redirect`本体描画ハンドオフとゼロスケール関節復元

Armourer's Workshop のように `PatchedLivingEntityRenderer#render` 内の `SkinnedMesh#draw` を `@Redirect` し、さらに `overridePoses` の被覆部位をゼロスケール行列（`scale(0, 0, 0)`）へ差し替える外装 Mod と共存するため、以下の仕組みを備えています。

- **ワンショットの主描画トークン（`ModelLayerOrder`）**: `SkinnedMesh#draw` を `@Redirect` せず、`PatchedLivingEntityRendererMixin` が主描画パスでのみ呼ばれる `getOverlayCoord` 直前に `@Inject` して変換前の `canonicalBodyPoses` を記録し、`RenderFrameContext.armPrimaryBodyDraw` をセットします。`CompatHumanoidMesh#draw` 内の `claimPrimaryBodyDraw(this)` がこれを 1 回だけ消費するため、装飾オーバーレイ（`NO_OVERLAY`）や入れ子描画で `render_layers_first` の再実行や `all_cutout` の誤適用が起きません。ラッパー側が `CompatHumanoidMesh#draw` を呼ばなかった場合も、`listDecorationOverlays` 直前・`renderLayer`・`render` 終了時の 3 箇所で `disarmPrimaryBodyDraw` が確実に解除します。
- **ゼロスケール潰れ姿勢の復元**: 一人称では `AttachmentArmatureMixin`（`Armature#getPoseAsTransformMatrix`）がラッパー適用前の正規姿勢を捕捉します。`CompatHumanoidMesh#draw` 実行時、浅いコピーの `overridePoses`（長さ一致 `>= 20`、全要素有限、1 つ以上の同一行列インスタンス共有、かつ差し替えられた全スロットが `|det3x3| < 1.0E-8F` のゼロスケール行列）を検出すると、`RenderFrameContext.resolveBodyInputPoses` が `canonicalBodyPoses` を復元し、YSM の子孫ボーン崩壊とレイヤー追従判定（`sameBodyPoseSource`）の破綻を防ぎます。

### 一人称のカメラ相対ルート基底補正

- Epic Fight の一人称 `PovSettings` が未指定または `RootTransformation.CAMERA` の場合、Epic Fight 21.17 のカメラ相対ルート（`incoming * T(-eye)`）にはワールド向きルート（`incoming * Rx(pitch) * Ry(relYaw) * T(-eye)`）にある視点ピッチと相対ヨーが含まれませんが、YSM の全身姿勢（独自弓の引き・リリース・終了補間や、Epic アンカーを持たないモデル空間の `AUTHORED_SUBTREE`）は立ち目の高さ（`eyeHeight`）を基準とするワールド向きモデル空間で記述されています。
- `FirstPersonRenderScopeMixin`（`RenderEngine#epicfight$renderHand`）は一人称描画を `RenderFrameContext.pushFirstPerson` で包み、`incoming` の有限・正則性を確認したうえで `FirstPersonPoseTransform.forCameraRelativePose`（`T(0, eye, 0) * Rx(pitch) * Ry(relYaw) * T(0, -eye, 0)`、倍精度での `wrapDegrees(viewYaw - modelYaw)`）を算出します。
- `fullBodyPoseTransform` は YSM の正規全身スキン・独自弓の終了ブレンド元・モデル空間サブツリーのルートにのみ適用され、Epic Fight 標準の一人称腕ポーズには影響しません。一人称で `DisplayedBoneQueries` の公開が必要な場合は、スクリプトやサンプリングを再実行せず未変換のモデル空間姿勢を先に合成して三人称と同一座標系のスナップショットを保ちます。

---

## 3. モデル読み込み・パッケージ復号・入力境界

### カタログ探索と対応フォーマット

`LocalModelRepository` は `config/yes_steve_model/{builtin,built,custom,auth}` からモデルを探索し、すべての入力を共通の `ModelBundle` へ変換します。

- **マニフェスト形式フォルダ（`ysm.json`）**: ジオメトリ、アニメーション／Controller 定義、`files.function_path`（既定 `functions`）、LabPBR 法線・スペキュラー付随テクスチャ、スケール、および `merge_multiline_expr`・`all_cutout`・`render_layers_first` プロパティを読み込みます。
- **旧フラット形式フォルダ**: `main.json`、`arm.json`（プレイヤーモデル識別用に存在確認）、および `arrow.png` 以外の PNG テクスチャ 1 枚以上が必要です（`arrow.png` はプレイヤー選択テクスチャから除外）。任意の `ysm_width_scale` / `ysm_height_scale` は `minecraft:geometry[0].description` から取得します（既定値 `0.7`）。
- **旧 `YSGP` V2 `.ysm` パッケージ（`V2PackageDecoder`）**: 24 バイトヘッダー（`MAGIC = 0x59534750` `"YSGP"`、`version == 2`、残りバイト列の 16 バイト `MD5` チェックサム。他バージョンの `YSGP` は V3 へ流さず拒否）を検証し、`MD5` シードの `java.util.Random` 鍵展開を用いた `AES/CBC/PKCS5Padding` 復号と zlib 展開をメモリ上で実行します。キャッシュダイジェストは復号後の正規化アセット名と内容から計算され、格納順や暗号化時の乱数に依存しません。
- **V3 `.ysm` パッケージ（`V3PackageDecoder`・`V3BinaryPackageParser`）**: crypto-v3 エンベロープと末尾 64 バイトトレーラーを検証し、`City64` シードの `RollingXChaCha`、`Twister64` ホワイトニング解除、10 bit パディング除去、Zstandard ブロックヘッダー正規化（`^ 0xD4E9`）を経て `ZstdInputStream` で展開します。バイナリスキーマは旧初期版（`format < 4`）、旧後期版（`4 <= format <= 15`：`> 4` で `render_layers_first`、`> 9` で Controller／音声、PBR サブテクスチャ、`>= 15` で `all_cutout`）、現行版（`format >= 16`：Molang 関数、`>= 26` で乗り物・投射物分離、`> 26` で Controller 音声、`>= 32` で `merge_multiline_expr`）の 3 世代すべてに対応します。

### ジオメトリ解析規則・既定アニメーション補完・検証上限

- **Bedrock ジオメトリ解析（`BedrockGeometryParser`）**: `minecraft:geometry[0]`（`1.12.0+` スキーマ）の `cubes`（ボックス UV または面別 `{uv, uv_size}`）を解析します。1 ピクセル未満の立方体寸法でボックス UV 矩形の幅・高さが 0 に切り捨てられる場合も、幾何学的に面積を持つ面はテクスチャ上の点・行を参照して維持します（面別に明示されたゼロ `uv_size` はその面を省略）。厚さ 0 の平面キューブ（`<= 1e-8`）は、`all_cutout == false` では Z ファイティング防止のため片面のみ出力し、`all_cutout == true` では背面カリング下でも両面が見えるよう逆巻きを含む両面を出力します。旧 `1.8.0`/`1.10.0` の `"geometry.*"` ルートオブジェクト、JSON の `poly_mesh`、面別 `uv_rotation`、ボーンの JSON `"locators"` マップは解析対象外です（`ElytraLocator` や `Tool`／`HandLocator` はボーン名として解決します）。
- **公式既定アニメーションの継承（`OfficialDefaultAnimationLibrary`）**: `default` 以外のモデルで不足するアニメーション名を、インストール済み公式 YSM の `default/ysm.json`（`ModList` の Mod ファイル -> クラスローダー -> ディスク `builtin/default` の順で解決）から補完します。継承クリップには `default` 側の `merge_multiline_expr` 設定がそのまま適用されます。
- **サイズ・要素数上限**: マニフェスト `4 MiB`、ジオメトリ／アニメーション JSON `64 MiB`、単一テクスチャ `128 MiB`、`.ysm` アーカイブ `256 MiB`、V2/V3 展開合計 `512 MiB`、フラットフォルダ直下ファイル数 `4,096`、Molang 関数（`ModelFunctionAssets`）最大 `4,096` 個（探索深度 `16`、単一 `1 MiB`、合計 `16 MiB`）、Controller 最大 `4,096` 個（総状態数 `65,536`、総要素数 `1,000,000`）。不正な入力は当該モデル単位で隔離され、元の `.ysm` ファイルやモデルローカル音声バイト列はキャッシュやネットワーク転送へ一切含めません。

---

## 4. メッシュ変換・構造リグ解析・姿勢合成

### 頂点コンパイルと人型・補助ボーン配置

- **`SkinMeshCompiler`**: Bedrock ボーン変換を累積し、位置 `1/1000`・法線 `1/100`・UV `1/4096` とジョイント番号の組み合わせで頂点を重複除去（UV シームを保持）して `HumanoidMesh` 用インデックス配列を生成します。バニラ部位定義 12 個の空スタブ（`head`..`rightPants`）を持ち、大文字・小文字を区別した `ysmGlow*` ボーン直属のジオメトリだけを独立した最大光量サブメッシュとして分離します（子孫ボーンには自動継承されません）。
- **`HumanoidRig`・`ModelJointPivots`**: 正規化したボーン役割を Epic Fight の人型 `20` ジョイント（`0..19`）へ対応付けます（人型経路では `AllHead` を胸固定とし、頭スキニングは `MHead`／`Head` から開始。`skirt` -> `TORSO`、`breast`/`cape`/`elytra*` -> `CHEST` などの装飾エイリアスは主要骨格判定に影響せずスキニングのみ継承）。標準の 20 ジョイント骨格では上肢ピボットを主要セグメント頂点の上端リング（許容幅 `0.05F`）から推定し、保持しているメイドアダプター契約向けの拡張アーマチュア（`> 20` ジョイント）でのみ Bedrock 定義の `RightArm`／`LeftArm` ピボットを採用します。体幹（`TORSO` / `CHEST` / `HEAD`）は中央クラスタリング（二乗許容誤差 `0.0025F`）、`Tool` ピボットは明示ロケーター不在時に `RankedAnchors`（面付き `Hand` 重心 -> `Forearm` 先端リング -> 空 `Hand` ピボット -> `Arm` 先端リング）で決定します。
- **`AuxiliaryBoneLayout`**: Epic Fight の合計 `1,000` 姿勢上限内で、人型 `20` ジョイントに加えて親子順で最大 `980` 個の補助ボーン番号を割り当てます。`980` ボーンを超える大規模モデルも拒否せず、超過ボーンは最近祖先の Epic Fight 人型ジョイント（既定 `ROOT`）へフォールバックし、構造解析を `legacyPlan` へ切り替えます。

### 非人型・複合サブツリーの構造分離（`RigBindingPlan`）

`RigBindingPlan` は解析ステップ上限 `MAX_ANALYSIS_STEPS = 1,000,000`（超過時は自動 `AUTHORED_SUBTREE` 割り当てを全解除）のもとで、ジオメトリ構造から人型戦闘分岐とモデル固有サブツリーを分離します。

1. **純非人型リグ**: 解剖学的な主要ボーン（`HEAD`, `TORSO`, `CHEST`, `ARM`, `FOREARM`, `THIGH`, `LEG`）が存在しない場合、ルート分岐（`directJoint < 0 || ROOT`）をモデル空間の `AUTHORED_SUBTREE` とし、独立した `Hand`/`Tool` 小島のみ一人称リグ向けに `EPIC_RETARGETED` として残します。
2. **頭部保持・コンパニオン分岐**: 人型骨格と並存する `TORSO` 起点の 5 肢構造で、左右の `TOOL` がどちらも腕ではなく `HEAD -> HAND -> TOOL` 配下にある場合（口で武器を咥える動物形態など）、非共有ルートを `AUTHORED_SUBTREE` と判定します（人型ボーン配下にある場合は `parentDisplayedSkin * inv(nativeParent) * nativePose` で接続し、`nativeParent` が特異行列なら安全に折りたたみます）。
3. **式データフローの維持（`BoneSelection.AUTHORED_ONLY`）**: 複合リグでは、戦闘アクション中や自然なはしご動作で人型 `HOLD` クリップ／Controller が抑制されている間も、`PoseOnlyEnvironment` でキーフレーム式だけを評価順序どおり実行し、人型ボーン書き換えや音声・パーティクル・`ysm.sync` を抑止したまま非人型分岐への変数受け渡しを維持します。

### 姿勢領域の合成とアフィン補間（`AuxiliaryPoseMatrices`）

`ParallelAnimationProgram` が Epic Fight とは独立してモデルアニメーションを評価し、`AuxiliaryPoseMatrices` が 4 つの姿勢領域を合成します。

| 姿勢領域 | 合成規則 |
| --- | --- |
| Epic Fight 担当の人型 | 最新の戦闘主要ジョイント（`0..19`）に補助ボーン差分と可視性スケール（`< 0.01` で非表示）を合成。 |
| YSM 担当の全身 | ルート・胴体・頭・四肢・子孫を一続きのモデル固有姿勢として出力。 |
| モデル固有サブツリー | モデル空間階層を維持、または単一の外部 Epic Fight ジョイントアンカーへ再基準化。 |
| モデル独自の手持ち物 | 必要な親ボーン系列を保ったまま、対象の最新 `Tool` ジョイントへ再基準化。 |

- **非一様スケール下の回転直交化**: `widthScale != heightScale` のモデルでも手持ち品や装備レイヤーが剪断・傾きを起こさないよう、`(C * S)` に対して最大 `12` 回の Newton-Schulz 極分解反復（負の行列式補正付き）を行い純粋な直交回転を抽出します。
- **3 チャネル全身遷移補間（`MovementPoseTransition`）**: エンティティごとに `firstPerson`・`thirdPerson`・`inventory` の 3 チャネルを分離し、非スケールモデル空間（`S^-1 * world * S`）でピボット中心行列を `(平行移動, 最短経路クォータニオン, 線形残差)` に分解して補間します。YSM／連携移動への進入・離脱・状態切替を `3` tick で補間し（短時間の状態往復時は遷移元を固定してポーズ固着を防止、`20` tick 超の非描画時は履歴リセット）、Epic Fight 戦闘アクションには即座に担当を戻します。

---

## 5. アニメーション選択・優先度・状態遷移

### 条件セレクター優先度とメイン状態判定

- **アイテム・エンティティ条件一致（`AnimationConditionMatcher`）**: アイテム条件クリップ（`hold_*`, `use_*`, `swing*`, `armor_*` および `ctrl.*` 関数）は `$完全一致ID` > 辞書順 `#アイテムタグ` > `:カテゴリ`（空手 `empty`、`DataComponents.CHARGED_PROJECTILES` による `charged_crossbow`/`crossbow`、`fishing`/`fishing_rod`、`sword` > `axe` > `pickaxe` > `shovel` > `hoe` > `shield` > `throwable_potion`、`UseAnim` 種別） > `:default` > 無修飾フォールバック（`hold_mainhand`, `swing_hand` 等）の順で解決します。未損傷アイテムの持ち替え検知は `DataComponentMap` を含む `ItemStack.matches`（損傷時は `isSameItem`）で行います。乗り物・乗客は `$エンティティID` -> `#エンティティタグ` 順です。クリップ名・Controller 条件では `[...]` DataComponent や `{...}` NBT 指定は解釈しません。
- **メインクリップ優先順（`AutomaticAnimationSelector`）**: `death` -> `riptide` -> `sleep` -> `attacked`（被弾エッジ期間） -> 任意連携クリップ（`hurtTime <= 0` かつ非戦闘時に `swem:*` > `parcool:*`） -> 騎乗（`boat` / `ride_pig` / `ride` / `sit`、`useYsmVehicleModels = false` 時は `idle`） -> `MovementAnimationType`（`swim` > `|walkSpeed| > 0.05` で分かれる `crawl_move`/`crawl_idle` > `y - yo` 符号による `ladder_up`/`ladder_down`/`ladder_stillness` > `fly` > `elytra_fly` > `swim_stand` > `jump` > `sneak`/`sneaking` > `run` > `walk` > `idle`/`new_idle_empty`）。
- **ルーレット・追加アニメーション（`extra*`）および騎乗の単一全身階層合成**: 自動分類以外の全クリップを完全名および末尾 `.` 以降の短縮名（例: `animation.model.extra0` -> `extra0`）で `rouletteClips` に登録します。ボーン姿勢を持つルーレット（`extra*`）および騎乗（`boat`, `ride_pig`, `ride`, `sit`, `vehicle*`, `player.vehicle`）状態では、`pre_parallel*`・ベース `main`・`hold_*`・`passenger*`・防具・Controller・後段 `parallel*` を単一の `wholeModelPose` 階層（`replaceEpicFightPose = true`）で合成して `MovementPoseTransition`（`3` tick）で遷移し、Epic Fight 戦闘アクション中（`epicFightActionActive`）は即座に戦闘側へ所有権を譲ります（タイムライン／音声のみの `extra*` は姿勢を奪わずに発火します）。再生中は `ctrl.playing_extra_animation == 1.0` となり、ローカルプレイヤーの単発（`ONCE`）クリップがインベントリ外で終了した際は `OfficialRoamingVariables` が公式 YSM の停止パケットを 1 回送信します。

### 戦闘優先判定・向き補正・はしご・弓・Epic ParCool `fast_run`

- **姿勢所有権の二段階判定（`EpicFightPoseOwnership`）**: 通常移動・騎乗・ルーレット・持ち替え用の `actionOwnsPose` は `ACTION_MOTIONS` の厳密一致（Epic Fight の `IDLE`/`INACTION` エイリアスによるクリエイティブ飛行阻害を回避し、はしご上の受動的 `CLIMB` ロックを許容）を使い、ParCool／SWEM 用の `combatActionOwnsPose` は `INACTION`・`LANDING_RECOVERY`・移動ロックを除外しつつ `LinkAnimation#getRealAnimation` を展開して攻撃・防御の開始フレームを即座に検出します。
- **胴体の向きと頭追従**: YSM 担当の飛行・ほふく・連携モーション・騎乗・ルーレットでは `officialBodyYaw` に外側胴体ヨーを揃え、はしごでは壁向きヨーを与えつつ Epic Fight の水泳ピッチ二重適用を防ぎます。また独自全身アクション・ほふく・連携・騎乗・ルーレット・静止持ち替えでは公式 YSM の終端 `Head` ポストレイヤー（`+ysm.head_pitch`, `+ysm.head_yaw`）を適用してカメラ追従と `+ysm.head_*` 頭固定トラックの打ち消しを両立し、水泳・水中静止では頭追従を無効化、はしごでは未記述ピッチのみ、陸上・飛行移動では未記述軸のみを補います。
- **はしごと通常メインハンド弓のミラー処理**: 自然なはしご動作は左腕動作を持つ専用クリップがある場合に `HOLD` を外し、不足する右腕をミラー合成して通常アイテムを収納・置換武器を非表示にします。また Epic Fight は通常のメインハンド弓を左 `Tool` に配置するため、置換モデルを持たない `hold_mainhand:bow` / `hold_mainhand$minecraft:bow` は持ち替え時および非自然はしご昇降時に X 反転（`MIRROR_X`）され、`useNaturalLadderAnimations = false` でも左腕に弓を持ったまま空き右腕の昇降モーションが自動合成されます。
- **Epic ParCool `fast_run` 背面収納への追従**: `epicparcool:biped/fast_run` が有効／予約中で Epic Fight の `SET_TOOLS_BACK` により両手が `ToolHolderArmature#backToolJoint()` へ移動している間、YSM の `parcool:fast_running` およびフォールバック `RUN` は `HOLD` レイヤーを抑制し、YSM 置換手持ち品モデルを非表示にして背面収納武器との二重表示を防ぎます。
- **攻撃振り信号と独自弓リリース保持**: `AttackAnimation` フェーズと弓以外の `ReboundAnimation` を `SWING` へ接続します（通常弓のリバウンドは誤発火防止のため除外）。全身を使う独自弓（`swing:bow` 等）では `FullBodySwingState` がリバウンド終了後もクリップ終端（`elapsed == duration` の最低 1 サンプル公開保証）まで再生を保持し、`3` tick かけて復帰します。

---

## 6. Molang評価器・コントローラー・スクリプトランタイム

### 型付き・命令型 `ExpressionEngine`

`ExpressionEngine` は上限付きの Molang／YSM スクリプト評価器を実装しています（最大ソース長 `65,536` 文字、トークン数・文字列長・1 評価スコープあたりの演算回数 `16,384`、AST 深度・引数数 `128`、ループ上限・配列リテラル長 `1,024`、グローバルコンパイルキャッシュおよびエンティティ別型付き変数スロット各 `4,096`）。

- **型・構造体・制御構文**: 有限 `double`（`NaN`/`Infinity`・ゼロ除算は `0.0`、`==`/`!=` は誤差 `1e-6`）、真偽値、`null`、文字列（数値比較では衝突しない負の決定論的マーカー `-1e18 - slot * 4096` に変換）、不変 `List`（`[...]`）および `Map` 構造体（総要素数 `4,096`・深さ `16`）、後置 `expr[i]`／`expr.member`（`v.*`/`t.*` 起点へのコピーオンライト代入、およびドット付き `v.foo.bar` による親 `Map` 要素の自動参照・更新に対応）、存在判定演算子 `??`、複合代入（`+=`, `-=`, `*=`, `/=`, `%=`）、`loop`、`for_each`、`break`、`continue`、`return` を備えます。
- **数学関数と角度単位**: `math.sin`／`math.cos` は**度数法（degree）**を入力にとり、`math.asin`／`math.acos`／`math.atan`／`math.atan2` は**ラジアン**を返します。乱数関数（`math.random`, `math.randomi`, `math.die_roll`, `math.die_roll_integer`）はエンティティ UUID シードで描画スレッド同期実行されます。
- **変数の解決優先順（`EntityAnimationEnvironment`）**:
  1. アクティブな Bedrock Controller の `StateVariable`（`remap_curve` 適用値）
  2. 関数ローカル一時変数（`t.*` / `temp.*`、`fn.*` 呼び出しフレームごとに分離）
  3. インベントリプレビュー内の roaming 上書き値
  4. 公式 YSM のライブ roaming 変数（`v.roaming.*` / `variable.roaming.*`、`OfficialRoamingVariables` 経由）
  5. 同期済み設定変数オーバーレイ（`OfficialConfigurationVariables`、非 roaming の `v.*` 最大 `256` 件）
  6. モデルローカル代入済み変数（`typedVariables` / `variables`）
  7. 公式 YSM プロバイダー上の非ゼロ値への読み取りフォールバック
  8. 既定値 `0.0`（`hasVariable == false`）
- **リモート roaming 書き込み保護（`RoamingProviderWriteGuard`）**: リモートプレイヤーが Epic Fight 戦闘描画下にある間、`YsmRoamingProviderBindingMixin` が公式 YSM のプロバイダーを動的 `Proxy` で包み、公式側のバックグラウンド評価による `valueSetter` 書き込みだけを遮断しつつネットワーク受信パケットの反映を維持します（互換評価器側でもリモートの `v.roaming.*` 書き込みを抑止します）。

### クエリー（`query.*`・`ysm.*`・`ctrl.*`・`->`）

- **標準・YSM エンティティ／ワールドクエリー**: `query.*`（座標、カメラ角度、バイオーム／周辺 `+-8` ブロックのタグ、スロットアイテム・タグ・耐久値など）および `ysm.*`（頭角度、視点モード、まばたき `is_close_eyes`、天候、エリトラ角、肩オウム、バニラ 1.21 の `BLOCK_INTERACTION_RANGE`／`ENTITY_INTERACTION_RANGE`／`GRAVITY` と `NeoForgeMod` の `SWIM_SPEED`／`NAMETAG_DISTANCE` 属性、`Attributes.STEP_HEIGHT` から `DefaultAttributes` の初期段差高を減算して未変更プレイヤーの `0.0` 基準を保つ `ysm.step_height_addition`、`mod_version`、データ駆動エンチャント対応の `entity.registryAccess()` を参照する `equipped_enchantment_level`、`effect_level`、`relative_block_name*`）を提供します。
- **特殊ランタイムクエリー**:
  - `ysm.bone_rot` / `ysm.bone_pos` / `ysm.bone_scale` / `ysm.bone_pivot_abs`: 前回完了フレームのモデル空間スナップショット（`DisplayedBoneQueries`、最大 `1,000` ボーン、度およびモデル単位、一人称視点変換除外）を `{x, y, z}` マップで返します（ボーンクエリーが実際に呼ばれたモデルでのみキャプチャを実行）。
  - `ysm.ground_speed2`: クライアントプレイヤーが存在する場合に `MappedMolangQuery` 動的プロキシ経由で公式 YSM の計算結果を取得します（その他は `0.0`）。
  - `ysm.in_shield_block_cooldown`: サーバーの盾防御確定イベント（`CommonHooks.onDamageBlock` で `LivingShieldBlockEvent#getBlocked` を確認する `ShieldBlockObserverMixin` -> `ServerShieldBlockObserver` -> `ShieldBlockMessage` -> `ClientShieldBlockState`）から `5` エンティティ tick の間 `1.0` を返します。
  - `ysm.keyboard` / `ysm.mouse`（`0..7`） / `ysm.hit_target_id` / `ysm.hit_target_type`: 画面を開いていないフォーカス中のローカルプレイヤー操作時にのみ有効値を返します。
  - 型付きエンティティ参照（`ysm.projectile_owner -> expr`）: 呼び出し側の `t.*`・`c.*`・`args` を維持したまま、参照先の読み取り専用 `EntityReferenceEnvironment` 許可リストに対して評価します（参照先不在時は短絡して `0.0`）。

### Controller・スクリプトハンドラー・`ysm.sync`

- **Bedrock Controller（`AnimationControllerProgram`・`ControllerOrder`）**: 初期状態、順序付き遷移、カーブブレンド（`1.0 - curveValue`）、最短経路回転補間、`on_entry`/`on_exit`、循環検出付きの空状態／`ysm-builtin` 連鎖遷移（最大 `min(256, states.size())`）を実装します。`ControllerOrder` は `pre_parallel*`（`0`） -> `pre_main*`（`5`） -> `main`（`10`） -> `post_main*`（`15`） -> `pre_hold*`（`20`） -> `hold_*`（`25`） -> `post_hold*`（`30`） -> `pre_swing*`（`35`） -> `swing*`（`40`） -> `post_swing*`（`45`） -> `pre_use*`（`50`） -> `use*`（`55`） -> `post_use*`（`60`） -> `passenger`（`65`） -> その他／`vehicle`／`armor`（`70`） -> `parallel*`（`100`、動的接尾辞および `parallel0..7` 対応）の順で合成します。
- **アフィン作用素補間（`ScriptPoseTransition`・`ControllerScaleTransition`）**: 合成済み姿勢を固定保存するのではなく、ボーンごとのアフィン作用素（`output = base * coeff + offset`）を補間するため下位レイヤーの動きが止まりません。`ctrl.state_stop` は `0.15s` で減衰し、`ctrl.reset` は直前作用素を破棄、`ysm-builtin` 進入時はスケールを即時切替（`1.0F`）、通常状態進入時は滑らかにスケール補間します。
- **Molang スクリプトと `ysm.sync`（`MolangScriptRuntime`, `ClientScriptEvents`, `ServerScriptEvents`）**: `fn.<name>`（最大呼び出し深度 `32`）、`@player_init`、`@player_update`、`@sync`、および `36` 種の `@player_ctrl_<slot>`（`ctrl.set_animation`, `ctrl.indicate_reload`, `ctrl.reset`, `ctrl.set_beginning_transition_length`、戻り値 `ctrl.state_continue`/`stop`/`pause`/`bypass`）をコンパイルします。`ysm.sync` は最大 `16` 個の有限数値を送信し（送受信双方で直近 `20` tick あたり `8` 回の `ScriptSyncRateLimiter` 制限）、ローカル先行実行は行わずサーバー中継の `ScriptSyncSnapshotMessage`（待機上限 `32` 件・期限 `100` tick）を待って実行します。

---

## 7. 音声・パーティクル・インベントリプレビュー分離

- **モデル音声・バニラサウンド（`ClientSoundOutput`）**: 名前空間なしの音声参照は公式 YSM のメモリ内デコード済み音声キャッシュ（`yes_steve_model:custom`、ループ時はストリーム再オープン）から、名前空間付きは Minecraft の `SoundEvent` として再生します（1 エンティティ最大 `64` 件、`ysm.play_sound` フラグ: `1` = 強制置換、`2` = global スコープ、`4` = ループ。スコープ離脱・無効化時に自動停止）。
- **マルチプレイ攻撃振り音のルーティング（`AttackAnimationSoundMixin` -> `ServerAttackSoundRouter` -> `AttackSwingSoundMessage` -> `ClientAttackSoundRouter`）**: サーバー側で `AttackAnimationSoundMixin` がプレイヤー（および保持メイド経路）の攻撃フェーズ振り音（命中・衝突音は対象外）を捕捉し、攻撃者情報・手・連番付きの `AttackSwingSoundMessage` を配信します。各受信クライアントは、攻撃手のアイテムを置換する変換メッシュが存在し、かつ `AttackSoundOwnership`（有効期間 `6` tick）または `swing*` 音声経路を `1` クライアント tick の探索猶予内に確認できた場合のみフォールバック振り音を抑制し、それ以外は元の振り音をローカル再生します。
- **パーティクルと旧 1.20.1 構文互換（`ClientParticleOutput`・`ParticleCommandParser`）**: `ysm.particle`／`ysm.abs_particle`（`count == 0` は方向ベクトル速度で 1 個生成、`count > 0` はガウス分散で `count` 個生成。個数上限 `256`、寿命上限 `1,200` tick、座標／拡散 `+-64`、速度 `16`、コマンド長上限 `16 KiB`、再読込・ワールド切替時にクリアされる `128` 件 LRU キャッシュ）および宣言的 `particle_effects` を処理します。1.21.1 標準の SNBT／コンポーネント構文に加えて、`ParticleCommandParser` が旧 1.20.1 の空白区切りコマンド（`dust`, `dust_color_transition`, `block`, `block_marker`, `falling_dust`, `sculk_charge`, `shriek`, `vibration`）を解釈し、`item` の `{...}` SNBT タグはバニラ `DataFixers` で DataVersion `3465`（1.20.1）から自動移行して `CustomModelData` 等を維持、`entity_effect` と廃止された `ambient_entity_effect` は速度 RGB を `ColorParticleOption` の色乗算へ変換します。
- **インベントリプレビュー分離（`InventoryRenderScope`）**: `InventoryRenderScopeMixin` が `InventoryScreen#renderEntityInInventory` 内の `RenderSystem.runAsFancy` を 1 回限りのスレッドローカルトークンで包み、入れ子描画への漏洩を防ぎます。プレビュー環境はワールド側と時計・変数・Controller・ボーンクエリー・遷移履歴を完全に分離し、`ysm.rendering_in_inventory == 1.0` を公開しつつワールド音声・パーティクル・roaming 書き込み・`ysm.sync` 送信を抑止します。

---

## 8. 評価スケジューリングと補助物理

- **トラック・Controller コンパイルキャッシュ**: `CompiledAnimationTrack` は昇順キーフレームを二分探索し（非昇順は記述順維持）、式を含まない複数キー数値トラックについて作業領域ごとに最大 `1,024` 件の同一時刻サンプルを再利用します（式評価や副作用は省略しません）。`AnimationControllerProgram` は到達した式のコンパイル済みハンドルをプログラム寿命にわたって遅延保持し、グローバルキャッシュ（`4,096` 件）飽和後の再解析を防ぎます。
- **評価頻度制限（`AnimationEvaluationRateLimiter`）**: エンティティ・描画コンテキスト単位で完全評価を `30～240 Hz`（または `0` 無制限）に制御します。遅延到達時は中間サンプルをまとめて再生せず位相を維持して集約し、`query.delta_time` を最大 `0.25 + 1/rateHz` 秒まで進めます（`DeltaTracker.getGameTimeDeltaPartialTick(false)` 使用）。コンテキストや手持ち品の変化、クリップ再開始、待機中 `@sync`、遷移終端では即時評価を行います。
- **補助物理フィルター（`AuxiliaryPhysicsRuntime`）**: エンティティごとに最大 `256` 個の状態付きフィルター（`MAX_DELTA_SECONDS = 0.25s`）を保持し、`ysm.first_order`、`ysm.second_order`（周波数 `[0, 5]`・減衰係数 `[0, 1]` クランプ、数値安定性のため最大 `1,024` 分割の半陰的オイラー積分）、`ysm.perlin_noise`（`STBPerlin`）を計算します。現在または直前 tick に描画されている頻度制限中モデルでは次の描画フレームが向き基準を供給するため、tick 終端メンテナンスが異なるバニラ向きを交互に入力することはありません。
- **非同期リモート評価と距離別間隔**: ローカルプレイヤー、プレビュー、スクリプト、乱数、副作用を伴う式は描画スレッドで同期評価します。副作用のないリモート評価は不変の `SnapshotExpressionEnvironment` 上でデーモンプール（`ysm-ef-molang-evaluator`、`1..2` スレッド、各状態最大 `1` 件待機）により非同期実行され、さらにカメラ距離に応じた最小間隔が独立して適用されます。

| カメラからの距離 | リモート評価の最小間隔 |
| --- | --- |
| `16` ブロック以下 | 距離による追加間隔なし |
| `16` 超 ～ `32` ブロック | `1` tick |
| `32` 超 ～ `64` ブロック | `2` tick |
| `64` ブロック超 | `4` tick |

---

## 9. 手持ち品・両手持ちIK連結補正・装備レイヤー

### 独自手持ち品判定と通常アイテム補正スコープ

- **独自手持ち品の自動検出（`CustomHeldItemPolicy`・`PatchedItemInHandLayerMixin`）**: モデル ID 固定リストではなく、ジオメトリの可視変化と `hold`/`use`/`swing` の意味から独自武器・ツールの置換を検出します（エフェクトのみの弓ジオメトリは通常弓を消さずに重畳可能）。`PatchedItemInHandLayerMixin` は変換メッシュ描画スコープ内で置換対象の手だけ通常描画を抑制します。独自弓は右手基準と全身引き・リリース姿勢を維持し、通常のメインハンド弓は持ち替え担当および非自然はしご保持先を反対腕の `Tool` ジョイントへ合わせます（`HeldItemCorrectionMixin`）。
- **アクション時・形態別 `Tool` 位置補正（`HeldItemPoseResolver`, `TridentHeldItemCorrectionMixin`, `HandLocatorSelection`）**: Epic Fight 21.17 の `T(0, 0, -0.13) * Rx(-90)` と公式 YSM の `T(0, -1/16, -0.1) * Rx(-90)` の原点差を `YSM_ITEM_ORIGIN_ADJUSTMENT = T(0, -1/16, +0.03)` で補正します（照準中トライデントの `RenderItemBase` 迂回経路も `TridentHeldItemCorrectionMixin` で捕捉）。Epic Fight アクション中は各アイテム描画の間だけ `Tool` の平行移動を表示中の手へ一致させつつ回転・拡縮・武器固有モーションを維持し、引数姿勢を使う描画とアーマチュアを再取得するアドオン武器の双方へ同じ一時ビューを提供します。三人称の非人型形態では `HandLocatorSelection` が可視かつ非崩壊の単一候補（`RightHandLocator`/`LeftHandLocator` ～ `*8`）へ装着し、全候補非表示時は描画を抑制します。
- **装備レイヤーと `AttachmentArmatureScope`**: 変換済みプレイヤーメッシュでは防具・頭装備（`ConvertedArmorLayer` / `ConvertedHeadLayer` および一人称の `FirstPersonArmorGateMixin`）を非表示にし、`ConvertedElytraLayer` は一意な `ElytraLocator` ボーンがある場合にのみエリトラを描画します（Z 軸 `180°` 回転およびバニラの `+0.125Z` オフセット相殺）。マント・刺さった矢／針・通常手持ち品は `AttachmentArmatureScope` 内で描画され、レイヤー側からの `Armature#setPose` 書き込みを遮断しつつ `0..19` の表示姿勢を投影します（`>= 20` の拡張ジョイントは保持）。

### 両手持ち・納刀抜刀ポーズの連結IK補正（`TwoHandGripCoupler`）

Epic Fight の人型骨格は鎖骨（`Shoulder_R`/`Shoulder_L`）が首元の中心近くにあり、反対側の腰にある鞘・柄へ手を伸ばす際に鎖骨回転で約 `0.40 m` の肩口移動が生じます。一方 YSM モデルは上腕が外側の肩口にあるため、袖の破綻を防ぐ `ModelJointPivots` では鎖骨のレバーアーム移動が発生せず、そのままでは `Tool_R - Tool_L` が広がって刀身が鞘から外れます。さらに納刀姿勢では右手（柄）と左手（鞘）のローカル Z 軸が逆向きになるため、`YSM_ITEM_ORIGIN_ADJUSTMENT` を個別適用するとワールド空間で刃と鞘が離れます。

Epic Fight が 20 ジョイント以上の標準人型姿勢を担当し、両手とも Epic Fight のグリップ所有権を持ち（分離した独自武器・持ち替え遷移・非人型 `AUTHORED_SUBTREE` 手分岐がなく）、肘の継ぎ目が健全（誤差 `<= 0.01 m`）な場合に以下を実行します。

1. **連続連結ウェイト算出**: 両手間の近接度（`1 - smoothstep(0.84 * span, 0.96 * span, ||Tool_L - Tool_R||)`）と、`Tool_R` ローカル Z 軸上の同軸スライド判定（抜刀術・居合の抜き差し途中の刃先と鯉口の整合：`axial` `[-1.75, -0.05]`・`radial` `[0.30, 0.42]`）を組み合わせ、`MovementPoseTransition` 中は滑らかに減衰させます。
2. **鎖骨移動量重み付き 2 球交差射影**: エンティティの `translationScale` を考慮して目標拳差分を求め、抑制された鎖骨移動量が小さい側の手（腰に添えた鞘手など、バイアス `0.02F`）を基準に据えて反対側の腕を引き寄せ、両肩の到達球の交差領域（安全係数 `0.998`）へ射影します。
3. **解析的 2 ボーン腕 IK と `Tool` 原点整合**: リターゲット済みの肘曲げ平面を保った余弦定理で上腕・前腕の回転を解き、手持ち品回転抽出時には `ikHandRotation` を差し引いて刀身の軸傾きを防ぎます。さらに `LEFT_TOOL` の平行移動を厳密な `Tool_R - Tool_L` 間隔へ一致させ、`LEFT_TOOL` の `YSM_ITEM_ORIGIN_ADJUSTMENT` ワールド平行移動を `couplingWeight` に応じて `RIGHT_TOOL` 側のシフトへ補間することで逆向き Z 軸による刃・鞘のズレを解消します。

---

## 10. テクスチャ・マテリアル・GPUスキニング・Iris PBR

- **テクスチャ解決・PBR 再読込復旧・フレーム予算付きアップロード（`OfficialTextureResolver`, `CombatMeshCache`, `FrameUploadQueue`）**: 公式 YSM のメモリ内テクスチャが健全に利用できればそれを優先します。公式テクスチャ不在時、または `OculusPbrBridge.hasInvalidCompanion`（`PBRTextureManager` + `GL11::glIsTexture`）がリソース再読込による公式 Iris PBR 法線／スペキュラー GL テクスチャの無効化を検知した場合は、保持している PNG フォールバックを別スレッドでデコードして `FrameUploadQueue`（最大同時予約 `8` 件、`STBImage.stbi_info_from_memory` 事前計測による `128 MiB` ソフトピーク容量目標、`RenderFrameEvent.Pre` 時 `10 ms`/フレームの GL アップロード予算）で登録します。PBR 復旧中はフォールバックのアップロード完了まで公式ベーステクスチャを維持してから `PBR_RECOVERY_LOCATIONS` へ切り替え、復旧不要になった時点で `5` tick 遅延後に重複 GL テクスチャを解放します。
- **マテリアル制御（`ModelRenderTypes`・`LayerBufferFlush`）**: `all_cutout` はサブクラス化されていないバニラ `CompositeRenderType` を複製（`512` 件 LRU、シェーダー・透過・`sortOnUpload` ソート状態を維持）して主描画の背面カリングを有効化し、輪郭線や拡張 RenderType はそのまま保ちます。`render_layers_first` は不変の `MeshDrawSnapshot` を用いて本体より先に三人称レイヤーを 1 回描画し、`LayerBufferFlush` で `MultiBufferSource.BufferSource` および `OutlineBufferSource` をフラッシュします（スペクテイター時はスキップ）。
- **Compute／CPU スキニング切替（`CompatHumanoidMesh`）**: 合成姿勢数と各サブメッシュ（ベース／`ysmGlow*`）の部位数の合計が Epic Fight 21.17 のパレット上限に収まるかを検証します。Iris 導入時または非永続バッファ転送時は各サブメッシュ `256` 部位（`8 * 32` bit）の表示フラグ上限も適用され、Iris なしの persistent mapping では動的な表示フラグ領域を維持します。容量超過・未対応時は `EpicFightRenderTypes.makeTriangulated` による三角形 CPU スキニングへフォールバックします。
- **Iris Shaders LabPBR ブリッジ（`OculusPbrBridge`・`CompatPbrTexture`）**: Iris 1.8+（`net.irisshaders.iris.pbr.loader` および旧 Iris PBR API 名前空間）に `CompatPbrTexture` 用 `PBRTextureLoader` を登録し、フォールバック・サーバー転送・再読込復旧テクスチャの LabPBR 法線・スペキュラーマップをシェーダー再読込後も再生成します。

---

## 11. マルチプレイ同期プロトコルとモデル転送

### プロトコル構成と選択・設定変数・表示方針の同期

`CompatNetwork` は必須 `PayloadRegistrar`（`PROTOCOL = "1"`、`HandlerThread.NETWORK`）に **24 種類の `CustomPacketPayload`**（`ysm_epicfight_compat:<type>`）を登録し、モデル選択、チャンク分割モデル転送、設定変数、攻撃振り音、プレイヤー／メイド／関連エンティティの表示方針、`ysm.sync`、盾防御通知を扱います。

- **モデル選択同期（`PlayerSelectionNbt`・`SelectionBroadcaster`）**: シリアライズされた NeoForge プレイヤー Attachment NBT（`"neoforge:attachments"`）から公式 YSM のモデル・テクスチャ識別子を読み取ります。統合サーバーは直接参照し、専用サーバーは `20` tick ごとのポーリングおよび状態遷移時に識別子のみの `SelectionUpdateMessage`（最大 `4,096` 文字）を配信します。
- **2 フェーズ ACK 付き設定変数同期（`ConfigurationVariableBroadcaster`, `ConfigurationSyncSession`, `ConfigurationPlayerTransitions`）**: `YsmConfigurationExpressionMixin` で捕捉した設定式は所有者クライアント側で 1 回だけ評価され、有限 `double` の `v.*` 差分（最大 `256` 変数、`VarInt(-1)` 確認応答形式マーカー付き）として管理されます。クライアントは `ConfigurationVariableScopeRequestMessage`／`ReplyMessage`（`20` tick ごとに再試行）で `serverScope` UUID を取得してから連番付き更新を送り、`ConfigurationVariableSnapshotMessage` の `throughSequence` で確認された予測値のみを確定させます。`ConfigurationPlayerTransitions` により、死亡時（`Clone(wasDeath = true)`）は即座に消去して `ServerTickEvent.Post` でリスポーン同期を行い、エンド帰還（非死亡 Clone）では値を保持、ディメンション移動時（`PlayerChangedDimensionEvent`）にはリセットします。
- **所有者解決済み表示方針と意味的移動状態（`HeldItem*`, `MovementAnimation*`, `SubEntity*`, `Maid*`）**: 除外テーブル自体は送信せず、解決済み判定のみを同期します。
  - *移動・連携動作*: `MovementAnimationDisplayState` は `movement`、`ysmOwned`、`naturalLadderPose`、および `parcool:*`/`swem:*` の許可クリップ名を同期します。`ysmOwned == false` の場合も、持ち替え遷移の下地クリップ選択のため所有者側の正確な `MovementAnimationType`（`remoteMovementOverride`）が観測クライアントへ提供されます。
  - *飛翔体・釣り針・乗り物*: `ClientMaidPreferenceSync` がローカル設定・タグ世代・モデル定義世代から不透明な方針 epoch UUID（`OwnerPreferenceEpochMessage`、サーバー側 `10` tick クールダウン付き）を生成します。`SubEntityPreferenceBroadcaster`（最大 `4,096` 件追跡、クライアント側は毎 tick 最大 `16` 件ずつ遅延評価しつつ対象モデルをキャッシュ保護）はサーバー側の `epicFightRendering` フラグも同梱するため、発射主が描画範囲外へ出た飛翔体でも戦闘モード判定を維持できます（`SubEntityRenderPolicy`）。

### 専用サーバーからのモデル転送（`ServerModelTransfers`, `ClientModelTransfers`, `GeometryTransferCodec`）

追跡中のオンラインプレイヤー（または保持メイド経路）のモデルを持たないクライアントは `ModelRequestMessage`（リモートキャッシュの SHA-256 を添えた条件付き確認に対応。応答は `DATA` / `UNCHANGED` / `UNAVAILABLE`）を送信します。

- **サーバー送信パイプラインと不変ペイロード共有**: `ServerModelTransfers` はワーカー処理前（`ysm-ef-model-sender` `2` スレッド、メモリキャッシュ `8` モデル／`128 MiB`）と各 tick のチャンク投入直前（毎 tick 最大 `16` チャンク = `8 MiB` をラウンドロビン送信、1 チャンク `512 KiB`・最大 `128` チャンク、受信者ごとに `10` 秒あたり `16` 要求・`128 MiB` の `ModelTransferRateLimiter` 制限）の両方でエンティティ ID/UUID・追跡関係・現在選択を再確認します。送信ワーカーが分割した不変の `ModelChunkMessage` レコードを受信者間で共有し、各接続のネットワークスレッド上で `StreamCodec` により符号化します。準備中と配信待ちで最大 `32` 転送および約 `129.5 MiB`（`135,806,976` B）のバイト予算を共有します。
- **転送コーデックと無限長アニメーション保持（`GeometryTransferCodec`）**: `"YEF2"`（`0x59454632`、`VERSION = 1` + `UNBOUNDED_DURATION_MARKER = 0x7FC05945`）形式でジオメトリ（最大 `65,536` ボーン・`2,000,000` 面・深度 `1,024`）、アニメーション、Controller、Molang 関数、音声／パーティクル参照、ベース／LabPBR テクスチャを GZIP 圧縮します（圧縮上限 `64 MiB`、展開上限 `256 MiB`、ベース＋PBR テクスチャ合計上限 `128 MiB`）。明示的な無限長アニメーション宣言（`Float.POSITIVE_INFINITY`）は `0.0F`（キーフレーム導出長）と区別してネットワーク転送およびリモートキャッシュ全体でそのまま保持され、`NaN`・`-Infinity`・他フィールドの非有限値は拒否されます。
- **クライアント容量予約と要求集約（`ClientModelTransfers`）**: ディスク照会や通信要求の前に予約枠（最大 `2` 枠・圧縮予算合計 `256 MiB`、GPU 登録完了または破棄まで保持しキャンセル済みワーカーも終了まで計上）を確保します。需要テーブル（最大 `256` モデル・`1,024` エンティティ）で同一モデル要求を集約し、`5` 秒ごとの再要求と無進行 `30` 秒のタイムアウトを管理します。

---

## 12. 永続キャッシュ・ライフサイクル・任意アダプター・ソース構成

### 永続キャッシュと再読込ライフサイクル

`CombatMeshCache`（ワーカー `2..4` スレッド、同時変換 `Semaphore(2)`、`recordRenderCall` -> `Minecraft.tell` の 2 段階 GPU VBO 完了フェンス）は、セッションメモリ層と `config/ysm_epicfight_compat/cache/` 配下の 3 種の独立 LRU ディスクキャッシュを連携させます。

| ディレクトリ | キー名前空間と再利用検証 |
| --- | --- |
| `client` | `"client\0" + modelId`。ローカル元データと継承 `default` アセットの SHA-256 ダイジェストで検証。 |
| `remote` | `"remote\0unbounded-animation-duration-v1\0" + serverIpOrIntegrated + "\0" + modelId`。サーバー側 SHA-256（`UNCHANGED` / `DATA`）で再検証。 |
| `server` | `"server\0" + modelId`。サーバー側元データの SHA-256 で検証（`serverModelDiskCacheEnabled = false` 時は既存ファイルを残したままディスク層を迂回）。 |

- **バイナリエンベロープ（`ModelDiskCache`）**: `<sha256>.cache` ファイルに 84 バイトの `"YEC1"`（`0x59454331`、`VERSION = 1`）ヘッダー（`validationDigest` と `payloadDigest` による整合性検査であり、暗号化や DRM ではありません）を付与し、シンボリックリンク拒否と一時ファイルからのアトミック置換で書き込みます。
- **メンテナンス・再読込フック（`ClientMaintenanceEvents`）**: クライアントの `/ysm reload`・`/ysm model reload` コマンド実行（`CommandEvent`）を検知して公式 YSM の再読込完了を待つ `40` tick（`2` 秒）遅延フラッシュを予約し、失敗したローカル変換のファイル更新確認を `100` tick（`5` 秒）周期で実行します。`TagsUpdatedEvent` での方針 epoch 更新や、リソース再読込・切断時の世代番号（generation）による遅延ワーカー結果破棄もここで行います。

### 任意アダプター・起動時警告フィルター・UI 入力保護

| 連携・コンポーネント | 実装境界 |
| --- | --- |
| Touhou Little Maid + EpicFight_TouhouLittleMaid *（未有効・将来移植用に保持）* | 将来の `1.21.1` 移植に備えてアダプター実装と任意 `@Pseudo` Mixin（`TouhouMaidAnimationStateMixin` / `TouhouMaidRendererMixin`）を保持していますが、`ef_tlm` 不在のため実行時は無効のまま待機します（契約内容: `EntityMaid` の公開 YSM 選択フィールド参照、`PatchedLivingMaidRenderer` 限定のメッシュ置換、`0.8x` 倍率への `1.25x` 逆補正、拡張サブツリーの人型番号除外）。 |
| ParCool | NeoForge Attachment 経由で `24` 種のネイティブ `Animator` 状態・時計をアニメーターを進めずに参照し、`37` 種の `parcool:*` クリップへ対応付けます（ネイティブ `Crawl` は通常の `crawl_*` 規則へ委譲）。 |
| Epic ParCool | Chain movement（`8` 種）・Wall movement（`10` 種）の計 `18` パスを Epic ParCool 優先として予約し、さらに `fastRunToolsOnBack`（`epicparcool:biped/fast_run` + `backToolJoint()`）で走行中の背面武器収納と YSM 手持ち品非表示を連携させます。 |
| SWEM | 生存する `LegacySwemHorse` に直接騎乗するプレイヤーについて `PlayerAnimator` の `swem:animations` レイヤーを参照し、`11` 種の `swem:*` クリップを再生します（古い ParCool 状態より優先）。 |
| Iris Shaders | `CompatPbrTexture` 用 LabPBR ローダー登録に加え、リソース再読込で公式 YSM 側の Iris PBR 付随テクスチャが失われた際の `PBR_RECOVERY_LOCATIONS` 戦闘中自動復旧を担います。 |
| Configured（`2.6.3+`） | `ConfiguredAnimationRateSlider`（`30～240 Hz`＋右端 `Unlimited`）、`NeoForgeConfig`／`NeoForgeFolderEntry` における未導入 ParCool／SWEM 項目の非表示化と全体リセット時の保存値保護、ワールド内での選択中モデル行の自動追加に加え、`ConfiguredConfigUpdates`（`CommentedConfig#putAll` リダイレクト）でカテゴリ部分保存時の未編集兄弟キー消失を防ぎます（`ActionResult#asBoolean()` 失敗時は未保存状態を保持）。`DecodedRuleCache` が未変更 `ModConfigSpec` ルール表の不変デコード結果を再利用します。 |
| 起動時警告制御・UI クリック保護 | `YSMCompatibilityWarningFilter` + `YSMCompatibilityWarningState` が `FMLLoadCompleteEvent` で `ModLoader.getLoadingIssues()`（`Severity.WARNING`）から `"yes_steve_model"` + `"error.yes_steve_model.incompatible_mod"` + `["Epic Fight"]` のみを厳密判定し、初回起動時は表示したまま `epicFightCompatibilityWarningShown = true` を保存、2 回目以降のみ除去します。`ScreenInputEvents` + `ClosingScreenClickPolicy`（`LOWEST` 優先度）は画面を閉じた未処理クリックを消費（`Result.FORCE_HANDLED`）し、直後の誤攻撃を防ぎます。 |

### ソース構成

パッケージ名は `src/main/java/net/okitsu/ysmepicfightcompat` からの相対パスです（`mixin` には `28` 個の Mixin クラス／アクセサーと `YsmReferenceMapper` を配置）。

| 領域 | パッケージ |
| --- | --- |
| モデル探索・V2/V3 パッケージ復号・Bedrock ジオメトリ解析 | `assets`, `assets.binary`, `geometry` |
| アニメーション選択・Molang／スクリプト・Controller・補助物理・音声／パーティクル | `animation` |
| スキンメッシュ変換・構造リグ解析・姿勢合成・両手持ち IK・GPU キャッシュ | `mesh` |
| バージョン付き永続ディスクキャッシュ（`client` / `remote` / `server`） | `cache` |
| 戦闘描画引き渡し・一人称／インベントリスコープ・装備レイヤー・Mixin | `render`, `render.layer`, `event`, `input`, `mixin` |
| 選択同期・ACK 付き設定変数・方針 epoch・`ysm.sync`・モデル分割転送 | `network`, `network.geometry`, `network.message` |
| 任意連携ブリッジ・Configured UI 拡張 | `integration.tlm`, `integration.parcool`, `integration.swem`, `integration.oculus`, `integration.configured` |
| TOML 設定定義・ルールキャッシュ・起動時警告フィルター | `config`, `compat` |
| 公式 YSM 意味的ソースエイリアス | `ysmref`（`META-INF/ysm-mapping-api/requests-v1.json` と対応） |
