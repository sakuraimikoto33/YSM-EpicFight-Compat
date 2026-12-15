# YSM Epic Fight Compat

[English](README.md)

公式 **Yes Steve Model（YSM）** で選択したプレイヤーモデルを、**Epic Fight** の戦闘アニメーションで描画する互換 Mod です。Epic Fight の戦闘用レンダラーが有効でない通常時は、公式 YSM がそのままプレイヤー描画を担当します。

## 目次

- [バージョンブランチ](#バージョンブランチ)
- [主な機能](#主な機能)
- [導入方法・マルチプレイ要件](#導入方法マルチプレイ要件)
- [任意の連携Mod](#任意の連携mod)
- [設定](#設定)
- [モデル・装備・フォーマットの仕様](#モデル装備フォーマットの仕様)
- [ビルド](#ビルド)
- [ドキュメント](#ドキュメント)
- [共通アセットの管理方針](#共通アセットの管理方針)
- [クレジット](#クレジット)
- [ライセンス](#ライセンス)

## バージョンブランチ

| Minecraft | ローダー | Java | 状態 | ブランチ |
| --- | --- | --- | --- | --- |
| 1.20.1 | Forge 47.4.10 以降 | 17 | 実装済み | `mc/1.20.1` |
| 1.21.1 | NeoForge 21.1.235 以降 | 21 | 実装済み | `mc/1.21.1` |

`main` ブランチではプロジェクト全体のドキュメント、メンテナンス方針、ライセンス、バージョン横断で再利用する共通アセットを管理しています。ビルド可能な Mod ソースおよび厳密な依存バージョン定義は各 `mc/<minecraft-version>` ブランチで管理しているため、ビルドや各環境固有の要件確認は対象ブランチへ切り替えて行ってください。

## 主な機能

- **戦闘モデルのレンダリング**: Epic Fight の一人称・三人称戦闘描画で公式 YSM のプレイヤーモデルを使用します。未対応・変換失敗時は安全に Epic Fight 標準メッシュへフォールバックします。
- **モデルフォーマット**: マニフェスト形式フォルダ（`ysm.json`）、旧フラット形式フォルダ（`main.json` + `arm.json` + PNG テクスチャ）、および暗号化パッケージを含む `.ysm`（V2 / V3）パッケージを読み込めます。
- **アニメーション・Molang・エフェクト**: モデル定義の移動、揺れ物・補助物理（`ysm.first_order` / `ysm.second_order` / `ysm.perlin_noise`）、持ち替え、Bedrock Controller、Molang スクリプト・関数、エモート／ルーレット（`extra*`）、音声、パーティクル（1.21.1 での 1.20.1 旧パーティクル構文互換を含む）に対応します。
- **独自武器・両手持ち／納刀抜刀の連結補正**: モデル定義の武器・弓・投射物・釣り針・乗り物に加え、解析的 2 ボーン腕 IK（`TwoHandGripCoupler`）により、刀・太刀・居合／抜刀術などの両手持ち・納刀／抜刀アニメーションでも肩の接続を保ったまま刃と鞘・両手の位置関係を正確に維持します。
- **サードパーティ装備描画 Mod との共存**: Armourer's Workshop のように Epic Fight のメッシュ描画をラップしたり、一人称・三人称で被覆部位のボーンをゼロスケール化する外装 Mod と競合せず共存します。
- **マルチプレイ同期**: 選択モデル・テクスチャ、セッション設定変数、スクリプト同期（`ysm.sync`）、攻撃振り音の置き換え判定、盾防御クールダウン、所有者解決済みの表示方針を同期し、未所持クライアントへのモデル転送と整合性検証付きディスクキャッシュを備えます。
- **外部 Mod 連携**: Configured、Touhou Little Maid + EpicFight：TouhouLittleMaid（1.20.1）、ParCool!、\[Official\] Epic ParCool、SWEM、Oculus（1.20.1）／Iris Shaders（1.21.1）と連携します。

## 導入方法・マルチプレイ要件

- **必須 Mod（クライアント・サーバー共通）**: 公式 **Yes Steve Model**（`2.6.0` 以降）、**Epic Fight**（1.20.1 Forge は `20.14.17` 以降、1.21.1 NeoForge は `21.17.3.1` 以上 `21.18` 未満）、および対象 Minecraft バージョンに対応する **[YSM Mapping API](https://github.com/sakuraimikoto33/YSM-Mapping-API)**（`0.1.8` 以降）が必要です。
- **専用サーバーからのモデル配信**: 他プレイヤー（または対応メイド）が選択したモデルをローカルに持たないクライアントには、専用サーバーの `config/yes_steve_model/`（`builtin` / `built` / `custom` / `auth`）から検証済みの圧縮モデルデータが自動転送されます（元の `.ysm` ファイル自体やモデル内音声バイト列は転送されません）。
- **初回起動時の互換性警告について**: 公式 YSM は Epic Fight 導入時にローダーの起動時警告画面を表示します。本 Mod は公式の案内を一度確認できるよう**初回起動時のみ警告をそのまま表示**し、`epicFightCompatibilityWarningShown = true` を記録して**2回目以降の起動から該当警告のみを自動抑制**します。

## 任意の連携Mod

プレイヤーモデルの基本連携には以下の Mod は不要です。導入する場合は各 Mod 自体の前提 Mod もあわせて導入してください。

| Mod | 対応環境 | 連携内容 |
| --- | --- | --- |
| [Configured](https://www.curseforge.com/minecraft/mc-mods/configured) | 両方 | クライアント専用のゲーム内設定画面を追加します（評価頻度スライダー・モデル別除外エディター対応）。 |
| [Touhou Little Maid](https://www.curseforge.com/minecraft/mc-mods/touhou-little-maid)（`1.5.x`） + [EpicFight：TouhouLittleMaid](https://modrinth.com/mod/epicfight_touhoulittlemaid)（`1.1.x～1.3.x`） | 1.20.1 Forge | Epic Fight タスク中のメイドに選択中の YSM モデル・所有者表示方針・ルーレット音声を適用します。 |
| [ParCool! ~ Minecraft Parkour ~](https://www.curseforge.com/minecraft/mc-mods/parcool) | 両方 | パルクール動作中、YSM モデルに対応する `parcool:*` アニメーションがあれば再生します。 |
| [\[Official\] Epic ParCool](https://www.curseforge.com/minecraft/mc-mods/official-epic-fight-x-parcool) | 両方 | Chain movement・Wall movement では Epic ParCool 側のアニメーションを優先し、`fast_run` で武器を背負う動作中は YSM 側の手持ち保持ポーズと置換武器モデルも自動で収納・非表示にします。 |
| [Star Worm Equestrian (Upgrading Horses)](https://www.curseforge.com/minecraft/mc-mods/swem) (SWEM) | 両方 | SWEM の馬への騎乗中、YSM モデルの `swem:*` 騎乗アニメーションを再生します。馬自身の見た目や挙動は変更しません。 |
| [Oculus](https://www.curseforge.com/minecraft/mc-mods/oculus) / [Iris Shaders](https://www.irisshaders.dev/) | Oculus（1.20.1）<br>Iris（1.21.1） | フォールバック／サーバー転送テクスチャの LabPBR 法線・スペキュラーマップをシェーダーへ公開します。1.21.1 Iris ではリソース再読込で公式 YSM 側の PBR 付随テクスチャが失われた際の戦闘描画復旧も担います。 |

- **1.21.1 でのメイド連携について**: EpicFight：TouhouLittleMaid には 1.21.1 版が存在しません。将来の移植に備えて `mc/1.21.1` にもアダプターコードを残していますが、必須 Mod が揃わない限り無効のまま待機します（未公開版との互換性を保証するものではありません）。
- **ParCool・SWEM の適用範囲**: 外観上のポーズのみを切り替える機能であり、移動性能・当たり判定・戦闘仕様は変わりません。攻撃・防御・被弾などの戦闘アクション中は常に Epic Fight のアニメーションが優先されます。

## 設定

設定ファイルは `config/ysm_epicfight_compat/` 配下に生成されます。

| ファイル | 内容 |
| --- | --- |
| `ysm_epicfight_compat-client.toml` | クライアントの表示、評価頻度、アニメーション切替、モデル置換、モデル別除外リスト、クライアントキャッシュ設定（`[client]`、`[client.cache]`、および `[common.*]` 全般）。 |
| `ysm_epicfight_compat-common.toml` | 統合サーバー・専用サーバー共通のモデル転送キャッシュ設定（`[server.cache]`。ワールド別の `serverconfig` ではありません）。 |

Configured の設定画面または TOML ファイルの直接編集に対応しており、保存・再読込した内容はゲームを再起動せずに即時反映されます。設定値や除外リスト自体は本人のクライアント内に留まり、マルチプレイでは現在の状態に対する解決済みの表示・姿勢判定のみを同期します。

### クライアント表示・評価頻度 — `[client]`

| キー | 初期値 | 指定範囲 | 効果 |
| --- | --- | --- | --- |
| `suppressBattleModeOverlay` | `true` | `true` / `false` | Epic Fight の戦闘モード中、公式 YSM の左上プレイヤーオーバーレイ表示を隠します。 |
| `animationEvaluationRateLimitHz` | `60` | `30～240` または `0`（無制限） | モデルコンテキストごとのアニメーション・Molang スクリプト・Controller 評価の毎秒上限目標です。状態変化時は期限前でも即時評価されます。 |
| `epicFightCompatibilityWarningShown` | `false` | `true` / `false` | 公式 YSM の起動時 Epic Fight 警告を一度表示したかを記録する自動管理フラグです。Modpack 等で最初から非表示にしたい場合は `true` を指定できます。 |

- `animationEvaluationRateLimitHz` は描画 FPS やゲーム tick を制限せず、再生速度も変えません。評価間隔の途中フレームでは、直前の YSM 評価結果を最新の Epic Fight 戦闘ジョイントと合成して描画します。
- Configured のスライダーは **30 Hz ～ 240 Hz、右端が無制限（`0`）** となっており、左右キーで `1 Hz` 刻みの調整が可能です（リセット時は `60`）。`0` を選んだ場合も、対象リモートモデルの距離別更新間隔（`16` / `32` / `64` ブロック境界）は引き続き適用されます。

### アニメーション — `[common.animations]`

| キー | 初期値 | 効果 |
| --- | --- | --- |
| `useYsmHeldItemSwitchAnimations` | `true` | Epic Fight が通常描画するアイテムの持ち替え時に YSM の取り出し姿勢を再生します。YSM 置換モデルを持つアイテムは `useYsmHeldItemModels` に従います。 |
| `useYsmMovementAnimations` | `true` | 非戦闘アクション時に YSM の全身移動アニメーションを使用します。戦闘アクション中は Epic Fight が優先されます。 |
| `useNaturalLadderAnimations` | `true` | YSM のはしご専用アニメーションに腕の動きがある場合、両腕で昇降し通常アイテムを収納・YSM 置換武器を非表示にします（移動設定が有効かつはしご状態が除外されていないプレイヤーに適用）。 |
| `useYsmParCoolAnimations` | `true` | 戦闘モード中、対応する YSM の `parcool:*` アニメーションを有効化します（通常移動設定とは独立）。 |
| `useYsmSwemAnimations` | `true` | 戦闘モード中、対応する YSM の `swem:*` 騎乗アニメーションを有効化します（通常移動・乗り物モデル設定とは独立）。 |

ParCool・SWEM の項目と除外エディターは、対応 Mod が導入されている環境でのみ画面に表示されます。未導入時も保存済みの設定値は保持され、Configured の全体リセットを行っても消去されません。

### モデル置換 — `[common.models]`

| キー | 初期値 | 効果 |
| --- | --- | --- |
| `useYsmHeldItemModels` | `true` | モデル定義の独自武器・ツールおよび付随する保持・使用・振りアニメーションを使用します。置換定義がないアイテムは Epic Fight が描画します。 |
| `useYsmProjectileModels` | `true` | 対応する手持ち品置換モデルが制御していない投射物について、モデル定義の投射物ジオメトリを使用します。 |
| `useYsmVehicleModels` | `true` | モデル定義の乗り物ジオメトリと対応する騎乗姿勢を使用します。`false` にするとその騎乗姿勢および乗客位置補正も Epic Fight 側へ戻ります。 |

- **関連エンティティの判定規則**: 釣り針は常に釣り竿の手持ち品設定に従います。弓・トライデントの投射物は、モデルが該当武器の通常保持置換を持つ場合は手持ち品設定に従い、持たない場合（およびクロスボウの投射物）は `useYsmProjectileModels` に従います。

### モデル別の除外設定 — `[common.*.exclusions.*]`

7 種類の除外テーブルはすべて初期値が空（`{}`）です。**引用符で囲んだ YSM モデル ID** ごとに、有効な機能を個別に無効化する対象を配列で指定します（メイン設定が `false` の機能を除外設定で有効化することはできません）。

| クライアント設定内のテーブル名 | モデルごとに指定できる値 | 1モデルあたりの上限数 |
| --- | --- | --- |
| `common.models.exclusions.heldItemModelExclusions` | アイテム ID または `#アイテムタグ` | `256` |
| `common.models.exclusions.projectileModelExclusions` | エンティティ種別 ID または `#エンティティ種別タグ` | `256` |
| `common.models.exclusions.vehicleModelExclusions` | エンティティ種別 ID または `#エンティティ種別タグ` | `256` |
| `common.animations.exclusions.heldItemSwitchAnimationExclusions` | アイテム ID または `#アイテムタグ`（空手への持ち替えは `minecraft:air`） | `256` |
| `common.animations.exclusions.movementAnimationExclusions` | 下記の移動状態名 | `14` |
| `common.animations.exclusions.parcoolAnimationExclusions` | 下記の ParCool 動作名（`parcool:` 接頭辞なし） | `37` |
| `common.animations.exclusions.swemAnimationExclusions` | 下記の SWEM 騎乗名（`swem:` 接頭辞なし） | `11` |

#### 記述ルールと検証仕様

- **引用符と正規化**: `/` や `.` が TOML の階層区切りと解釈されないよう、モデル ID は必ず `"example/model"` のように引用符で囲んでください。前後の空白除去と小文字正規化を行って照合します（各テーブル最大 `256` モデル、モデル ID・各指定文字列とも最大 `256` 文字、ワイルドカード `*` 不可）。
- **名前空間とタグ表記**: アイテム・エンティティの ID／タグで名前空間を省略した場合は `minecraft:` として扱われます。ローダー別の慣用タグは対象バージョンに合わせて指定してください（例: **1.20.1 Forge** では `"#forge:tools/bows"`、**1.21.1 NeoForge** では `"#c:tools/bow"` やバニラタグ `"#minecraft:swords"`）。
- **テーブル単位の整合性検証**: 手動編集で未定義の状態名・不正な構文・制御文字・大文字小文字違いの重複モデルキー・要素数上限超過が含まれる場合、修正されるまで該当テーブル全体が空として扱われます。
- **Configured 画面での編集**: **ワールド参加中**に設定画面を開くと、現在選択中の YSM モデルが自動的に編集行として追加されます（タイトル画面から開いた場合は保存済みの非空モデル行のみ表示されます）。空の行は保存時に自動省略されます。

#### 設定例（`ysm_epicfight_compat-client.toml`）

```toml
[common.models.exclusions.heldItemModelExclusions]
# 1.20.1 Forge では "#forge:tools/bows"、1.21.1 NeoForge では "#c:tools/bow" 等を使用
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

#### 指定可能な状態・動作名一覧

- **移動状態（`movementAnimationExclusions`）**:
  ```text
  walk, run, sneak_idle, sneak_move, jump, creative_flight, elytra_flight,
  swim, water_idle, crawl_idle, crawl_move, ladder_idle, ladder_up, ladder_down
  ```
- **ParCool（`parcoolAnimationExclusions`）**:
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
- **SWEM（`swemAnimationExclusions`）**:
  ```text
  idle, walk, trot, canter, canter_ext, gallop,
  jump_lv1, jump_lv2, jump_lv3, jump_lv4, jump_lv5
  ```

### キャッシュ設定 — `[client.cache]`・`[server.cache]`

| ファイル・テーブル | キー | 初期値 | 指定範囲 | 効果 |
| --- | --- | --- | --- | --- |
| クライアント（`[client.cache]`） | `clientModelMemoryCacheTargetCount` | `64` | `8～512` | メモリに保持する変換済みモデル数の目標値です。使用中・処理待ちのモデルは保護されるため厳密な上限ではありません。 |
| クライアント（`[client.cache]`） | `clientModelDiskCacheMiB` | `64` | `0～4096` MiB | 解析済みローカルモデル（`cache/client`）のディスク容量上限です。`0` で無効化・消去します。 |
| クライアント（`[client.cache]`） | `remoteModelDiskCacheMiB` | `64` | `0～4096` MiB | サーバーから受信したモデル（`cache/remote`）のディスク容量上限です。`0` で無効化・消去します。 |
| 共通（`[server.cache]`） | `serverModelDiskCacheEnabled` | `true` | `true` / `false` | 生成済み転送データ（`cache/server`）のディスク保存を有効化します。`false` では既存ファイルを消去せずディスク層を迂回し、メモリ内キャッシュのみ維持します。 |
| 共通（`[server.cache]`） | `serverModelDiskCacheMiB` | `256` | `0～4096` MiB | 生成済み転送データのディスク容量上限です。`0` で保存を停止し、`serverModelDiskCacheEnabled` が `true` の場合はメンテナンス時に既存データを消去します。 |

ディスクキャッシュは `config/ysm_epicfight_compat/cache/{client,remote,server}` にハッシュ名・整合性ダイジェスト付きのバイナリ形式で保存され、アクセス時や定期メンテナンス時に整理されます。

## モデル・装備・フォーマットの仕様

- **カタログ探索と対応ジオメトリ**: モデルは `config/yes_steve_model/{builtin,built,custom,auth}` から解決され、`/ysm reload` や `/ysm model reload` 実行時も完了後に戦闘用キャッシュが自動更新されます。Bedrock `1.12.0+` の `minecraft:geometry` キューブメッシュ、1 ピクセル未満のボックス UV、`ysmGlow*` 最大光量ボーン、`all_cutout`、`render_layers_first` に対応します（JSON の `poly_mesh`、面別の `uv_rotation`、旧 `1.8.0`/`1.10.0` スキーマは対象外です）。
- **防具・エリトラ・手持ち品**: 変換済みプレイヤーメッシュでは防具と頭装備を非表示にし、エリトラは利用可能な `ElytraLocator` ボーンが一意に定まる場合のみ描画します。通常の手持ち品は表示中の手（非人型形態では一意に定まる `RightHandLocator` / `LeftHandLocator` 系ボーン、最大 `*8`）へ追従し、両手持ち・納刀ポーズでも位置と向きを維持します。
- **非人型・複合構造**: 骨格構造から識別された非人型ルートや追従サブツリーはモデル定義の動きを維持します（非人型向けの新しい戦闘モーションを自動生成するものではありません）。
- **セッション設定変数と画面クリック保護**: YSM の追加アニメーション／設定ボタンから書き込まれる通常の `v.*` 変数はセッション内でマルチプレイ同期され、エンドからの帰還では維持、死亡時およびディメンション移動時にリセットされます。また、ルーレット等の画面を閉じたクリックは消費されるため、閉じた瞬間に誤って攻撃が出ることはありません。

## ビルド

対象バージョンのブランチ（`mc/1.20.1` は **Java 17**、`mc/1.21.1` は **Java 21**）へ切り替え、`PATH` に **Git** が通った状態で実行します。

```powershell
./gradlew.bat build
```

- **配布用 JAR**: `build/libs/ysm-epicfight-compat-mc<mc-version>-<mod-version>-all.jar` に出力されます（`zstd-jni` を Jar-in-Jar で同梱し、`YSM Mapping API` は外部必須 Mod として分離しています。`mc/1.20.1` ではスリム `.jar` ではなく必ず `-all.jar` を使用してください）。
- **YSM Mapping API の解決とローカル指定**: 既定では `settings.gradle` が `YSM-Mapping-API` の Git タグを参照して対象 Minecraft 向けの最新安定版を自動選択します。オフライン環境、`--configuration-cache` 利用時、またはローカルで同時開発する場合は `-PysmMappingApiPath=<YSM-Mapping-APIのパス>` を指定してください。
- **検証・ベンチマーク**: `./gradlew.bat check` で単体テストと配布 JAR の境界検査（`verifyDistributions`）を実行できます。任意の合成ベンチマークは `./gradlew.bat animationBenchmark` で実行します。

## ドキュメント

- [実装詳細](docs/implementation.ja.md)

## 共通アセットの管理方針

プロジェクト画像、スクリーンショット、ドキュメント用テンプレートなど、複数の Minecraft バージョンで再利用するファイルは、追加時に `main` ブランチの `assets/` へ配置します。

- 生成済みアセットの更新に必要な場合は、編集元ファイルもあわせて保存します。
- 第三者の素材には作者、ライセンス、入手元を記録します。
- 安定した分かりやすいファイル名を使用し、特定の Minecraft バージョン固有の内容を含めません。
- 依存 JAR、ビルド生成物、ゲームファイル、モデルパッケージは共通アセットとして保存しません。
- 特定の Minecraft バージョンだけで使用するアセットは、そのバージョンブランチに配置します。

## クレジット

- [Yes Steve Model](https://modrinth.com/mod/yes-steve-model) — YesSteveModel team.
- [Epic Fight](https://www.curseforge.com/minecraft/mc-mods/epic-fight-mod) — Antikythera Studios.

## ライセンス

このプロジェクトには [MIT License](LICENSE) が適用されます。
