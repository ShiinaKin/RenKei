# RenKei Backend

RenKei 的自托管后端服务（基于 Ktor CIO + Netty 4.2 QUIC/HTTP3 + Exposed + SQLite + WebSockets），负责设备注册与公钥管理、订阅关系维护、端到端加密 Bark 通知推送（短信与通话按分组/图标独立分流），以及支持 **QUIC / WebTransport + Opus**（并自动兼容回退至 WSS / PCM16）的实时双向语音通话中继与 Safari 接听网页。

## 构建与运行

默认使用 SQLite。首次启动时会自动创建数据目录、`data/renkei.db` 及全部数据表；如需自定义路径或数据库，请配置 `DATABASE_URL`。

| 命令 | 说明 |
| :--- | :--- |
| `./gradlew test` | 运行全部单元测试 |
| `./gradlew build` | 编译、测试并构建发布产物（含 Fat JAR） |
| `./gradlew run` | 本地启动服务（默认监听 `8080`） |

### Docker

构建镜像并挂载持久化卷运行：

```shell
docker build -t renkei-backend .

docker run --rm \
  --name renkei-backend \
  -p 8080:8080 \
  -p 8443:8443/udp \
  --env-file .env \
  -e DATABASE_URL=jdbc:sqlite:/app/data/renkei.db \
  -e JAVA_OPTS="-Xms128m -Xmx512m" \
  -v renkei-data:/app/data \
  -v /path/to/certs:/app/certs:ro \
  renkei-backend
```

Dockerfile 使用 `eclipse-temurin:25-jdk` 编译 Fat JAR（已内置 `linux-x86_64`、`linux-aarch_64` 与 `osx-aarch_64` 的 Netty Quiche 原生库），并在 `eclipse-temurin:25-jre` 中运行；敏感配置均在运行时通过环境变量注入，`.env` 已排除在构建上下文之外。

也可使用 Docker Compose（[`compose.yaml`](compose.yaml) 要求填写 BASIC_AUTH_USERNAME、BASIC_AUTH_PASSWORD 和 JWT_SECRET，会自动读取同目录 `.env`）：

```shell
cp .env.example .env
# 编辑 .env，填入独立的注册账号、密码和 JWT 密钥，再按需配置 Bark 和 QUIC
docker compose up -d --build
docker compose logs -f backend
docker compose down
```

---

## Bark 加密消息推送

当 Android 宿主机调用 `POST /message/send` 上报消息后，后端按订阅关系查找已绑定 Bark 的 iOS 设备并推送：

```text
Android 宿主机 -> POST /message/send -> 订阅关系查询
              -> iOS 订阅端 -> Bark Server -> iPhone Bark App
```

- **端到端加密**：推送内容（含 `title`、`body`、`group`、`icon`、`url` 等字段）先序列化为 JSON，再使用 **AES-256-GCM**（每次推送生成全新 12 字符随机 IV）加密为 `ciphertext`，Bark 服务端与 APNs 无法读取明文。
- **长消息一次性阅读页**：UTF-8 编码超过 2 KiB 的消息自动下发短预览 + 一次性阅读链接（`/notification-message#<token>`）。256-bit 令牌仅放在 URL Fragment 中不随页面请求上报，服务端仅保存其 SHA-256 摘要，默认 10 分钟后过期，首次兑换即失效。
- **消息去重与重试**。后端按发布设备和 `eventId` 去重，在同一事务中保存消息和每台订阅设备的投递任务。对网络错误、`429` 和 `5xx` 按设备退避重试，正常情况下含首次投递最多尝试 6 次。进程退出后，未完成任务可在租约到期后恢复。租约至少 120 秒，并比 Bark 请求超时长至少 30 秒。
- **来电补发**。建议先升级后端，再升级 Android。新版 Android 在真实来电请求中通过 `X-RenKei-Event-Id` 传递与普通提醒相同的事件 ID。后端把来电号码作为消息标题保存，按设备报告即时接受数 `notifiedSubscribers` 和等待补发数 `queuedSubscribers`。补发仅发送普通来电提醒，不保存或重发接听链接。没有该请求头的旧版客户端和测试会话沿用即时推送。
- **重复投递的边界**。后端收到 Bark 成功响应后会优先重试数据库写回。每个投递任务在重试时复用同一 `Idempotency-Key`。如果进程在 Bark 接受请求后、写回前突然退出，且上游不按该键去重，仍可能收到重复提醒。

### 短信与通话独立分组及图标

后端内置三枚同系列 256×256 PNG 图标并公开托管（`Cache-Control: public, max-age=604800`），按消息类型自动分流：

