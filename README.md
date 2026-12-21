# KiraVideo

KiraVideo 是一个视频投稿与点播项目。作者可登录、断点续传 MP4、预览转码结果并发布。访客可观看公开视频，字幕、章节和基于字幕的问答可跳转到视频中的原始位置。

Vue 前端通过同源 API 访问后端。API 与 Worker 共用一个 Java 21 可执行 JAR，通过 Spring profile 选择角色。Worker 负责后台任务且不监听 HTTP 端口。

## 版本

| 组件 | 固定版本 |
| --- | --- |
| Java | 21 |
| Maven Wrapper / Maven | 3.3.4 / 3.9.9 |
| Spring Boot | 4.1.2 |
| Spring AI BOM / OpenAI Starter | 2.0.2 |
| MyBatis-Plus Boot 4 Starter | 3.5.18.1 |
| Flyway / MySQL Connector/J | 12.4.0 / 9.7.0，由 Spring Boot 管理 |
| AWS SDK for Java | 2.57.4，用于 MinIO S3 接口 |
| MySQL / RabbitMQ Management | 8.4.13 / 4.3.7-management |
| MinIO | RELEASE.2025-10-15T17-29-55Z，从固定提交构建 |
| Qdrant | 1.20.0 |
| Redis | 7.4.10，用于分片进度、公开读缓存、短时限流、共享会话与布隆门禁 |

