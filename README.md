# 流萤加速器（FireflyVPN）· Pro 优化版

<p align="center">
  <img src="./images/firefly.jpg" width="108" alt="FireflyVPN Logo">
</p>

<p align="center">
  基于 sing-box 的 Android VPN 客户端，专注于节点管理、智能分流、网络测试与稳定连接。
</p>

## 🔧 本仓库优化说明

本仓库基于上游 [Iskongkongyo/FireflyVPN](https://github.com/Iskongkongyo/FireflyVPN) 修改，针对“显示已连接但实际不可用、频繁超时、可用节点少、美国节点慢”等问题做了如下优化：

- **去除启动 10 秒广告**：`STARTUP_SPLASH_DURATION_SECONDS = 0`，启动后直接进入主界面。
- **内置实测可用备用节点**：通过多轮真实代理延迟测试（sing-box + Clash API，双测速地址）筛选，按用途分为「AI 专线」「日本专线」「亚洲优选」「欧美线路」「全部备用」五个内置分组，离线可用，不依赖原后端。
- **AI 专线**：额外用真实 HTTP 请求逐个节点检测 ChatGPT（`/backend-api/me` 返回 401 视为可达）、Gemini、Grok，三项全部通过才进入该分组；并且只保留 443/2053/2083 等 TLS 端口，减少“海外能连、国内连不上”的情况。
- **节点可远程热更新**：客户端刷新节点时优先拉取本仓库 `nodes/` 目录下的最新节点文件（GitHub Raw + 3 个 jsDelivr 镜像并发竞速），失败（或网络被墙）时自动回退到 APK 内置节点；远程文件为空或损坏时也回退内置节点，不会出现分组消失。
- **节点每日自动实测**：`.github/workflows/refresh-nodes.yml` 每天北京时间 20:00 从 8 个公开订阅源采集 1000+ 节点，用 sing-box 逐个实测（三轮、双测速地址），只保留连续可用且配置合法的节点，自动按地区分组并提交回仓库。
- **连接健康检查与自动故障切换**：VPN 建立后等待 6 秒待连接稳定再开始探测，每 8 秒检测一次；连续 3 次失败才判定异常，并将当前节点标记为不可用（冷却 3 分钟），自动切换到同分组内延迟最低的其他可用节点。自动切换限制为 15 秒内最多一次、5 分钟内最多 3 次，避免误判引发往返切换；重连异常会被捕获并提示，不会导致应用崩溃。
- **测速与自动择优更可靠**：URL 测试超时放宽到 5 秒并重试 2 次，测速地址改为国内可达性更好的 `http://www.gstatic.com/generate_204`；`urltest` 自动择优间隔由 10 分钟缩短为 3 分钟，且切换时主动断开旧连接。
- **刷新不再被失效后端拖死**：本地备用节点与在线目录并发加载并设置超时上限，原后端不可用时也能快速展示可用节点。
- **包名与版本**：`applicationId` 改为 `com.zhaofan128.fireflyvpn`，当前版本 `3.2.7 (34)`。
- **v3.2.2 额外修复**：移除全部 Cloudflare Worker 中继 VMess 节点（共享出口 IP 易触发 Google/YouTube 风控与访问受限）；探测客户端复用避免线程泄漏；健康检查异常、重连异常全部捕获并写入运行日志，同时记录未捕获崩溃堆栈便于排查。
- **v3.2.7 修复**：连接时只把当前选中节点交给核心启动（此前整组 40 个节点一起初始化，任一坏节点都会让核心 abort 导致点连接闪退）；启动前同步记录待启动节点，若核心崩溃，下次启动自动把该节点标记为 `CORE_CRASH` 并跳过；切换节点改为重启核心。
- **v3.2.6 修复**：连接/测速/解锁测试不再在启动前调用原生 `checkConfig`（个别节点会让核心直接 abort，表现为点连接闪退），不兼容节点由核心启动报错后自动剔除；同时保留连接全过程日志。
- **v3.2.5 修复**：批量 TCPing/URL Test 不再对每个节点调用原生 `checkConfig`（个别节点会让核心 abort，表现为点测试直接闪退），改为纯 Java 结构校验；测试全流程增加运行日志分阶段记录，便于定位。
- **本轮稳定性修复**：
  - 在线目录请求失败时不再把内置分组当作“已下线”清理，避免后端临时不可用导致节点成批消失；
  - 连通性探测接受 2xx/3xx（部分代理对 `generate_204` 返回 200），避免把可用节点误判为故障而反复切换；
  - TCPing 遇到端口 RST 不再判定为可用，死节点不会再显示正常并参与自动择优；
  - 兼容带 `#备注` 的 VMess 链接，导入订阅不再因备注导致整条节点解析失败。

> [!WARNING]
> 公共免费节点由第三方提供且多人共享出口 IP，存在隐私与账号风控风险。**请勿在连接公共节点时登录 Google/YouTube、银行、支付、社交主号等重要账号**。如遇账号访问受限提示，请立即断开 VPN，使用正常网络检查账号安全设置；本项目的内置节点仅用于临时、匿名访问。

> [!NOTE]
> 免费公共节点天然存在时效性。仓库内节点为最近一次实测存活结果（AI 专线 40、日本 2、亚洲 13、欧美 30、全部备用 50，均为 443/TLS 端口，已剔除 Cloudflare 中继节点），并由 GitHub Actions 每天自动重新采集实测后覆盖 `nodes/*.txt`。也可手动运行 `tools/` 下的脚本更新：`python3 tools/parse_nodes.py` → `NODES_FILE=tools/nodes_raw.json OUT_FILE=tools/results_working.json python3 tools/test_subset.py` → `python3 tools/build_public_nodes.py tools/results_working.json --install`。AI 解锁复测：`NODES_FILE=tools/ai_candidates.txt OUT_FILE=tools/ai_results.json python3 tools/test_ai_unlock.py` → `python3 tools/build_from_ai_results.py tools/ai_results.json --install`。客户端刷新节点即可获取最新列表（需保持仓库名为 `FireflyVPN-Pro` 且默认分支为 `main`）。

<p align="center">
  <img src="https://img.shields.io/badge/Android-7.0%2B-3DDC84" alt="Android 7.0+">
  <img src="https://img.shields.io/badge/Kotlin-1.9.21-7F52FF" alt="Kotlin">
  <img src="https://img.shields.io/badge/UI-Jetpack%20Compose-4285F4" alt="Jetpack Compose">
  <img src="https://img.shields.io/badge/Core-sing--box-28A745" alt="sing-box">
  <img src="https://img.shields.io/badge/License-GPLv3-orange" alt="GPLv3">
</p>

<p align="center">
  <a href="#preview">界面预览</a> ·
  <a href="#features">主要功能</a> ·
  <a href="#quick-start">快速开始</a> ·
  <a href="#client-config">客户端配置</a> ·
  <a href="#backend">后端与 Crypto V2</a> ·
  <a href="#security">安全与隐私</a> ·
  <a href="#structure">项目结构</a> ·
  <a href="#docs">相关文档</a>
</p>

> [!IMPORTANT]
> 本项目为非营利开源作品，与米哈游（HoYoverse）无关。使用项目时请遵守所在地法律法规。

<a id="preview"></a>
## 🖼️ 界面预览

<p align="center">
  <img src="./images/1.jpg" width="23%" alt="主界面">
  <img src="./images/2.jpg" width="23%" alt="节点列表">
  <img src="./images/3.jpg" width="23%" alt="工具界面">
  <img src="./images/4.jpg" width="23%" alt="设置界面">
</p>

<a id="features"></a>

## ✨ 主要功能

- 支持 VLESS、VMess、Trojan、Hysteria2、AnyTLS、TUIC、Naive、WireGuard、Shadowsocks、SOCKS4/5 与 HTTP(S)。
- 支持全局代理和智能分流，并提供中国域名/IP、广告拦截及 QUIC 规则管理。
- 提供订阅分组、内置线路、收藏、剪贴板导入、二维码导入、去重和核心配置校验。
- 支持 TCPing、URL Test、上下行测速、流媒体解锁检测、出口 IP 查询和自动择优。
- 支持分应用代理、IPv6、局域网绕过、局域网 HTTP/SOCKS5 代理及多种 TUN 实现。
- VPN 出口异常时可自动复核、刷新节点并按地址与名称匹配原节点重连。
- Hysteria2 上下行带宽可手动设置，也可通过直连测速生成自适应建议。
- 提供运行日志、远程公告、应用内更新、深色模式和 VPN 实时流量通知。

<a id="tech-stack"></a>
## 🧰 技术栈

| 模块 | 实现 |
| --- | --- |
| 客户端 | Kotlin、Jetpack Compose、MVVM、Coroutines |
| VPN 核心 | sing-box / libbox |
| 网络 | OkHttp、Retrofit、Gson |
| 数据 | Room + SQLCipher、DataStore |
| 扫码 | CameraX、ML Kit |
| 后端 | Cloudflare Workers、TypeScript、Hono、D1、KV |
| 安全下发 | P-256 ECDH、HKDF-SHA256、AES-256-GCM |

当前构建目标为 Android 7.0（API 24）及以上，compile/target SDK 为 35，仅输出 arm64-v8a 和 armeabi-v7a。

<a id="quick-start"></a>
## 🚀 快速开始

### 环境

- Android Studio 2024.1.1 或更新版本
- JDK 17
- Android SDK 35
- NDK 25.1.8937393
- CMake 3.22.1
- libbox.aar

### 构建

~~~bash
git clone https://github.com/OWNER/REPOSITORY.git FireflyVPN
cd FireflyVPN
~~~

将与你的 sing-box 版本及目标 ABI 匹配的 libbox.aar 放入：

~~~text
app/libs/libbox.aar
~~~

Debug 构建使用 Android 默认调试签名。

~~~bash
# Linux / macOS
./gradlew assembleDebug

# Windows
.\gradlew.bat assembleDebug
~~~

APK 输出位于 app/build/outputs/apk/。如需为 Release 构建签名，请在本机创建项目根目录的 `keystore.properties`，并把签名库存放在仓库外：

~~~properties
storeFile=/path/to/your-release-key.jks
storePassword=your-store-password
keyAlias=your-key-alias
keyPassword=your-key-password
~~~

Gradle 会读取签名证书并将 SHA-256 写入 Release 构建，启动时由 Native 层校验。没有签名配置时，Gradle 输出未签名的 APK；使用外部工具签名时，可在构建前用 `FIREFLY_RELEASE_CERT_SHA256` 指定签名证书的 64 位十六进制 SHA-256。

~~~bash
./gradlew assembleRelease
~~~

<a id="client-config"></a>
## ⚙️ 客户端配置

常用修改入口：

| 内容 | 文件 |
| --- | --- |
| 后端 API 地址 | 构建环境变量 `FIREFLY_API_BASE_URL` |
| Android 应用 ID | 构建环境变量 `FIREFLY_APPLICATION_ID` |
| 启动画面、网络测试地址 | app/src/main/java/org/example/fireflyvpn/AppConfig.kt |
| 版本号、目标 SDK、ABI | app/build.gradle.kts |
| 主题颜色与排版 | app/src/main/java/org/example/fireflyvpn/ui/theme/ |
| 规则定义与下载源 | app/src/main/java/org/example/fireflyvpn/rules/data/RuleRegistry.kt |
| 用户设置与默认值 | app/src/main/java/org/example/fireflyvpn/data/repository/SettingsRepository.kt |

客户端默认使用保留域名 `https://api.example.invalid`。构建前把 `FIREFLY_API_BASE_URL` 设为自建后端的 HTTPS 源地址，客户端会据此派生 bootstrap、订阅目录和用量上报路径。默认应用 ID 为 `org.example.fireflyvpn`。

<a id="backend"></a>
## 🔐 后端与 Crypto V2

后端位于 [backend](./backend/)，客户端使用纯匿名设备身份，不提供邮箱或密码登录。

核心流程：

1. 从 GET /api/v2/bootstrap 获取公告、更新、公开设置及加密协议版本。
2. 首次安装生成设备 ID 与 P-256 密钥对，并通过 POST /api/v2/devices/enroll 注册。
3. 携带 Device Token 获取 /api/v2/subscriptions 安全目录。
4. 使用一次性 Challenge 获取 Crypto V2 加密正文，在本机完成解密与完整性校验。
5. VPN 会话结束后幂等上报流量；失败报告保留在本地，后续自动重试。

客户端只接受 P256-HKDF-SHA256-A256GCM，不会降级到旧版订阅加密。设备凭据和安全订阅请求均限制在配置的 Worker 同源地址。

后端开发、部署和完整接口说明：

- [Node.js 后端部署说明](./backend/nodejs/DEPLOY_NODE.md)
- [Cloudflare Worker 后端部署说明](./backend/worker/README.md)
- [API 契约](./backend/nodejs/API.md)

<a id="security"></a>
## 🛡️ 安全与隐私

- 设备私钥由 Android Keystore 保护，服务端只保存设备公钥和 Token 哈希。
- 本地节点数据库使用 SQLCipher 加密。
- 订阅正文采用每设备 Crypto V2 加密，并校验 Challenge、AAD、订阅 ID 和有效期。
- 规则更新先校验再原子替换，失败时保留当前可用版本。
- VPN 启动及节点导入前通过 sing-box 检查配置。
- 应用日志会脱敏，不记录完整节点链接、密码、Token、密钥或生成后的 sing-box 配置。
- StringFog、Native 签名校验和代码压缩只能提高篡改成本，不能代替服务端鉴权。

请勿提交签名文件、keystore.properties、Cloudflare Secret、.dev.vars 或其他生产凭据。

<a id="structure"></a>
## 🗂️ 项目结构

~~~text
├── app/                         Android 客户端
│   └── src/main/
│       ├── java/org/example/fireflyvpn/
│       │   ├── data/            数据模型、数据库与设置
│       │   ├── network/         API、订阅、测速与诊断
│       │   ├── rules/           规则管理
│       │   ├── service/         VPN 与 libbox 生命周期
│       │   ├── ui/              Compose 页面与组件
│       │   └── util/            配置生成、加密及通用工具
│       ├── assets/rule-sets/    内置 SRS 规则
│       ├── cpp/                 Native 签名校验
│       └── jniLibs/             UnlockTests 原生库
├── backend/nodejs/              Node.js / SQLite 后端
├── backend/worker/              Cloudflare Workers 后端
└── images/                      README 图片
~~~

<a id="testing"></a>
## 🧪 测试

~~~bash
# Android 单元测试与构建
./gradlew testDebugUnitTest
./gradlew assembleDebug

# 在 backend/nodejs 或 backend/worker 目录运行
npm ci
npm run typecheck
npm test
~~~

涉及 VPN、TUN、Android Keystore、二维码或 Native 库的功能，还应在真机上验证。

<a id="docs"></a>
## 📚 相关文档

| 文档 | 用途 |
| --- | --- |
| [Node.js API](./backend/nodejs/API.md) | Node.js 版 /api/v2 接口契约 |
| [Worker API](./backend/worker/API.md) | Worker 版 /api/v2 接口契约 |

<a id="license"></a>
## 📜 开源协议

本项目基于 [GNU General Public License v3.0](./LICENSE) 开源。第三方组件遵循各自许可证：

- [SagerNet/sing-box](https://github.com/SagerNet/sing-box)
- [UnlockTests](https://github.com/oneclickvirt/UnlockTests)
- [Jetpack Compose](https://developer.android.com/jetpack/compose)

<a id="thanks"></a>
## 💖 致谢

感谢以下开源项目与社区为 FireflyVPN 提供的重要基础与灵感：

- [sing-box](https://github.com/SagerNet/sing-box) —— 提供强大、现代的代理核心能力。
- [UnlockTests](https://github.com/oneclickvirt/UnlockTests) —— 提供流媒体与网络解锁检测能力。
- [Jetpack Compose](https://developer.android.com/jetpack/compose) 与 Android / Kotlin 开源生态 —— 为客户端界面与开发体验提供支持。
- 感谢所有提交 Issue、反馈建议、参与测试和贡献代码的用户与开发者。

> 每一份反馈与贡献，都在让 FireflyVPN 变得更好。✨