| 推送类别 | 触发来源 | 默认 Group | 默认 Icon 路径 |
| :--- | :--- | :--- | :--- |
| **短信（`SMS` / 旧版无 `category`）** | `POST /message/send` | `${BARK_GROUP} 短信`（默认 `RenKei 短信`） | `${BARK_PUBLIC_BASE_URL}/assets/icon-sms.png` |
| **通话（`CALL` / 实时语音来电）** | `POST /call/sessions` 或 `category=CALL` | `${BARK_GROUP} 通话`（默认 `RenKei 通话`） | `${BARK_PUBLIC_BASE_URL}/assets/icon-call.png` |
| **通用 / 模拟测试（`TEST`）** | `category=TEST` | `${BARK_GROUP}`（默认 `RenKei`） | `${BARK_PUBLIC_BASE_URL}/assets/icon.png` |

### 环境变量配置

#### 基础鉴权与数据库

| 变量 | 说明 | 默认值 |
| :--- | :--- | :--- |
| `DATABASE_DRIVER` | JDBC 驱动类 | `org.sqlite.JDBC` |
| `DATABASE_URL` | 数据库连接串 | `jdbc:sqlite:data/renkei.db` |
| `DATABASE_USERNAME` / `DATABASE_PASSWORD` | 数据库凭证 | 空 |
| `BASIC_AUTH_USERNAME` / `BASIC_AUTH_PASSWORD` | 设备注册/注销用 Basic 鉴权 | 必填 |
| `JWT_SECRET` / `JWT_ISSUER` / `JWT_AUDIENCE` / `JWT_REALM` | 设备 JWT 签发与校验参数 | 必填 |

#### Bark 推送配置

| 变量 | 说明 | 默认值 |
| :--- | :--- | :--- |
| `BARK_ENABLED` | 设为 `true` 启用 Bark 推送 | `false` |
| `BARK_BASE_URL` | Bark 服务地址（生产必须 HTTPS） | `https://api.day.app` |
| `BARK_PUBLIC_BASE_URL` | 本后端公网 HTTPS Origin（用于长消息页、通话页与内置图标 URL） | 启用时必填 |
| `BARK_TITLE` | 默认通知标题 | `RenKei` |
| `BARK_GROUP` | 默认/测试通知分组，同时作为短信/通话分组前缀 | `RenKei` |
| `BARK_SMS_GROUP` | 短信通知专属分组 | `${BARK_GROUP} 短信` |
| `BARK_CALL_GROUP` | 通话/来电通知专属分组 | `${BARK_GROUP} 通话` |
| `BARK_ICON` | 默认推送图标 HTTPS URL；设为 `none`/`off`/`disabled` 关闭自定义图标 | `${BARK_PUBLIC_BASE_URL}/assets/icon.png` |
| `BARK_SMS_ICON` | 短信专属图标 HTTPS URL（同样支持 `none` 关闭） | 未改 `BARK_ICON` 时为 `/assets/icon-sms.png`，否则继承 `BARK_ICON` |
| `BARK_CALL_ICON` | 通话专属图标 HTTPS URL（同样支持 `none` 关闭） | 未改 `BARK_ICON` 时为 `/assets/icon-call.png`，否则继承 `BARK_ICON` |
| `BARK_ENCRYPTION_KEY` | 32 位可见 ASCII 字符，需与 Bark App 内配置一致 | 启用时必填 |
| `BARK_TIMEOUT_MILLIS` | Bark 单次请求超时（毫秒） | `10000` |
| `BARK_MESSAGE_LINK_TTL_SECONDS` | 长消息一次性阅读链接有效期（秒） | `600` |

#### 实时语音通话转发配置

| 变量 | 说明 | 默认值 |
| :--- | :--- | :--- |
| `CALL_RINGING_TTL_SECONDS` | 响铃未接听会话自动过期时间（秒） | `120` |
| `CALL_ACTIVE_TTL_SECONDS` | 接通中会话最大存活时间（秒） | `7200` |
| `CALL_QUIC_ENABLED` | 设为 `true` 启用内置 Netty 4.2 QUIC / WebTransport 服务器 | `false` |
| `CALL_QUIC_HOST` | QUIC UDP 监听地址 | `0.0.0.0` |
| `CALL_QUIC_PORT` | QUIC UDP 监听端口 | `8443` |
| `CALL_QUIC_PUBLIC_URL` | 公网可直连的 HTTPS Origin（如 `https://wt.example.com:8443`）；若启用 Cloudflare 必须为灰云 DNS Only | 启用 QUIC 时必填 |
| `CALL_QUIC_CERT_PATH` | PEM 格式 TLS 证书链路径（含中间证书，需覆盖 `CALL_QUIC_PUBLIC_URL` 域名） | 启用 QUIC 时必填 |
| `CALL_QUIC_KEY_PATH` | PEM 格式无密码 TLS 私钥路径（支持 PKCS#8、SEC1 EC 与 PKCS#1 RSA） | 启用 QUIC 时必填 |
| `CALL_QUIC_CERT_RELOAD_SECONDS` | ACME 证书自动热重载检测间隔（秒），`0` 为关闭 | `60` |

