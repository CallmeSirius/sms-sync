# 短信同步器（Android 客户端 + Cloudflare Worker 网页端）

手机端读取本机短信并增量备份到云端；Worker 提供短信索引、正文存储与网页查看界面。仓库仅包含源码，不包含签名密钥、构建产物 APK、Cloudflare 凭据与个人数据。

## 目录结构

```
sms-sync/
├── android/                          # Android 客户端（Kotlin + Jetpack Compose）
│   ├── settings.gradle.kts
│   ├── build.gradle.kts
│   ├── gradle.properties
│   ├── gradle/wrapper/
│   ├── local.properties.example      # 服务端地址 / 访问码占位示例
│   └── app/
│       ├── build.gradle.kts
│       ├── proguard-rules.pro
│       └── src/main/
│           ├── AndroidManifest.xml
│           ├── java/com/wmx/sms/sync/
│           └── res/
└── worker/                           # Cloudflare Worker（短信网页端与 API）
    ├── worker.src.js                 # Worker 源码（占位配置，无硬编码密钥）
    ├── worker.dist.js                # 由 build.js 生成的部署产物
    ├── build.js
    ├── wrangler.toml.example         # KV / R2 绑定占位示例
    └── assets/default-avatar.png     # 会话默认头像（圆形占位图）
```

## 工作原理

1. Android 端首次启动生成随机 UUID 作为设备标识，持久化在本机 SharedPreferences。
2. 前台常驻服务通过短信广播、短信数据库 `ContentObserver` 与定时轮询三种方式捕获新短信。
3. 增量上传未备份短信到 Worker；成功批次才记录已上传 ID，失败批次保留到下一轮重试。
4. Worker 将短信索引与状态存入 KV，正文加密后存入 R2（无 R2 时可回退 KV 加密对象）。
5. 网页端按机构名称合并同一会话，展示未读角标、时间倒序列表与会话详情。

## Android 端构建

### 1. 配置服务端地址与访问码

复制 `android/local.properties.example` 为 `android/local.properties`，修改为你的实际值：

```properties
SMS_BASE_URL=https://your-server.example.com
SMS_ACCESS_CODE=your-access-code
```

- `SMS_BASE_URL`：Worker 对外访问基址（不带末尾 `/`）。
- `SMS_ACCESS_CODE`：轻量访问码，对应 Worker 环境变量 `ACCESS_CODE`；手机端通过 `x-token` 请求头携带。
- `local.properties` 已在 `.gitignore` 中，不会提交。

### 2. 构建

在 `android/` 目录使用 Gradle Wrapper：

```bash
./gradlew :app:assembleDebug
# 或 release
./gradlew :app:assembleRelease
```

主要依赖：AndroidX Core、Compose BOM、Material3、Navigation Event、OkHttp、Gson、Kotlin Coroutines。

### 3. 必要权限

- `READ_SMS` / `RECEIVE_SMS`：读取与接收短信。
- `POST_NOTIFICATIONS`：常驻同步通知。
- `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE`：后台常驻服务。
- `WAKE_LOCK`：维持后台轮询。
- `INTERNET` / `ACCESS_NETWORK_STATE`：网络上报与连通检测。

安装后需在系统设置中允许后台常驻、关闭电池优化；各厂商 ROM 的自启动路径不同，需手动在电池与后台管理中放行。

## Worker 端部署

### 1. 安装依赖并构建产物

```bash
cd worker
node build.js
```

生成 `worker.dist.js`，入口在 `wrangler.toml` 的 `main` 字段。

### 2. 复制并填写配置

```bash
cp wrangler.toml.example wrangler.toml
```

填入你自己的 KV 命名空间 id 与 R2 桶名：

```toml
[[kv_namespaces]]
binding = "DB"
id = "your-kv-namespace-id"

[[r2_buckets]]
binding = "cloud"
bucket_name = "your-r2-bucket"
```

### 3. 配置环境变量 / Secrets

在 Cloudflare Worker 控制台或 `wrangler secret` 中配置，不要把真实值写进源码：

| 变量名 | 用途 |
| --- | --- |
| `ACCESS_CODE` | 轻量访问码，对应手机端 `x-token` |
| `APP_SECRET` | 接口签名密钥 |
| `SESSION_KEY` | 会话加密密钥 |
| `FILE_KEY` | 文件、短信、备忘录加密派生密钥 |
| `ADMIN_EMAIL` | 管理员邮箱（默认占位 `admin@example.com`） |
| `MAIL_API_KEY` / `MAIL_API_URL` / `MAIL_FROM` | 邮件验证码服务（不启用可留空） |
| `AI_DEEPSEEK_TOKEN` / `AI_DRIVE_API_KEY` | 可选功能令牌（不启用可留空） |

### 4. 部署

使用本地 Wrangler CLI：

```bash
npx wrangler deploy
```

## API 契约

路径与字段名保持以下约定，手机端与网页端共用：

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/api/ping` | 公开连通检测，无鉴权 |
| `GET` | `/api/sms/refresh-status?after=<timestamp>` | 链路检测与网页触发刷新标记 |
| `POST` | `/api/sms/heartbeat` | 心跳与同步结果回执 |
| `POST` | `/api/sms/messages` | 批量上传短信 `{ deviceId, updatedAt, messages: [...] }` |
| `GET` | `/api/sms/messages?limit=50` | 拉取云端短信记录（可选核对） |
| `DELETE` | `/api/sms/messages/:id` | 删除单条短信 |
| `POST` | `/api/sms/clear` | 清空云端短信 |

请求头：`x-token`（访问码）、`x-device`（设备 UUID）、`Content-Type: application/json`。

## 隐私与安全说明

- 仓库源码不包含账号邮箱、手机号、家庭地址、个人域名、访问码明文、KV/R2 标识、API Token、签名密钥或 Wrangler OAuth 凭据。
- 个人域名、管理员邮箱、发件人地址、头像与页面素材在源码中均为占位值；部署时通过环境变量或本地配置注入。
- 短信正文属于敏感个人数据，由客户端与 Worker 之间通过 HTTPS 传输；加密密钥通过 `FILE_KEY` 派生，不要把密钥提交到仓库。
- 远程接口只触发手机端检查本机短信并回执，不提供远程代发短信能力。

## 未纳入公开仓库的内容

- Android 签名 `keystore/`、`keystore.properties` 及签名口令。
- Gradle 构建缓存、`.gradle/`、`build/`、IDE 配置、日志文件。
- Cloudflare Wrangler 登录凭据、`.wrangler/` 目录、本地 `wrangler.toml`。
- 个人收藏数据、备份快照、本地调试 JSON 与内嵌页面素材。
- 已打包的 APK 与其他平台客户端工程。

## 版本

Android 源码记录版本：`versionCode = 305`，`versionName = 1.0.8`；公开仓库不附带可安装 APK。
