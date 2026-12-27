# mHook Pro

基于 Xposed / LSPosed 的 Android 应用分析、脱壳与 Hook 辅助工具（Xposed / LSPosed 模块 + 独立 App 双用途）。

- 应用名 / 包名：**mhook Pro** / `xm.mhook.pro`（Java 包名 / namespace 仍为 `cn.mhook.mhook`）
- 当前版本：**3.2.2**（versionCode 57），minSdk 24 / targetSdk 34 / compileSdk 36
- 许可证：Apache License 2.0，见 [LICENSE](LICENSE)

> 本仓库为**开源整理版**：已剔除「云端服务」中的 **云脱壳、云脱修、压力测试** 三个功能，
> 并清除了线上服务器地址、域名、证书指纹、密钥与签名材料等敏感信息。详见下文
> [已移除的云端功能](#已移除的云端功能) 与 [开源版脱敏说明](#开源版脱敏说明)。

---

## 功能特性

| 分组 | 功能 | 说明 | 运行环境 |
|---|---|---|---|
| 账户 | **控制台** | 首页：账号与积分、最近产物（`Download/mhook_dump`）、状态与快捷入口、公告 | 免 root |
| 账户 | **分享论坛** | 内嵌 WebView 打开社区站点，使用工作台账号静默换取论坛 token 自动登录 | 免 root（需登录 + 联网） |
| 动态分析 | **内存分析** | 纯 Java 内存 dump 加固后的 dex（按 DexFile cookie 精确定位读取） | Xposed |
| 动态分析 | **eBPF 深度调试** | 内核态 uprobe 抓取已执行的 dex，并回填被抽取的方法 | root |
| 动态分析 | **沙箱分析** | 内置 BlackBox 虚拟沙箱，免重打包直接运行目标 APK 并自动 dump | 免 root |
| 动态分析 | **重打包分析** | NPatch 注入动态分析模块，安装运行即自动 dump | 免 root |
| 动态分析 | **签名强度检测** | 检测目标签名校验强度，并按模式重签（保留 / 替换 / 去校验） | 免 root |
| 动态分析 | **SoDump 内存脱壳** | root 直读进程内存，导出 SO 与 dex | root |
| Hook 与调试 | **自定义 Hook** | 添加、管理自定义 Hook 配置（返回值替换等），按包名生效 | Xposed |
| Hook 与调试 | **应用行为控制** | 分析并控制目标应用的操作行为（权限、文件、弹窗、跳转等） | Xposed |
| 修复与保护 | **MK 热修复** | 不改原包、无感知修复异常逻辑 | Xposed |
| 修复与保护 | **应用保护** | 多档位加固：混淆 / 抽取 / VMP / 反调试 / 自校验，支持自有签名 | 免 root |
| 工具 | **公众号转 Markdown** | 公众号文章转 Markdown，支持图床转存与 AI 改写 | 免 root |
| 工具 | **AI 逆向辅助** | 接入大模型分析应用并生成 Hook 配置；内置逆向技能库；MCP 工具后端；AI 自动改包 | 需配置 API Key |
| 工具 | **动态调试** | 托管 frida-server / 运行时调试 / 断点 / Native 调试 | 需 root / 环境 |
| 其他 | 账号与积分 / 会员、检查更新、用户协议、感谢项目、打赏支持 | 账号用于分享论坛与远端功能开关；更新读取本仓库 `update.json` 与 GitHub Releases | — |

附属模块：

- `fartmod`：FART 主动加载脱壳 Xposed 模块（独立 APK）
- `zfart`：Zygisk 模块（`build.ps1` 单独构建）
- `BlackBoxReborn`：沙箱内核（`Bcore` / `black-reflection` / `compiler`，随仓库分发）
- `native_*`：native 参考源码（不参与 Gradle 构建）

---

## 已移除的云端功能

以下 3 个「云端服务」功能已从本仓库**完整剔除**（入口、页面、布局/资源、接口调用、相关文案与开关 key）：

| 功能 | 开关 key | 已删除的页面 | 已删除的资源 | 已删除的接口调用 |
|---|---|---|---|---|
| **云脱壳** | `cloud_unpack` | `CloudUnpackPage.java` | `page_cloud_unpack.xml`、`item_cloud_task.xml` | 任务列表/详情/取消/重试/删除/下载、上传 `find/init/claim/chunk/finish/abort/active/abort-all`、本地续传记录与对账 |
| **云脱修** | `cloud_fix` | `CloudFixPage.java` | `page_cloud_fix.xml`（共用 `item_cloud_task.xml`） | 同上（含 `kind=fix` 分支） |
| **压力测试** | `stress` | `StressPage.java` | `page_stress.xml`、`dialog_stress_terms.xml`、`item_stress_task.xml`、`drawable/ic_stress.xml` | `/api/stress/config`、`/api/stress/authorize`、`/api/stress`、`/api/stress/{id}`、取消 |

同步清理的入口与引用：

- `FunctionCatalog`：移除「云端服务」分组及 3 个 `NavEntry`
- `HomePageBuilder`：移除 `PAGE_CLOUD_UNPACK`（28）、`PAGE_STRESS`（31）、`PAGE_CLOUD_FIX`（33）常量（编号保留不复用）
- `MainActivity`：移除 3 个页面的工厂分支、标题、深链 `page=cloud|fix` 以及启动时的上传对账
- `FeatureGate`：移除 3 个页面映射与 `CLOUD_KEYS` 中的 3 个 key（仅保留 `forum`）
- `CloudApi`：移除全部任务 / 上传 / 下载 / 压测接口与上传本地记录；仅保留账号、注册、会员、公告、远端功能开关、退出登录
- `CloudAccountPage` / `page_cloud_account.xml`：移除云脱壳、压测相关文案与登录后的上传对账

保留的云端相关能力（不属于上述 3 个功能）：账号登录/注册/积分/会员、公告、远端功能开关，以及**分享论坛**。

---

## 开源版脱敏说明

上传前已对全仓库做敏感信息扫描与清理：

| 项目 | 处理方式 |
|---|---|
| 线上后端域名 / 地址 | `CloudApi` 中移除异或存放的主机名常量，改为占位符 `BASE = "https://api.example.com"`；部署自己的后端后修改此处 |
| 论坛站点域名 | `ForumApi.BASE` / `ForumPage` 中移除真实域名，改为占位符 `https://forum.example.com`；站内链接判断与 Cookie 写入均从 `BASE` 推导 |
| 证书固定（SPKI pin） | 移除 `NetGuard` 中的真实证书公钥指纹；`verifyPin` 保留为空实现钩子，可自行补充 |
| Bugly 崩溃上报 | 移除硬编码 AppID、Bugly SDK 依赖（`crashreport-4.1.9.3.aar`）与初始化；保留本地崩溃日志 `Download/mhook_dump/crash_*.txt` |
| 应用签名证书 / 密码 | `app/build.gradle`、`fartmod/build.gradle` 不再包含 keystore 路径与密码；改为读取被忽略的 `keystore.properties`（模板见 `keystore.properties.example`） |
| 内置重签签名材料 | `app/src/main/assets/mhook_key.pk8`、`mhook_cert.der`、`mhook_cert2.der`、`mhook_sign.jks` 不随仓库分发（已加入 `.gitignore`）；过签 / 重签 / 应用保护相关功能需自行放入自己的签名材料 |
| 服务端接口契约与部署文档 | 未随仓库分发（`docs/` 仅保留脱敏后的功能与架构说明） |
| 构建 / 运行产物 | `build/`、`.gradle/`、`work/`、`downloads/`、`out/`、`local.properties`、`*.log`、APK 等全部排除 |

> 说明：包名 `xm.mhook.pro`、`content://xm.mhook.pro.mHookData` 等属于应用自身的 applicationId（Xposed / LSPosed 识别与配置通道需要），不是服务器地址。

**未随仓库分发的第三方运行资源**（体积较大或再分发许可不明确，已加入 `.gitignore`，需要时自行放入 `app/src/main/assets/`）：

- `dpatch/libpandora.so`、`dpatch/pandora_loader.dex`
- `killer-app.dex`、`killer-dex.jar`、`killer_libs/*.so`
- `mhook_key.pk8`、`mhook_cert.der`、`mhook_cert2.der`、`mhook_sign.jks`（签名材料）

缺失这些资源不影响编译；对应运行期功能（部分重签模式、IO 重定向等）会在使用时提示缺少资源。

---

## 目录结构

```text
.
├─ app/                         主 App（全部业务；namespace cn.mhook.mhook，applicationId xm.mhook.pro）
│  ├─ libs/                     本地 jar 依赖（dexlib2 / ARSCLib / apk-parser 等）
│  └─ src/main/
│     ├─ java/cn/mhook/         业务代码
│     │  ├─ activity/           MainActivity、AI、编辑器等独立 Activity
│     │  ├─ fragment/           主界面构建器、功能目录、控制台、内联页 page/*
│     │  ├─ cloud/              CloudApi（账号/会员/公告/开关）、ForumApi、NetGuard
│     │  ├─ mhook/xposed/       Xposed 入口 HookLoader、内存脱壳、加固识别、行为控制
│     │  ├─ npatch/             重打包 / 过签流水线（AxmlPatch、DexMerger、各 Injector）
│     │  ├─ analyze/            静态加固还原（360 / NIS / 自解压脚本）
│     │  ├─ protect/            自身加固引擎（vault / rasp / vmp / dpt）
│     │  ├─ sodump/             SoDump（root 直读进程内存导 SO / dex）
│     │  ├─ lidump/             native 内存扫描 / dump 桥接
│     │  ├─ ai/                 大模型客户端、Prompt、MCP、技能库
│     │  ├─ debug/              frida 托管、方法 Hook、断点、Native 调试
│     │  ├─ dump/ overlay/ rpgmv/ tools/ update/ widget/ skin/ ...
│     ├─ res/                   布局、drawable、values
│     ├─ assets/                运行期资源（fux、ebpf、srpatch、tbsig、protect、npatch、skills 等）
│     ├─ jniLibs/               预编译 native 库（lidump、mhookvault）
│     └─ python/                Chaquopy 内嵌 Python（zstd 解压）
├─ library/                     扇形悬浮菜单控件（SectorMenuButton）
├─ fartmod/                     FART 主动加载脱壳 Xposed 模块（独立 APK）
├─ BlackBoxReborn/              沙箱内核源码（Bcore / black-reflection / compiler，随仓库分发）
├─ zfart/                       Zygisk 模块源码（build.ps1 单独构建）
├─ native_dpt/ native_lidump/ native_mhook/ native_rasp/ native_vault/ native_vmp/
│                               native 参考源码（不参与 Gradle 构建）
├─ docs/                        功能与架构说明
├─ release/                     历史更新日志（不含 APK）
├─ tools/                       独立开发工具（ExtractHooks.java）
├─ gradle/                      Gradle Wrapper
├─ build.gradle settings.gradle gradle.properties gradlew gradlew.bat
├─ keystore.properties.example  签名配置模板（复制为 keystore.properties 使用）
├─ update.json                  更新元数据（App 检查更新读取）
├─ CHANGELOG.md LICENSE README.md
```

更详细的功能地图与架构说明见 [docs/功能介绍.md](docs/功能介绍.md)、[docs/架构与构建说明.md](docs/架构与构建说明.md)。

---

## 构建要求

| 组件 | 要求 |
|---|---|
| JDK | **17**（AGP 8.13.2 与 `:Bcore` 要求；JDK 21 会报 `Unsupported class file major version`） |
| Gradle | 8.14.5（使用仓库自带 `gradlew` 即可） |
| Android SDK | `compileSdk 36`、`platforms;android-36`、`build-tools;36.1.0`（`:library` 使用 `build-tools;35.0.0`） |
| NDK | `27.0.12077973` 仅在重新编译 `:Bcore` 的 C++ 时需要；当前 `Bcore/build.gradle` 使用 `src/main/jniLibs` 预编译的 `libblackbox.so`，无需 NDK |
| Python（Chaquopy） | 15.0.1，首次构建需联网从 `https://chaquo.com/pypi-13.1` 安装 `zstandard`；之后可加 `--offline` |
| 网络 | 首次构建需联网下载 Gradle 依赖；仓库已内置 `BlackBoxReborn` 源码，无需额外克隆 |

### 构建步骤

```powershell
# 1) 配置环境（按本机实际路径修改）
$env:JAVA_HOME   = 'C:\path\to\jdk-17'
$env:ANDROID_HOME = 'C:\path\to\Android\Sdk'

# 2) 可选：配置发布签名（不配置时 release 产物未签名）
Copy-Item keystore.properties.example keystore.properties
#    编辑 keystore.properties：storeFile / storePassword / keyAlias / keyPassword

# 3) 构建
.\gradlew.bat :app:assembleDebug          # debug 包，使用默认 debug 签名
.\gradlew.bat :app:assembleRelease        # release 包（配置了 keystore.properties 才签名）
```

- 产物：`app/build/outputs/apk/debug/app-debug.apk`、`app/build/outputs/apk/release/app-release-unsigned.apk`（或已签名 APK）
- `local.properties`（`sdk.dir=...`）由 Android Studio 或自行创建，已被 `.gitignore` 忽略
- 首次构建较慢（Chaquopy 下载 Python 包、AIDL 生成、Bcore 编译）；后续增量构建较快
- `fartmod` 可用 `.\gradlew.bat :fartmod:assembleDebug` 单独构建；`zfart` 见 `zfart/build.ps1` 顶部说明

### 使用自己的后端（可选）

开源版不内置线上服务器地址，账号 / 会员 / 公告 / 远端功能开关 / 分享论坛默认指向占位域名，无法直接联网使用：

1. `app/src/main/java/cn/mhook/cloud/CloudApi.java`：把 `BASE` 改成自己的后端地址（需实现 `/api/login`、`/api/me`、`/api/vip`、`/api/notice`、`/api/features` 等接口）；
2. `app/src/main/java/cn/mhook/cloud/ForumApi.java`：把 `BASE` 改成自己的 bbs-go 论坛地址；
3. 如需证书固定，在 `NetGuard.verifyPin()` 中补充自己的公钥指纹校验。

---

## 许可证与致谢

- 本项目遵循 **Apache License 2.0**，见 [LICENSE](LICENSE)。
- `BlackBoxReborn/` 为第三方开源项目（沙箱内核），其许可证与说明见 `BlackBoxReborn/LICENSE`、`BlackBoxReborn/README.md`。
- 其他开源依赖与致谢见应用内「设置 → 感谢项目」及 [docs/架构与构建说明.md](docs/架构与构建说明.md)。

## 免责声明

本工具仅用于**技术学习、安全研究与自有应用测试**。请勿用于破解他人商业软件、绕过付费、侵犯著作权等违法行为。使用本工具产生的一切后果由使用者自行承担。