生成 32 字符 Bark 加密密钥：

```shell
openssl rand -base64 24
```

在 iPhone 的 Bark App 中打开 **推送加密**，选择 `AES256`、`GCM`、`noPadding`，填入相同的 32 字符密钥，IV 填任意 12 位占位字符即可（RenKei 每次推送都会下发新的随机 IV）。

---

## 实时双向语音通话转发（Netty QUIC/WebTransport + Opus，自动回退 WSS/PCM）

后端提供零 WebRTC / TURN 依赖的轻量双向语音中继，并支持同一通话内 **QUIC ↔ WebTransport**、**QUIC ↔ WSS**、**WSS ↔ WSS** 混合互联：

1. Android 来电触发 `POST /call/sessions`（JWT 鉴权），后端创建会话（返回 `codec` 与可选 `quicUrl`）并通过 Bark 推送 `call=1`、`level=timeSensitive`、使用 `BARK_CALL_GROUP` 和 `BARK_CALL_ICON` 的来电通知，链接指向 `/call#<webToken>`。
2. Android 优先通过 **Kwik 原生 QUIC（ALPN `renkei-quic`）** 直连 `quicUrl`（双向流发送换行 JSON JWT 鉴权与控制信令，RFC 9221 Datagram 承载音频包）；若 UDP 受阻或未启用 QUIC，自动回退至 `WSS /call/ws/android/{sessionId}`。
3. iPhone 点击通知在 Safari 打开 `/call`（若启用 QUIC，响应 CSP `connect-src` 自动放行 `CALL_QUIC_PUBLIC_URL` Origin），前端调用 `POST /call/redeem` 兑换临时 `wsToken` 与可选 `wtUrl`，优先建立 **HTTP/3 WebTransport（ALPN `h3`，Extended CONNECT `/call/wt/web/{sessionId}`）**，3.5 秒内未就绪或旧版浏览器不支持时自动回退至 `WSS /call/ws/web/{sessionId}`。
4. 音频统一采用 6 字节帧头 `[codecTag(0x01=Opus | 0x02=PCM16), flags(0), uint32 seq BE, payload]`：优先协商 **Opus（48 kHz 单声道 24 kbps VoIP，20 ms 帧）**，浏览器或设备不支持时自动回退 16 kHz Int16LE PCM，并基于无符号序号窗口丢弃乱序/过时 UDP 包。

### 多设备接听和转接

同一通来电会向每台已订阅的 iOS 设备推送独立的接听链接。链接代表该订阅设备，请勿转发。网页打开时只加入等待队列，不会挤掉已打开的页面。多个页面同时接听时，后端以收到的第一条有效接听请求为准。浏览器先取得麦克风权限，再发出请求。

- **接听**。只有接听方可以收发音频、发送拨号按键或挂断。其他页面会释放麦克风并显示“已在其他设备接听”。已送达的 Bark 通知仍可能留在通知中心，点开时会查询当前状态。
- **拨号按键**。请同步更新 Android 和后端。网页最多暂存 8 个按键，逐个等待 Android 回执。省略号表示仍在等待，已显示的数字表示手机已执行发送操作，运营商或语音菜单是否识别仍需听取实际反馈。超出队列容量的输入会被拒绝。失败或 3 秒内没有回执时会取消后续按键，避免重复发送。断线或转接会清除原接听方的待发按键。
- **忽略**。关闭该订阅设备正在等待的页面，其他设备继续响铃。手机连入后，另有“拒接来电（所有设备）”按钮，确认后会请求 Android 挂断这通来电。
- **重连**。接听网页断网后会关闭麦克风。保留原页面，15 秒内点击“重新连接”，网页会通过 WebSocket 恢复原会话。刷新或重新打开通知无法恢复接听权限。超时仅结束语音桥接，蜂窝电话可能仍在通话，请检查手机。
- **转接**。两台设备须在 RenKei 中分别注册为独立的 iOS 设备，并订阅同一部 Android 手机。同一订阅的链接即使在另一台设备上打开，也不能接手自己的通话。通话中点击“转接到其他设备”，30 秒内在另一台订阅设备打开本次来电的原始 Bark 通知，点击“接手通话”。转接期间，持有其他有效来电链接的设备均可申请接手。接手设备需要支持当前音频编码。接手成功后原设备退出，取消、超时或接手失败时原设备继续通话。普通补发提醒没有接听链接。

在后端目录执行 `./gradlew test` 可运行会话、WebSocket 和 QUIC 测试。执行 `node --test src/test/js/call-web-page.test.cjs` 可运行接听网页的模拟测试。