Spring AI 2.0.x 支持 Spring Boot 4.1.x。MyBatis-Plus 3.5.18.1 的 Boot 4 Starter 以 Boot 4.1.0 和 MyBatis-Spring 4.1.0 为基线。[Spring AI 兼容说明](https://docs.spring.io/spring-ai/reference/getting-started.html) · [MyBatis-Plus 发布说明](https://github.com/baomidou/mybatis-plus/releases/tag/v3.5.18.1)

## 一键开发

在 Windows 资源管理器里打开仓库根目录。需要 JDK 21、Node.js 22.12+ 或 24、FFmpeg（含 ffprobe、libx264、libmp3lame）和运行 Linux 容器的 Docker 引擎。

- 双击 [start-dev.cmd](start-dev.cmd) 启动开发环境，默认启用云端 AI。密钥从根目录 `.env` 或 Windows 用户环境变量 `SILICONFLOW_API_KEY` 读取。
- 双击 [stop-dev.cmd](stop-dev.cmd) 停止前端、API、Worker 和 `kiravideo-dev` 的中间件，保留 Docker 数据卷。演示环境使用独立的 Compose 项目。

脚本构建后端、按需安装前端依赖，并在宿主机启动 API、Worker 和 Vite。启动成功后访问 `http://127.0.0.1:5173`，Vite 会将 `/api` 请求转发到 `http://127.0.0.1:8080`。前端代码修改会热更新，后端代码修改后可先双击关闭脚本，再双击启动脚本。

- 命令行也可以运行 `node scripts/dev.mjs`。仅本地调试时可用 `node scripts/dev.mjs --no-ai` 关闭云端 AI。
- FFmpeg 不在 PATH 时，在根目录 `.env` 设置 `KIRAVIDEO_MEDIA_FFMPEG` 和 `KIRAVIDEO_MEDIA_FFPROBE` 为对应的可执行文件路径。`.env` 已被 Git 忽略。
- 开发中间件使用独立的数据卷。默认端口为 MySQL `33306`、RabbitMQ `35672` / 管理 `35673`、MinIO `29000` / 控制台 `29001`、Qdrant `16333` / gRPC `16334`、Redis `36379`。如有冲突，在 `.env` 设置对应的 `DEV_API_PORT`、`DEV_WEB_PORT`、`DEV_MYSQL_PORT`、`DEV_RABBITMQ_PORT`、`DEV_RABBITMQ_MANAGEMENT_PORT`、`DEV_MINIO_PORT`、`DEV_MINIO_CONSOLE_PORT`、`DEV_QDRANT_HTTP_PORT`、`DEV_QDRANT_GRPC_PORT` 或 `DEV_REDIS_PORT`。
- 应用日志在 `target/dev/`，每次启动重新写入。按 `Ctrl+C` 可只结束三个应用进程，保留中间件供下次启动复用。在其他系统上可再运行 `docker compose -p kiravideo-dev -f compose.yaml stop` 停止中间件。

## 手动本地复现

在仓库根目录运行。需要 JDK 21、Node.js 22.12+ 或 24、FFmpeg（含 ffprobe、libx264、libmp3lame）及运行 Linux 容器的 Docker 引擎。下例使用 PowerShell，POSIX 环境下 Maven 命令改用 `./mvnw` 并安装 `unzip`，用于解压有校验和的 Maven ZIP。

```powershell
.\mvnw.cmd verify
docker compose config --quiet
docker compose build minio
docker compose up -d --wait
docker compose ps
```

MinIO 首次构建需要访问 GitHub 和 Go 模块仓库。其社区版采用源码分发，Compose 从固定源码提交构建本地镜像。[MinIO 社区版分发说明](https://github.com/minio/minio#source-only-distribution)

| 服务 | 宿主机地址 |
| --- | --- |
| MySQL | `127.0.0.1:23306` |
| RabbitMQ / 管理界面 | `127.0.0.1:25672` / `http://127.0.0.1:15672` |
| MinIO API / 控制台 | `http://127.0.0.1:9000` / `http://127.0.0.1:9001` |
| Qdrant HTTP / gRPC | `http://127.0.0.1:6333` / `127.0.0.1:6334` |
| Redis | `127.0.0.1:26379` |

Compose 和 Spring Boot 自带一致的本地开发默认值。覆盖端口或凭据时，在启动 Compose、API、Worker 的 shell 中传入相同的 `MYSQL_PORT`、`MYSQL_DATABASE`、`MYSQL_USER`、`MYSQL_PASSWORD`、`RABBITMQ_PORT`、`RABBITMQ_USER` 和 `RABBITMQ_PASSWORD`。Compose 读取根目录的 `.env`，宿主机 Java 进程使用其启动环境。

在两个终端分别启动以下命令。

```powershell
# API，启用 Redis 分片进度缓存
java -jar target/kiravideo-0.1.0-SNAPSHOT.jar --spring.profiles.active=api --kiravideo.features.upload-progress=true

# Worker
java -jar target/kiravideo-0.1.0-SNAPSHOT.jar --spring.profiles.active=worker
```

一键开发和 Compose 演示默认启用 Redis 分片进度、令牌桶、共享会话及公开视频缓存。启用目录缓存的部署需在 API 和 Worker 都打开 `kiravideo.features.video-cache`。旧 `video-cache,redis-session` 等 Profile 仍可作为兼容入口。可以设置 `VIDEO_BLOOM_ENABLED=false` 关闭布隆门禁和创建屏障。

可选 HA 使用独立的 [Compose 配置](compose.ha.yaml)。当前模块、功能开关、缓存刷新、Bloom 升级与恢复协议见 [架构与运行验证](docs/architecture.md)。

在线问答 `POST /api/videos/{id}/questions` 先过 Redis 全局令牌桶，再由 MySQL 按账号扣减小时额度。所有视频、账号和 API 实例共用一个桶。全局拦截返回 429「问答服务繁忙，请稍后重试」，不扣个人额度，也不调用模型。

| 环境变量 | 演示默认值 | 用途 |
| --- | --- | --- |
| `QUESTION_RATE_LIMIT_ENABLED` | `true` | 一键开发与 Compose 开启全局桶。单独启动 JAR 默认关闭，可传 `--kiravideo.features.question-rate-limit=true` 或沿用旧 `question-rate-limit` Profile。 |
| `KIRAVIDEO_AI_QUESTION_RATE_CAPACITY` | `100` | 全局满桶可突发的请求数 |
| `KIRAVIDEO_AI_QUESTION_RATE_REFILL_MS` | `200` | 每补充一个令牌需要的毫秒数 |
| `KIRAVIDEO_AI_HOURLY_QUESTION_LIMIT` | `20` | 每账号每个整点小时内的提问上限，亦可设置 `kiravideo.ai.hourly-question-limit` |

满桶时全局可突发放行 100 次，之后每秒补 5 个令牌（每分钟 300 个），空桶闲置 20 秒即可补满。这是入口限流配置，实际并发处理能力和云模型配额仍待验证。所有 API 应连接同一缓存 Redis 逻辑库并使用相同参数。关闭开关或限流 Redis 不可用时，已通过认证并到达问答服务的请求仍受 MySQL 个人小时额度约束，全局速率不再有保证。详见[执行顺序和验证方法](docs/architecture.md#在线问答限流)。

从曾启用 Redis 小时配额的旧版本升级时，在小时边界前停止旧 API，下一小时开始后再启动新版本，避免旧 Redis 中的当小时用量被重新发放。旧 `DEV_REDIS_QUOTA` 开关可以移除。

如果 FFmpeg 不在 PATH 中，在启动 Worker 的终端设置 `KIRAVIDEO_MEDIA_FFMPEG` 和 `KIRAVIDEO_MEDIA_FFPROBE` 为对应的可执行文件路径。另开终端启动前端，再访问 `http://127.0.0.1:5173`。

```powershell
cd frontend
npm ci
npm run dev
```

默认上传限制为 500 MiB、30 分钟，分片为 8 MiB。可分别用 Spring 配置 `kiravideo.upload.max-bytes`、`kiravideo.media.max-duration`、`kiravideo.upload.part-bytes` 覆盖。API 和 Worker 应使用相同的视频时长限制。MinIO 内部访问地址和浏览器签名地址分别使用 `MINIO_ENDPOINT`、`MINIO_PUBLIC_ENDPOINT` 配置。

Worker 每条转码任务默认同时写入 4 个播放产物。可用 `kiravideo.media.output-upload-concurrency` 调整，设置为 `1` 时逐个写入。全部写入成功后才切换播放地址。

Worker 就绪时会记录 `worker` profile 和 `Started KiraVideoApplication`。可通过以下端点检查 API 和中间件。

```powershell
curl.exe --fail --silent --show-error http://127.0.0.1:8080/actuator/health
curl.exe --fail --silent --show-error http://127.0.0.1:9000/minio/health/ready
curl.exe --fail --silent --show-error http://127.0.0.1:6333/readyz
```

停止两个 Java 进程后，可用 `docker compose down` 停止中间件并保留数据卷。

## Compose 演示

```powershell
.\mvnw.cmd verify
docker compose -f compose.yaml -f compose.demo.yaml config --quiet
docker compose -f compose.yaml -f compose.demo.yaml up -d --build --wait
```

访问 `http://127.0.0.1:8088`。演示使用同源 Nginx 入口，API 和 Worker 镜像均使用第一步生成的同一个 JAR。Worker 镜像内置 FFmpeg。Prometheus、Grafana 与 k6 的启动方式见 [观测与压测](observability/README.md)。

如果 Windows 保留了 MinIO 默认端口，可在运行 Compose 的终端设置 `$env:MINIO_PORT='19000'` 和 `$env:MINIO_CONSOLE_PORT='19001'`，或在本地 `.env` 中配置空闲端口。演示的签名地址会使用 `MINIO_PORT`。

### HA 演示

HA 使用独立项目与数据卷。复制并填写演示配置后可启动，默认页面端口为 8089。

```powershell
Copy-Item docker/ha/ha.env.example target/ha.env
docker compose --env-file target/ha.env -f compose.ha.yaml config --quiet
docker compose --env-file target/ha.env -f compose.ha.yaml up -d --build --wait
docker compose --env-file target/ha.env -f compose.ha.yaml ps
docker compose --env-file target/ha.env -f compose.ha.yaml down
```

## 启用真实模型

启用 `siliconflow` 后，在线问答和 Worker 摘要默认共用 `Qwen/Qwen2.5-7B-Instruct`。截至 2026-12-20，[硅基流动模型广场](https://cloud.siliconflow.cn/open/models?types=chat) 将该对话模型标为免费，支持 32K 上下文。转写和向量模型独立计费，使用前请分别核对价格。更换对话模型可沿用现有项目密钥。

把项目密钥 `SILICONFLOW_API_KEY` 注入 API 和 Worker 的进程环境。宿主机启动时分别激活 `api,siliconflow`（按需加 `--kiravideo.features.upload-progress=true`）、`worker,siliconflow`。Compose 演示使用 `KIRAVIDEO_API_PROFILES=api,siliconflow` 和 `KIRAVIDEO_WORKER_PROFILES=worker,siliconflow`。候选模型可以通过 `SILICONFLOW_TRANSCRIPTION_MODEL`、`SILICONFLOW_CHAT_MODEL`、`SILICONFLOW_EMBEDDING_MODEL` 覆盖。

准备一段获准提交到模型服务、包含清晰中文技术讲解的短音频。显式运行以下命令会实际调用一次转写、一次聊天和一次批量向量接口，可能消耗账户额度。脚本输出通过状态、时间范围及向量维度。

```powershell
node --env-file=.env load/siliconflow-smoke.mjs target/acceptance-speech.mp3
```

使用项目账号在平台模型广场和账单页核对候选模型的限额、计费及剩余额度。转写脚本要求候选返回有效的 `segments`。公开转写文档列出了文本响应及上传限制，时间戳字段以账号实测为准。[转写接口](https://docs.siliconflow.cn/docs/api/audio-transcriptions-post) · [硅基流动控制台](https://cloud.siliconflow.cn)

接口通过后，用启用了模型配置的演示上传同一段技术视频，对照原片检查字幕起止时间。分别用技术术语和换一种说法提问，检查引用是否跳到原字幕，再用视频未涉及的问题验证证据不足提示。

## 验证

- `./mvnw verify` 使用 JUnit 和 Testcontainers 验证账号权限、任务投递及执行恢复、分片上传恢复。设置 `KIRAVIDEO_MINIO_TEST=true` 可额外连接本地 MinIO 实测签名、分片合并及私有读取。
- API、Worker 和本地中间件运行时，执行 `node load/first-release-smoke.mjs <大于分片大小的 MP4 路径>`，可验证续传、并发完成、播放列表、SSE 权限和下架后旧签名的有效期。第二个参数指定入口地址，第三个参数可指定要验证的清晰度，例如 `1080,720,360`。
- 2026-11-08 使用当时的模型配置实测了硅基流动的三个候选接口。隔离的 API 和 Worker 处理合成中文技术视频后生成 3 段字幕及 3 个章节，字幕范围为 1.88–17.56 秒，Qdrant 实际向量维度为 1024。技术术语和换一种说法均返回对应的原始字幕引用，无关问题返回证据不足。该次验证早于本次对话模型切换。

API 恢复验收使用独立测试库和桶。测试代理在真实 MinIO 完成合并后扣住成功响应，此时数据库中的会话处于 `MERGING`，视频尚未登记原片，任务表为空。强制结束并重启 API 后，同一会话恢复为 `COMPLETED`。再次提交完成请求，数据库中仍只有一条转码和一条转写任务。日常可用 `./mvnw -Dtest=UploadRecoveryIntegrationTest test` 复现合并响应丢失的回归场景。

原生 HLS 已在 Windows Edge 的无头测试中实测。测试页面通过 Playwright 隐藏 MSE 接口以走原生分支，播放器直接读取真实签名分片，完成拖动，并在播放会话刷新后继续播放。测试缩短了返回给页面的会话有效期以触发刷新。Safari 设备可用同一份演示视频做实机复验。

可用 FFmpeg 生成一个无音轨的双分片样例。这个样例也覆盖无语音时仍能播放的场景。

```powershell
ffmpeg -f lavfi -i "testsrc2=size=1920x1080:rate=24" -t 12 -c:v libx264 -b:v 8M -minrate 8M -maxrate 8M -bufsize 8M -x264-params "nal-hrd=cbr" -pix_fmt yuv420p target/validation.mp4
node load/first-release-smoke.mjs target/validation.mp4 http://127.0.0.1:8080 1080,720,360
```
