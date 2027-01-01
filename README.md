<p align="center">
  <img src="backend/src/main/resources/static/icon.png" width="96" height="96" alt="RenKei Logo" />
</p>

<h1 align="center">RenKei (連携)</h1>

<p align="center">
  将 Android 备机的短信与实时通话，通过自托管后端安全桥接到 iOS 主力机的轻量跨端转发方案。
</p>

---

## 核心特性

- **端到端加密短信转发**：Android 端通过 Android Keystore 非对称加密上报短信，后端使用 AES-256-GCM 加密后通过 Bark 推送至 iPhone；超过 2 KiB 的长短信自动签发一次性阅读链接（令牌仅存于 URL Fragment，服务端仅存 SHA-256 摘要）。
- **轻量实时双向语音通话转发（Netty QUIC/WebTransport + Opus，自动回退 WSS/PCM）**：无需 WebRTC / STUN / TURN。后端内置 Netty 4.2 双 ALPN QUIC 引擎（`h3` HTTP/3 WebTransport 面向 Safari 26.4+ / Chrome，`renkei-quic` 原生 QUIC 面向 Android Kwik），音频默认采用 **Opus 48 kHz（24 kbps VoIP，20 ms 帧）** 经由 RFC 9221/9297 不可靠 QUIC Datagram 传输以消除 TCP 队头阻塞；若 UDP 受限或旧版浏览器不支持 WebTransport / WebCodecs，自动无缝回退至 Ktor WSS 与 16 kHz PCM16。通过 Bark `call=1` + `timeSensitive` 推送直达 iOS Safari 接听页，支持接听、拒接、挂断、静音与 DTMF 拨号盘。
- **无外放纯软件通话直注（可选 KSU 模块）**：刷入本仓库 [ksu-module](ksu-module/README.md) 后解锁 `CAPTURE_AUDIO_OUTPUT` 与 `TELEPHONY_TX` 特权，直接采集 `VOICE_DOWNLINK` 并通过 `incall_music_uplink` 注入通话上行；未刷入模块时自动回退至免提声学回环模式。
- **Bark 短信 / 通话独立分组与图标**：短信与通话默认拆分为独立通知分组（`RenKei 短信` / `RenKei 通话`）并配有三枚同系列毛玻璃图标（`/assets/icon.png`、`/assets/icon-sms.png`、`/assets/icon-call.png`），同时支持环境变量自定义覆盖。
- **KernelSU Root 深度保活**：支持 Doze 白名单、AppOps、`oom_score_adj` 策略及 `/data/adb/service.d/renkei_keepalive.sh` 开机与被杀拉活看门狗，并在 App 内实时展示诊断心跳。
- **现代 Android 界面**：基于 [Miuix](https://github.com/compose-miuix-ui/miuix) 重构，支持 Edge-to-Edge 全面屏沉浸、Monet 动态取色、大标题折叠与 Android 13+ 自适应 / 单色主题图标。

---

## 整体架构

```text
┌───────────────────────────┐   HTTPS + QUIC/UDP (or WSS)   ┌───────────────────────────────┐
│   Android 宿主机 (备机)    │ ─────────────────────────────▶ │  RenKei Backend (Ktor + Netty) │
│  • 短信广播 & 来电识别角色  │ ◀───────────────────────────── │  • SQLite + Exposed            │
│  • Keystore 签名加密       │  Opus/PCM Datagram + JSON 控制 │  • Bark AES-256-GCM 推送       │
│  • MediaCodec Opus + Kwik │                               │  • Netty 4.2 QUIC/WebTransport │
│  • 通话音频直注 / 免提回环 │                               │  • /call & 长消息网页          │
│  • KernelSU Root 保活守护  │                               │  • /assets/icon*.png 托管      │
└───────────────────────────┘                               └───────────────┬───────────────┘
                                                                            │
                                                 Bark 加密推送 (短信/通话分流) │ HTTPS + WebTransport (or WSS)
                                                                            ▼
                                                            ┌───────────────────────────────┐
                                                            │      iOS 主力机 (iPhone)       │
                                                            │  • Bark 通知 (独立分组图标)     │
                                                            │  • Safari WebTransport + Opus │
                                                            └───────────────────────────────┘
```

---

## 仓库结构

| 目录 | 说明 | 技术栈 |
| :--- | :--- | :--- |
| [`android-app/`](android-app) | Android 宿主机应用（短信/来电监听、实时语音桥接、KSU Root 保活、Miuix UI） | Kotlin 2.5、Gradle 9.9、Jetpack Compose + Miuix 0.9、Navigation 3、Hilt、Room 3、DataStore、OkHttp 5、Kwik QUIC、MediaCodec Opus |
| [`backend/`](backend) | 自托管中继服务（设备注册、订阅关系、Bark 加密推送、Netty QUIC/WebTransport + WSS 语音中继与接听网页） | Kotlin 2.5、Ktor CIO、Netty 4.2 QUIC/HTTP3、WebSockets、Exposed + SQLite、Docker |
| [`ksu-module/`](ksu-module) | KernelSU `/system/priv-app` 特权模块模板与一键打包脚本 | KernelSU Module + `privapp-permissions` 白名单 |

---

## 快速开始

### 1. 部署后端

详见 [backend/README.md](backend/README.md)、[backend/compose.yaml](backend/compose.yaml) 与 [backend/.env.example](backend/.env.example)。支持 Gradle、Docker 或 Docker Compose 部署：

```bash
cd backend
cp .env.example .env
# 按需修改 .env 中的鉴权、Bark 与可选 QUIC 配置
docker compose up -d --build
```

生产环境配置要点：
- **HTTPS / WSS（必选）**：通过反向代理提供 HTTPS 与 `/call/ws/` WebSocket（`Upgrade` / `Connection`）转发，并将 `BARK_PUBLIC_BASE_URL` 指向公网 HTTPS 域名。
- **QUIC / WebTransport（可选，端侧免配置）**：在 `.env` 开启 `CALL_QUIC_ENABLED=true` 并设置 `CALL_QUIC_CERT_DIR`（`backend/compose.yaml` 已默认挂载该目录到 `/app/certs:ro`，支持 ACME 续期零重启热重载），将独立直连子域名（如 `wt.example.com`，Cloudflare 需为**灰云 DNS Only**）指向源站并放行 `8443/udp` 即可（详细步骤与目录挂载注意见 [backend/README.md](backend/README.md#启用-quic--webtransport-配置指南)）。

### 2. 构建与安装 Android 端

- 最低系统要求：**Android 13（API 33）+**（`compileSdk 37.1`、`targetSdk 36`）

```bash
# 运行单元测试与静态检查
./android-app/gradlew -p android-app testDebugUnitTest detekt

# 构建 Debug APK
./android-app/gradlew -p android-app assembleDebug

# 构建 Release 未签名 APK（带构建记录）
./android-app/gradlew -p android-app generateBuildRecord assembleRelease
```

安装后在应用内完成：
1. **设置页**：填写服务器地址与端口，使用后端 Basic 鉴权注册设备。
2. **权限页**：授予短信、通知、电话状态、麦克风、接听电话及**来电识别角色**；如使用 Root 保活，请在 KernelSU 管理器中为 RenKei 授予超级用户权限。
3. **主页**：开启「转发守护」「KSU Root 保活」与「来电语音转发（QUIC / WSS）」。

### 3. （可选）刷入 KernelSU 特权音频模块

如需在通话转发时**不开免提、纯软件直注通话音频**，请先签出 `android-app/app/release/app-release.apk`，然后打包模块并刷入：

```bash
bash ksu-module/build-ksu-module.sh
# 生成 ksu-module/renkei-privapp-ksu.zip
```

详细步骤及 KernelSU 3.x 元模块（`meta-overlayfs`）说明请参见 [ksu-module/README.md](ksu-module/README.md)。