### 启用 QUIC / WebTransport 配置指南

**Android 端与 Safari 端无需任何额外配置**；服务端开启后会自动在信令响应中下发 `quicUrl` / `wtUrl`，两端优先走 QUIC/WebTransport，连不上或旧版浏览器不支持时自动回退 WSS。

服务端按以下 4 步启用：

1. **DNS 直连子域名（不可套代理）**：添加一条指向源站 IP 的 A/AAAA 记录（例如 `wt.example.com`）。若使用 Cloudflare，该记录必须设为**灰云（DNS Only）**（原主域名可继续走橙云 + Nginx 负责 HTTPS 页面与 WSS 回退，Nginx 无需改动）。
2. **准备公网受信任 TLS 证书与私钥**：
   - `CALL_QUIC_CERT_PATH` 需为包含中间证书的完整 PEM 证书链（如 `fullchain.pem`），域名需覆盖 `CALL_QUIC_PUBLIC_URL`（已有 `*.example.com` 泛域名完整链可直接复用，禁止自签证书）。
   - `CALL_QUIC_KEY_PATH` 需为无密码保护的 PEM 私钥（原生兼容 PKCS#8 `BEGIN PRIVATE KEY`、acme.sh 默认的 SEC1 `BEGIN EC PRIVATE KEY` 及 PKCS#1 `BEGIN RSA PRIVATE KEY`）。
   - **支持 ACME 零重启自动热重载**：后端默认每 60 秒（`CALL_QUIC_CERT_RELOAD_SECONDS`）按文件内容校验证书与私钥变化并原子切换 `QuicSslContext`，进行中的通话不会中断，新连接自动使用新证书。
   - **Docker 挂载注意**：请挂载**证书目录**（例如 `-v /path/to/certs:/app/certs:ro`；Certbot 软链场景挂载 `-v /etc/letsencrypt:/etc/letsencrypt:ro`），不要挂载单个文件，以免 ACME 原子替换改变 inode 后容器内仍看到旧文件。
3. **放行 UDP 端口并配置证书目录**：在云主机安全组与本机防火墙放行 `8443/udp`（或你在 `.env` 中自定义的 `CALL_QUIC_PORT`），[`compose.yaml`](compose.yaml) 已默认启用 `${CALL_QUIC_PORT:-8443}:8443/udp` 映射（容器内固定监听 `8443/udp`）与 `${CALL_QUIC_CERT_DIR:-./certs}:/app/certs:ro` 证书目录挂载。
4. **开启环境变量**：复制 [`.env.example`](.env.example) 为 `.env`，修改以下配置后执行 `docker compose up -d`：
   ```env
   CALL_QUIC_ENABLED=true
   CALL_QUIC_HOST=0.0.0.0
   CALL_QUIC_PORT=8443
   CALL_QUIC_PUBLIC_URL=https://wt.example.com:8443
   CALL_QUIC_CERT_DIR=/path/to/certs
   CALL_QUIC_CERT_PATH=/app/certs/fullchain.pem
   CALL_QUIC_KEY_PATH=/app/certs/privkey.pem
   ```
5. **验收**：启动日志出现 `Netty 4.2 QUIC/WebTransport server listening on udp://0.0.0.0:8443 (ALPN: h3, renkei-quic)` 与 `callQuicEnabled=true`，发起语音自测后 Android 卡片与 Safari 页面均显示 `QUIC · Opus 48k`。

---

## 主要 API 速览

### 公开路由
- `GET /assets/icon.png`、`/assets/icon-sms.png`、`/assets/icon-call.png` — 内置通知与网页图标
- `GET /notification-message`、`POST /notification-message/redeem` — 一次性长消息查看页与令牌兑换
- `GET /call`、`POST /call/redeem`、`WS /call/ws/web/{sessionId}` — Safari 语音通话接听页与 WebSocket 端点

### Basic 鉴权路由
- `POST /device/regist` — 注册设备并签发 JWT
- `PATCH /device/unregist/{unique_id}` — 注销设备

### JWT 鉴权路由
- `PATCH /device/public-key` — 同步设备新公钥
- `POST /message/send`、`POST /message/send-test`、`GET /message/{message_id}` — 加密消息上报、校验与读取（`MessageRequest` 支持可选 `category`: `SMS` / `CALL` / `TEST`）
- `PUT /notification-target/bark`、`DELETE /notification-target/bark` — 绑定 / 解绑 iOS 设备的 Bark `deviceKey`
- `POST /subscription/{publisher_device_id}`、`DELETE /subscription/{publisher_device_id}` — 订阅 / 取消订阅发布端设备（幂等）
- `POST /call/sessions`、`POST /call/sessions/{sessionId}/ended`、`WS /call/ws/android/{sessionId}` — Android 端创建/结束语音通话会话与 Opus/PCM 中继
