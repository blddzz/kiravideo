# 演示部署与观测

固定资源、隔离数据的容量测试使用 `compose.perf.yaml`、`load/capacity.js` 和 `scripts/perf-run.mjs`。运行采样脚本需要 Node.js 22.16 或更新版本。

以下命令在仓库根目录执行。POSIX 环境使用 `./mvnw verify`。开发环境仍可使用基础 Compose 启动中间件，再在宿主机调试 API、Worker 和前端。

## 整套演示

```powershell
.\mvnw.cmd verify
docker compose -f compose.yaml -f compose.demo.yaml config --quiet
docker compose -f compose.yaml -f compose.demo.yaml up -d --build --wait
```

从浏览器打开 `http://127.0.0.1:8088`。Nginx 同源代理 `/api/`，MinIO 的浏览器地址默认是 `http://127.0.0.1:9000`。通过 `WEB_PORT` 和 `MINIO_PORT` 可调整宿主机映射。浏览器在其他机器上时，需要将 `MINIO_PUBLIC_ENDPOINT` 设为浏览器可以访问的地址，并提供对应的网络入口。

API 与 Worker 镜像复制宿主机 Maven 生成的同一个 JAR。Worker 镜像包含 FFmpeg 和 ffprobe。MySQL、RabbitMQ、MinIO 和 Qdrant 沿用基础配置的持久化卷。启用云模型时，通过启动 shell 或本地 `.env` 提供 `SILICONFLOW_API_KEY`，并设置 `KIRAVIDEO_API_PROFILES=api,siliconflow` 和 `KIRAVIDEO_WORKER_PROFILES=worker,siliconflow`。

## 可选监控与压测

```powershell
.\mvnw.cmd verify
docker compose -f compose.yaml -f compose.demo.yaml -f compose.observability.yaml config --quiet
docker compose -f compose.yaml -f compose.demo.yaml -f compose.observability.yaml up -d --build --wait
docker compose -f compose.yaml -f compose.demo.yaml -f compose.observability.yaml run --rm k6
```

Grafana 默认位于 `http://127.0.0.1:3000/d/kiravideo-local`，本地登录默认为 `admin` 和 `kiravideo-local-grafana`。Prometheus 默认位于 `http://127.0.0.1:9090/targets`。端口和 Grafana 登录可用 `GRAFANA_PORT`、`PROMETHEUS_PORT`、`GRAFANA_ADMIN_USER` 与 `GRAFANA_ADMIN_PASSWORD` 调整。Grafana 在初始化其数据卷时读取管理员凭据。

k6 默认使用 5 个虚拟用户，持续请求公开视频列表 30 秒。可配置 `LOAD_VUS`、`LOAD_DURATION` 和 `LOAD_MAX_P95_MS`。设置 `LOAD_VIDEO_ID` 为已发布的视频 ID 后也会请求详情。使用宿主机 k6 时可执行 `k6 run load/catalog.js`，网页端口调整后用 `LOAD_BASE_URL` 指定访问地址。

观察请求速率与 P95 时先运行 k6。通过演示网页上传一个 MP4 可产生工作队列和任务指标。任务执行耗时以 Worker 实际处理为准。Grafana 的任务耗时面板按任务类型和结果展示 Worker 进程启动以来的均值，首次任务结束并推送指标后出现曲线。Worker 通过 Pushgateway 上报指标，保持无 HTTP 监听。该配置面向单 Worker 的本地演示。

```powershell
docker compose -f compose.yaml -f compose.demo.yaml -f compose.observability.yaml down
```
