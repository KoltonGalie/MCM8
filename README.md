# MCM8

MCM8 is a NeoForge 1.21.1 fork of [Liu Mei's NoRestart](https://github.com/WanConcubine/Mod-Reloader).
MCM8 can download and activate compatible mods while Minecraft is running. The
Installed tab can also pause and resume supported client event listeners for the
current session. The NoRestart hot-add command `/modreloader add` remains available.

## Joining a server with a pack

1. Join from Multiplayer. If MCM8 offers its own update, read **What's new** and choose **Update and rejoin** in Prism. **Later** continues with your installed version when the server allows it.
2. Review the server address, changes and download size. Hover over a file for its path and details. **All files** also shows current files, skipped recommendations and local settings. Turning recommendations on or off updates the totals.
3. **Install once** asks again for future changes. **Trust and install** allows future pack changes and automatic restarts for that server. Only accept packs from people you trust. Mods run with Minecraft's permissions.
4. Keep Prism open. MCM8 backs up files it replaces, downloads and verifies the changes, then restarts Minecraft and rejoins when needed. A separate MCM8 update may mean two restarts. A matching pack goes straight through.

Prism players can enable enhanced live installs from **Browse mods → Set up Java → Review download**.
Review the JetBrains source and SHA-512, then choose **Allow and continue**. MCM8 downloads
the pinned Java 21 build or reuses its managed installation, saves the running game and asks
Prism to reopen the instance. Later launches retain the runtime and flag. Standard Java 21
also supports joining servers, syncing packs, and loading installed mods at startup.

**Installed → Uninstall** shows the filename and affected mod IDs before you confirm.
Minecraft saves and closes, then MCM8 moves the verified JAR to a backup under
`modreloader/uninstalled/`. Prism reopens the instance. Back up worlds that use the mod's content
before playing them without it. To undo the uninstall, close Minecraft and move the JAR back to
`mods/`. MCM8 checks for required dependencies among loaded mods and protects server-managed JARs.

Dedicated NeoForge servers can publish a versioned client pack and host a
browser map with 2D and Angled views, landmarks, player locations with a persistent opt-out, and
private terrain history. Zoom in to see the character's armor and held items. Visible players' name tags stay readable through terrain. Install MCM8 on each client before
joining a managed server. [Dedicated server setup](docs/guides/dedicated-server.md)

**Only accept server packs from people you trust.** Minecraft mods run
executable code with the game's permissions. HTTPS authenticates the
configured web origin and checksums verify the advertised bytes. Review the
files and configs in the first-join prompt before approving them.

1. Put the MCM8 JAR in your NeoForge 1.21.1 instance's `mods` folder and remove any older Neo Live Switch or NoRestart JAR from that instance. They share the `modreloader` ID.
2. Open **Browse mods → Installed** from the title or pause menu and select a mod.
3. Click **Turn off** to pause eligible callbacks. The row shows **Off · session** when the switch succeeds. Click **Turn on** to resume. In a world, the same actions are available through `/modreloader switch off <mod-id>` and `/modreloader switch on <mod-id>`. The command also accepts `preview` and `status`.

The switch targets callbacks already registered on NeoForge's client game
event bus. It keeps their original dispatch priority, order, and cancellation
behavior. It requires a packaged, single-mod JAR with attributable client event listeners
and refuses known startup transforms, registry content, datapacks, bundled
libraries, native code, and mods that other loaded mods require. Static
inspection cannot account for work outside the event bus, including background
threads or new callbacks registered while paused. A restart clears the pause
state. Live JAR replacement and full unload require a restart.

### Download and install in game

Click the **Browse mods** icon at the top right of the title or pause menu.
In a world, press **H** to open MCM8. Change **Open dashboard** under **Options → Controls → Key Binds → MCM8**. The command `/modreloader menu` also opens it.

- **Browse** searches Modrinth and CurseForge as you type. **Review install** retries a locally staged mod from the title screen or a private singleplayer world. Shared-session files show **Staged for session** until the coordinated update.
- **Installed** lists mod IDs, versions, and live-switch state. **Turn off** checks eligibility in the background and explains any restriction. **Check updates** identifies the installed JAR by checksum on Modrinth and reports the latest matching release.
- **Players** shows the current Minecraft roster, latency, and host-visible rollout readiness. Guests can review pending offers here.
- **Activity** shows recent operations and the mods waiting for a restart. It also opens the local game log.

The installer downloads, checks, and stages files in the background. The review lists the files and explains which action applies to this session. Choose **Activate now**, **Reload resources**, **Save and reopen**, or **Restart now** when offered. **Later** keeps the files staged for the next launch. Open the dashboard to apply them sooner. A changed session or a failed live activation can require a fresh decision. Drop a mod JAR
onto the dashboard to queue it for review, or open
**Local JARs** for files already on disk. The commands below remain available.

For Create 6.0.10 and Xaero’s World Map 1.47.0, start the instance on
JetBrains Runtime 21 with `-XX:+AllowEnhancedClassRedefinition` before
installing the mod. In Prism, use **Edit instance → Settings → Java**, choose
the JBR installation, and add the flag to the instance’s Java arguments.
MCM8 can then reopen a private singleplayer save within the same process.
On a fresh install, Essential 1.5.3 for NeoForge initializes its loader the next time Minecraft starts. If that exact loader JAR already ran at startup, installing it again from the catalog keeps the current world open, including when the JAR was renamed locally. MCM8 also loads eligible NeoForge wrapper mods together with their bundled Java libraries. [Runtime setup](docs/guides/jbr.md)

- `/modreloader browse modrinth <search>` or `/modreloader browse curseforge <search>` shows matching projects in chat. Click **Install** to fill in the command, then submit it.
- `/modreloader install modrinth <slug-or-project-id>` installs a compatible release and its required catalog dependencies. The CurseForge command uses a numeric project ID and an authorized `CURSEFORGE_API_KEY` in Minecraft's environment. Projects whose authors disallow third-party downloads need to be downloaded through CurseForge.
- `/modreloader stage <provider> <project>` puts the verified files in `mods/` for the next launch while leaving the current game running.
- `/modreloader restart` opens the restart prompt when a catalog install is pending.

Live Mixin support is built in. On stock Java, supported private injected methods
can run in hidden helper classes when their target is already loaded. JetBrains
Runtime with enhanced class redefinition covers more changes to loaded classes.
The game log records the specific reason when a catalog install needs a restart.

The catalog can register supported language-provider libraries during play.
KotlinLangForge and Veinminer 2.14.1 were tested together on stock Java.
MCM8 can also adapt supported direct field reads from access transformers.
Other startup services and access changes may still require a restart.

The installer checks dependency batches before applying them and activates eligible
JARs in dependency order. When a live install
adds server data in single-player, it saves and reopens the world. Minecraft's
backup and experimental-world prompts still apply. Startup libraries such as
Essential load on the next client launch. Choose **Restart now** to relaunch
and reopen the local save or **Restart later** to keep playing. Use
**Restart pending** in the dashboard when ready. Launchers that block relaunch
require a manual restart. Install refuses to overwrite an existing mod build.

### Send an installed mod to a dedicated server

Connect as an operator with an MCM8 0.3.19 client and a compatible dedicated server. Open **H → Browse**, select a project, and click **Send to server** beside **Install**. The client downloads the selected release to a temporary file and verifies it before upload. The server verifies the bytes and stages the JAR in its upload inbox. A level-four administrator can use `/mcm8pack uploads` to review filenames and hashes, then `/mcm8pack accept-upload <sha256>` to add a selected file to the server's mods directory. See the [server guide](docs/guides/dedicated-server.md) for limits and client pack publication.

### Coordinate an Essential or LAN session

The host and players need the same MCM8 build. Choose **Install for
session** while hosting to restart automatically once everyone is ready.
Use **Stage for session** to leave the timing up to the host. Guests can
choose **Restart later** and keep playing while their files wait on disk. MCM8
downloads and verifies the same pinned releases for every player. For an automatic
restart, players restart first once everyone opts in. The host then restarts and
returns to the same save.
When Essential hosting is detected, MCM8 requests Essential's hosting
dialog after loading the save. Confirm sharing there, then friends can rejoin
through Essential. The **Players** tab shows readiness and opens pending offers or
the restart action once a plan is staged.

If the menu flow stalls, use `/modreloader sync share <provider> <project>`,
`/modreloader sync status`, or `/modreloader sync restart`. Clients whose
launchers block managed restart can still stage matching files. On CurseForge,
each client needs its own API access. Shared installs support new mods and their
dependencies. Existing builds still need to be replaced manually.

Build with JDK 21 using `gradlew.bat build` on Windows or `./gradlew build` on
other platforms. The JAR is in `build/libs`. This fork retains NoRestart's
GPL-3.0-only license and uses independently implemented switching code.

## Upstream NoRestart documentation

（仓库名 `Mod-Reloader`、modId `modreloader` 保持不变。）

让 Minecraft 模组在游戏运行时**加、删、换**，不必每换一个模组就重开一次游戏。

> 当前版本 **0.1.1**（GPL-3.0-only）。细节、已知问题与验证记录以 [docs/status.md](docs/status.md) 为准。

## 先看这里（玩家）

- **无 mixin、无 access transformer 的模组不需要额外环境**：把 jar 放进 `mods/` 或 `modreloader/inbox/`，在游戏里加载即可。
- **需要 JBR 的少数情况**（带 mixin 且要改已加载类的布局，或带 access transformer）：在游戏里点一次「准备热加载环境」，会自动下载 JBR、填好参数并重启。切换本身只需要重启一次，之后在这一局游戏里增删模组都不用再重启。（下次启动仍由启动器决定 JVM，需要时会再提示一次，还是点一下。）
- **不想用热加载也完全可以**：把 jar 放进 `mods/` 正常重启，和平时一样。热加载只是多一个选项，不强制。

## 支持范围

- 已经实测过的模组在 [白名单](docs/whitelist/README.md)，stock 与 JBR 分开记录，标了等级和已知 bug。
- **没测过的模组不代表不能热加载**，只是我们没验证过，稳定性不做保证；建议先在存档副本上试。
- 加载失败会自动回滚到操作前；涉及注册表/数据提交的操作，会在确认前说明「不可撤销」。
- 等级说明（嫔 / 妃 / 贵妃 / 皇后）见 [docs/glossary.md](docs/glossary.md)；皇后级（native / 性能核心）目前只能完整重启。
- 妃级（带 Mixin）使用 NeoForge 正在运行的处理器。

## 开发状态（摘要）

在 NeoForge 1.21.1 上开发与验证：嫔级、妃级、贵妃级 add-only 都有真实模组实测，皇后级只提示重启；
AT 在 stock JVM 是硬边界，JBR 下只覆盖成员级（类级 `public-f` 会被拒绝并提示重启）；
未验证项与已知问题全部写在 [status](docs/status.md) 和 [features/](docs/features/) 里，这里不重复。
开发或贡献者请先读 [AGENTS.md](AGENTS.md) → [docs/status.md](docs/status.md)；状态只写在 status.md。

## 目标（2026-11-14 锁定）

- **Minecraft 1.21.1**
- **分析器**：Fabric + NeoForge，但语料与校准锁 1.21.1
- **运行时首发**：**NeoForge 1.21.1**
- **首个 dogfood**：`Ex-Nihilo-Satellitium`（贵妃级内容模组）
- **理由**：作者自有项目就是 NeoForge 1.21.1；其开发整合包 9 个模组里 6 个是贵妃/皇后级；NeoForge 1.21.1 是 1.21.1 上最大的模组生态；NHMJ 只加不删，卸载/软重启仍是空白。

## Mixin 热加载

MCM8 直接使用 NeoForge 正在运行的 Mixin 处理器。标准 Java
可在已加载的目标类上应用部分 mixin。系统将支持的私有注入方法移入隐藏的
辅助类。需要进一步修改类结构的模组可能需要增强重定义或客户端重启。

## A0 已经跑通

在 NeoForge 1.21.1 dev client 中，不重启游戏热加载 `EasyLAN`（嫔级、无 mixin）：

```text
[ModReloader] resource packs selected after add: ... (new [mod/easylan])
[ModReloader] verify easylan: isLoaded=true, container=true, keyMappings 34 -> 34
[ModReloader] hot-added [easylan] (modules [easylan])
```

复现：

```bash
./gradlew build
./gradlew runClient -PautoAdd=/tmp/lanmods/EasyLAN-neoforge-1.21.1-v1.6a.jar
```

`runClient` 与 `runServer` 都会自动使用 JBR 21（`~/Library/Java/JavaVirtualMachines/jbr-21.jdk`）并开启
`-XX:+AllowEnhancedClassRedefinition`；启动日志会打印 `enhancedRedefinition=true`。

实现与限制见 [A0 文档](docs/features/a0-hot-add.md)。A0 只支持 **嫔级**（无 mixin、无注册表）；资源包已选中并重载；EasyLAN 的 GUI 按钮还需人工点一次（`/modreloader add` 已由 `-PverifyAddCommand` 验证）。

## A1.2 也跑通了（Mixin + 布局变更）

早期测试使用 JBR + MixinRuntime 热加 `lanserverproperties`（4 个 mixin，给 `ShareToLanScreen` 加字段/接口），然后进世界打开 Open to LAN：

```text
[ModReloader] mixin setup: redefined=[net.minecraft.core.UUIDUtil, net.minecraft.client.gui.components.AbstractWidget], eager=[net.minecraft.client.gui.screens.ShareToLanScreen, net.minecraft.server.players.PlayerList], deferred=[]
[ModReloader] resource packs selected after add: [... mod/lanserverproperties] (new [mod/lanserverproperties])
[LanCheck] ShareToLanScreen.getPort()=25565
[LanCheck] Button '在线模式: 启用' ...
[LanCheck] A1.2 LAN screen checks passed (port=25565)
[LanCheck] RESULT: PASS
```

复现：

```bash
./gradlew runClient \
  -PautoAdd=/tmp/lanmods/lanserverproperties-1.13.2-neoforge.jar \
  -PverifyLan=true
```

`-PverifyLan` 是 dev-only 自动检查：真实建世界、打开 LAN 屏、检查 `lsp_objects` / `getPort` / 端口输入框 / PlayerList mixin，截图到 [a1-lan-screen.png](docs/features/images/a1-lan-screen.png)，然后停客户端。

关键坑（详见 [A1 文档](docs/features/a1-mixin-hotadd.md)）：只 `prepare` 不 `postInitialise` 会丢接口合并；已 mixed 的类不能再次 transform；config 的 `JAVA_17` 会降低 Mixin 全局级别；mod resource pack 需要显式选中并 `reloadResourcePacks()`。

失败回滚验证：

```bash
./gradlew runClient \
  -PautoAdd=/tmp/lanmods/lanserverproperties-1.13.2-neoforge.jar \
  -PverifyRollback=true -PfailAfterModList=true
```

```text
[RollbackCheck] rollback state checks passed; retrying add
[RollbackCheck] retry result: hot-added [lanserverproperties] ...
[RollbackCheck] RESULT: PASS
```

`-PfailAfterPack=true` 也验证了资源包回滚。

世界内命令（新建世界后由 harness 执行 `/modreloader add`，不再需要人工）：

```bash
./gradlew runClient -PverifyAddCommand=/tmp/lanmods/EasyLAN-neoforge-1.21.1-v1.6a.jar
```

```text
[AddCmdCheck] dispatcher has /modreloader=true
[AddCmdCheck] /modreloader add /tmp/lanmods/EasyLAN-neoforge-1.21.1-v1.6a.jar returned 1
[AddCmdCheck] ModList easylan: isLoaded=true, container=true
[AddCmdCheck] RESULT: PASS
```

世界内 toast 路径（已经在世界里时把 jar 丢进 inbox，必须只 toast、不弹窗）：

```bash
./gradlew runClient \
  -PverifyAddCommand=/tmp/lanmods/EasyLAN-neoforge-1.21.1-v1.6a.jar \
  -PverifyAddCommandWatchJar=/tmp/lanmods/mcwifipnp-1.9.0-1.21-neoforge.jar
```

```text
[ModReloader] new mod(s) detected in world; toast only (run /modreloader gui to open)
[AddCmdCheck] detection toast queued/visible: 1
[AddCmdCheck] in-world detection: screen=null, promptOpened=false
[AddCmdCheck] in-world RESULT: PASS (toast only, no prompt)
```

断言的是 toast 队列本身（`ToastComponent.visible`/`queued` 里按标题匹配），不是只看日志。

限制：仅 dev client + JBR；构造后事件监听器无法注销、存档回读未验证，A1.2 仍不算契约完成；只验证了 `lanserverproperties`，不等于通用妃级支持。

## mods 文件夹监听与弹窗（初版）

游戏运行时轮询 `run/mods` 和 `run/modreloader/inbox`，稳定检测到新 jar 后：

- 主菜单自动弹出候选屏；世界中只 toast（不打断）。
- 预检嫔–皇后级、依赖、mixin/registry/native；皇后级只提示“需要重启”、Load 禁用；贵妃级可加载（带实验性警告）。
- 点击加载后调用现有 `HotAddEngine`；失败打开结构化失败屏（原因/建议/回滚/复制/日志）。
- 永不自动加载；忽略/失败记录在独立 `config/modreloader/watcher.json`。
- **主菜单 / 暂停菜单右上角有常驻的 logo 入口**（Minecraft 风格槽位图标：绿色 → / 棕色 ← 交换箭头 + 石头槽位，20×20 像素图；不是文字按钮，悬停显示名称，左下角有版本号所以不放那里）；被忽略的 jar 在「已忽略」视图里可以**恢复**，点过「稍后」的 jar 也仍留在待处理列表里（主动打开列表时不按「已见过」过滤）。
- GUI/按钮/toast/失败摘要支持 `en_us` / `zh_cn`。

```text
[ModReloader] new mod candidate watchcheck-EasyLAN-neoforge-1.21.1-v1.6a.jar: easylan 1.5 · pin
[WatchCheck] prompt opened ... (1 candidate(s))
[ModReloader] UI load succeeded: hot-added [easylan]
[WatchCheck] RESULT: PASS
```

复现：

```bash
./gradlew runClient \
  -PverifyWatch=true \
  -PwatchJar=/tmp/lanmods/EasyLAN-neoforge-1.21.1-v1.6a.jar
```

截图：[watch-prompt.png](docs/features/images/watch-prompt.png)、[watch-failure.png](docs/features/images/watch-failure.png)。详见 [计划与实测](docs/features/gui-mod-watcher.md)。

## 先做“只读”的那一半

热替换最危险的部分是“改字节码、动存档”。所以我们先从**只读分析器**开始：它不启动游戏、不改任何东西，只回答：

> 这个模组如果要在运行中关掉/更新/加上，最低需要付到什么代价？为什么？

```text
$ python3 tools/analyzer/run.py scan /path/to/mods

Scanned 7 jars
  loaders: fabric: 5  neoforge: 2
  tiers:   RESOURCE: 0  DATA: 0  PIN: 0  FEI: 3  GUIFEI: 1  HUANGHOU: 3  T?: 0
  no restart needed (RESOURCE-DATA-PIN-FEI): 3/7 (43%)
  restart needed (GUIFEI-HUANGHOU):         4/7 (57%)
  analysis failed:        0


MOD                        VERSION    LOADER   TIER     CONF  VERDICT
---------------------------------------------------------------------
appleskin                  3.0.6+mc1… fabric   FEI      0.59  hot-swap with caveats
jade                       15.10.6+n… neoforge FEI      0.75  hot-swap with caveats
jei                        19.70.0.4… fabric   FEI      0.65  hot-swap with caveats
sophisticatedbackpacks     3.26.21    neoforge GUIFEI   0.84  experimental add-only; restart for full effect
fabric-api                 0.116.18+… fabric   HUANGHOU 0.85  needs full restart
lithium                    0.15.4+mc… fabric   HUANGHOU 0.95  needs full restart
sodium                     0.8.13+mc… fabric   HUANGHOU 0.85  needs full restart
```

（`RESOURCE` / `DATA` 是原版能力，不算我们的等级；`PIN`/`FEI`/`GUIFEI`/`HUANGHOU` = 嫔/妃/贵妃/皇后。详见 [分析器文档](tools/analyzer/README.md)。

## 能力分级（嫔 / 妃 / 贵妃 / 皇后）

> T0/T1（资源 / 数据）是原版能力（`F3+T`、`/reload`），**不进入本项目的分级**；我们只处理「加/删/换模组」。

| 等级 | 变更 | 代价 | 现状 |
|---|---|---|---|
| **嫔**（PIN） | 代码，无 mixin / 无注册表 | 毫秒级 | **A0 已验证（EasyLAN）** |
| **妃**（FEI） | 代码 + Mixin，无注册表内容 | 0.5–2 秒 | **A1.2 主路径 + 失败回滚验证（lanserverproperties，JBR）；构造后 listener 不可注销** |
| **贵妃**（GUIFEI） | 注册表内容（方块/物品/维度） | 5–30 秒 | **实验性 add-only 热加已验证（服务端闭环 + 单人客户端资源/创造栏 + datapack 配方/战利品/标签/机器数据 + 多人连接后的 id 同步）；维度/生物群系等世界生成数据仍需重启；客户端不装 jar 的多人场景不支持** |
| **皇后**（HUANGHOU） | native / 性能核心 / 库模组 | 只能完整重启 | 拉黑或要求重启 |

## 文档

| 文档 | 内容 |
|---|---|
| [AGENTS.md](AGENTS.md) | 入口与契约：目标、命令、硬规则、记忆约定 |
| [项目状态](docs/status.md) | **唯一状态源**：目标、表尺、验证状态、下一步 |
| [设计](docs/design.md) | 分层模型、架构、不变量、技术约束、开放问题 |
| [术语表](docs/glossary.md) | Tn、软重启、sidecar、registry 等 |
| [使用场景](docs/use-cases.md) | 什么情况下无需重启最有价值；LAN 补丁场景实测 |
| [A0 热加验证](docs/features/a0-hot-add.md) | NeoForge 1.21.1 热加 EasyLAN：实现、证据、限制 |
| [A1 热加验证](docs/features/a1-mixin-hotadd.md) | 妃级/Mixin 热加：JBR vs sidecar、A1.0 probe、A1.1 spike、A1.2 全流水线、失败回滚 |
| [GUI / 文件夹监听](docs/features/gui-mod-watcher.md) | 检测新增 jar、预检 tier/依赖、toast/弹窗、失败原因分析（初版实测） |
| [贵妃级注册表热加](docs/features/t4-registry-hotadd.md) | 方块/物品 add-only 热加：unfreeze/RegisterEvent 重放/BlockState id、证据与限制 |
| [贵妃级 datapack 热加载](docs/features/t4-datapack-hotadd.md) | 注入 pack + 原版 `/reload`：配方/战利品/标签/机器数据、真实合成与掉落、边界 |
| [众星捧月玩法验收](docs/features/dogfood-gameplay.md) | 热加后真实交互（锤/筛/合成/创造栏）；抓到并修掉创造页签崩溃 |
| [热加兼容性矩阵](docs/features/hotadd-compatibility-matrix.md) | 9 个真实模组实测：stock JVM 上 AT 是硬边界、JiJ 已补、2 个干净通过 |
| [late AT](docs/features/late-at.md) | JBR-only 实验：改已加载类的 access/final；Jade/JEI/Controlling L1 通过 |
| [LAN Doctor 规格](docs/features/lan-doctor.md) | B 路线 fallback：状态 / offline / republish / 地址 |
| [决策记录](docs/decisions/README.md) | ADR-0001..0009：目标、分层、顺序、论文、双端、注册表与 datapack 适配 |
| [调研报告](docs/research-hot-mod-reload.md) | 启动流水线、JVM/Mixin/注册表约束、Hotwire 与 NHMJ 解剖 |
| [项目定位与路线图](docs/roadmap.md) | 长期路线与调研背景；短期以 status/ADR 为准 |
| [分析器 v0](tools/analyzer/README.md) | 用法、Tier 定义、信号提取、已知限制 |
| [测试流水线](docs/features/hotadd-test-pipeline.md) | 语料/前置闭包/L1 报告；小地图/鼠标手势的首批结果 |
| [JBR 使用指引](docs/guides/jbr.md) | 从下载到启动器配置、验证、常见错误的完整步骤 |
| [JBR 技术/路线](docs/features/jbr-support.md) | 决策树、失败文案、能力探针与产品路线 |
| [无焦点 L1](docs/features/no-focus.md) | dev-only JVM agent：客户端窗口不抢前台；风险与用法 |
| [自附加 PoC](experiments/self-attach-poc/README.md) | 进程内拿到 `Instrumentation`，验证「改方法体成功 / 加方法被拒」 |

## 仓库结构

```
src/main/java/dev/modreloader/   # NeoForge 1.21.1 热加载器（A0 / A1.2 / 贵妃级）
  hotadd/                        # 自附加 / module / mixin / ModList / 事件 / 资源包 / 注册表 / datapack
build.gradle, settings.gradle    # ModDevGradle 2.0.148 / NeoForge 21.1.265
tools/
  analyzer/                      # 只读分析器（Python 3.9+，无第三方依赖）
experiments/
  self-attach-poc/               # 自附加 + 类重定义最小验证（JDK 17+）
  server-fixture/                # 专用服夹具：命令+tick、payload
  t4-fixture/                    # 贵妃级夹具：方块 + BlockItem + 最小 datapack
```

## 已验证的事实

本机（macOS arm64，Temurin 17）实测：

- 不依赖 `-javaagent`、不依赖 `-Djdk.attach.allowAttachSelf`，可以在运行中的进程里拿到 `Instrumentation`；
- 方法体替换有效，单类耗时亚毫秒到几毫秒；
- 给已加载类**新增方法**会被 JVM 拒绝：`UnsupportedOperationException: ... attempted to add a method`。

复现：`cd experiments/self-attach-poc && ./build.sh`。

## 设计原则

1. **只读优先**：能静态回答的问题，不启动游戏；能 dry-run 的切换，不直接改。
2. **分层升级**：先试最便宜的 tier，失败再升级；贵妃/皇后级明确告知用户。
3. **可回滚**：任何写操作前备份；切换失败必须能回到原状。
4. **解释优先**：不只给结论，要给理由（哪个 mixin、哪个注册表、哪个 native）。
5. **开源可审计**：不做闭源 native hook；许可证 **GPL-3.0-only**（见 [LICENSE](LICENSE)）。

## 下一步

- **人工收尾**：游戏内 `/modreloader add` 手动验证；EasyLAN GUI/按键；
- **A1 产品化**：构造后 listener 回滚 / 存档回读；第二个妃级模组；
- **GUI 完善**：世界内 toast 实测、忽略/重试持久化、批量/依赖排序、i18n、自动化 GUI 检查；
- **分析器校准**：50 个 1.21.1 模组人工标注，输出准确率；
- **贵妃级软重启 PoC**：以 Ex Nihilo 为 dogfood。

> Fabric 的 yarn/intermediary 映射仍是分析器的兼容项，但不是首发阻塞。

## 参考

- Hotwire：<https://modrinth.com/mod/irenehotwire> ｜ <https://github.com/dearIrene/hotwire-public>
- NeoHotModInjector：<https://github.com/yiyuyan/NeoHotModInjector>
- JVMTI `RedefineClasses`：<https://docs.oracle.com/en/java/javase/21/docs/specs/jvmti.html>
- Fabric 热替换文档：<https://wiki.fabricmc.net/tutorial:hotswapping>
