# KiraVideo 当前架构与运行验证

本文记录当前代码的职责、配置及部署验收。

## 代码与事务边界

| 位置 | 职责 |
| --- | --- |
| `account` | **User** 注册、登录、CSRF、共享 Session、主库撤销（`PrimarySessionRevocations`），由 `UserSessionLifecycle` 统一编排登录轮换、退出撤销、HTTP 会话准入与本地/共享会话的 SSE **Viewer** 身份复核。 |
| `video` | `VideoCommandService` 管理 **Video** 的 **Draft** 创建、编辑与 **Published** 发布/下架，`VideoQueryService` 提供 **Catalog**、详情和 **Creator Studio** 列表，`CatalogReplicaAdapter` 通过 `ReadReplicaJdbc` 适配只读副本查询。`VideoAccess` 校验可见性与 **Author** 归属，`VideoLocks` 持有视频行锁，`VideoArtifactReferences` 更新 **Source File**、**Media Variant**（HLS）、**Cover** 与 **Subtitle Track** 引用。 |
| `video/cache` | **Catalog** 与 **Published** **Video** 详情缓存策略（基于 `CoalescedRedisReadCache`）、热门候选集、基于 `VideoBloomBackend` 的 ID 门禁（`VideoIdBloom`）、目录刷新 Outbox。 |
| `upload` | `UploadLeaseLifecycle` 统一编排先锁 **Video** 再过期清理、分片租约心跳续期与写回过载保护；`UploadSessionService` 管理 **Upload Session**、进度、**Upload Part** 校验签名及初始化恢复；`UploadMergeService` 负责合并、SHA-256 核验、**Source File** 登记与合并恢复；`UploadRecoveryScheduler` 仅通过显式恢复入口编排超时接管与清理。 |
| `task` | 独占 `processing_tasks` 表读写（`ArchitectureTest` 强制约束），维护投递轮次、调度、租约与执行编号；`ProcessingTasks` 暴露类型化 `TaskExecutionStatus` 与统一租约门禁（`isExecutionActive` / `activeExecutions`），`TaskDeliveryMessage` 统一 MQ 投递载荷编解码，Worker 消费 RabbitMQ 并提交可重试结果。 |
| `media`、`ai` | Worker 侧生成 **Media Variant** / **Media Segment**（HLS）、**Subtitle Track**、**AI Summary** 与检索索引，并经由 `ProcessingTasks` 校验执行租约、`VideoArtifactReferences` 写回引用；`MediaArtifacts` 仅限 `@Profile("worker")` 用于工件清理追踪。API 侧签发 **Playback Session** 并提供 **Question** 问答与 **Question Quota** 限流；`VideoEventController` 接入 SSE，`VideoEventBroadcaster` 合并异步通知，`VideoProcessingStatus` 与 `VideoAiService` 共用一致的 **Readiness Stage** 终态映射。 |
| `infra/database`、`infra/cache`、`infra/redis` | `SqlPermitPool` 统一承载 `PrimaryReadBudget`（业务侧一律依赖 `PrimaryReads` 接口）与 `CriticalWrites` 的并发信号量准入；`ReadReplicaJdbc` 提供领域无关、基于 `JdbcClient` 的只读副本连接池与熔断；`infra/cache` 提供 `CoalescedRedisReadCache`（集成 L1 Caffeine、本地 `SingleFlight`、L2 Redis 锁合并与 `RedisReadCircuit`）；`infra/redis` 封装 Lettuce/Redisson 适配并通过窄接口 `VideoBloomBackend` 封闭所有 Redisson 类型。 |
| `infra/messaging`、`infra/storage`、`infra/web` | RabbitMQ 队列拓扑、MinIO 对象存储、API 错误转换，以及支持通用数值路径变量约束的 `@CriticalWrite` 路由识别（`CriticalWriteRoutes`）。 |

API 和 Worker 使用同一个 Java 21 JAR。API 默认主库连接池为 10，独立可降级读请求通过 `PrimaryReads`（`PrimaryReadBudget`）共享 6 个 `SqlPermitPool` 名额，关键写通过 `CriticalWrites` 使用独立的 2 个名额；业务模块不得直接依赖 `PrimaryReadBudget` 或 `JdbcTemplate`。Worker 默认主库池为 6。API 等连接最多 1 秒，SQL 默认 2 秒，事务默认 5 秒。Worker SQL 和事务默认 5 秒、15 秒。写准入先于事务，存储、消息和模型调用安排在持锁事务外。会话撤销校验位于 CSRF 之后，已标注 `@CriticalWrite` 的写路由（自动将路径变量约束为正整数）与 Spring Security 退出端点使用关键写准入。

常规实体操作使用 MyBatis-Plus `BaseMapper`。显式锁、租约条件更新、状态机查询、关联读和多行 `VALUES` 统一通过 `JdbcClient` 执行（全仓禁用 `JdbcTemplate`）。`videos` 的直接写/锁 SQL 仅限 `video` 包，`processing_tasks` 的 SQL 仅限 `task` 包，均由 `ArchitectureTest` 强制校验。字幕批量绑定每批最多 256 行，**Subtitle Track**、**Subtitle Segment**、引用切换与下游 **Processing Task** 仍在同一提交范围。涉及 **Video** 和 **Upload Session** 或 **Processing Task** 行的事务先锁 **Video**，再锁会话或任务。旧执行者无法通过 `ProcessingTasks.isExecutionActive` 门禁或提交新版产物。HLS 与字幕索引清理在同一个只读 `REPEATABLE_READ` 事务中读取候选产物及其执行租约，事务结束后才删除外部产物。Flyway 迁移仍为 V1–V11。

**Upload Session** 初始化和合并各有独立的租约与令牌，均由 `UploadLeaseLifecycle` 统一管理租约心跳（`max(200ms, lease/3)`）与先锁 **Video** 事务边界。初始化响应未知时，用同一对象键查找 MinIO 已存在的分片上传；合并响应未知时，先检查最终对象并核验长度、元数据与 SHA-256。通过核验后，**Source File** 引用和两条初始 **Processing Task** 随会话状态一起提交；初始化或合并最终写回遇数据库过载时均保留当前 `INITIALIZING` / `MERGING` 会话状态，交由 `UploadRecoveryScheduler` 异步收敛。Redis Bitmap 缓存最近确认的上传进度，快照最多保留 10 秒。续传清单、强制刷新和最终合并使用 MinIO。

## 公共读与刷新

详情先经过一次 ID 门禁。数据库版本查询对 **Draft** 的 **Author** 直接返回可见视图，对其他 **Viewer** 拒绝 **Draft**。**Published** 详情与 **Catalog** 均复用 `CoalescedRedisReadCache`（L1 Caffeine、本地 `SingleFlight`、Redis L2 分布式锁合并与 `RedisReadCircuit` 熔断降级）：已发布详情在主库版本及 AI 标记匹配时命中 L1 或 L2。确认数据库不存在或已 **Deleted** 的 ID 才写入详情的短期空值键，**Draft** 访问不会写入这些键。缓存加载过程中若 **Video** 改变可见性，完整加载仍重新授权。

**Catalog** 支持 24 条游标分页、关键词字面包含匹配、**Subtitle Track** 筛选及原数组格式。首页先读主库提示再匹配 JSON 指纹。重复分页或搜索可复用短 TTL 候选集，非空候选经主库重新核对。普通首页和详情共享完整重建名额，关键词搜索使用独立的搜索名额，取得名额后再进入主库读预算（`PrimaryReads`）。首页完整回源经 `CatalogReplicaAdapter` 调用领域无关的 `ReadReplicaJdbc` 私有只读副本，其 ID、时间戳、AI 状态与分页标记必须匹配主库提示；副本落后或熔断时回主库。

`catalog_cache_refresh_outbox` 仅在目录缓存启用时由 API 和 Worker 的业务事务登记，每条 **Video** 聚合一个修订号。提交后即时清理本机详情，RabbitMQ 消费者再删 Redis 详情、预热两个首页、单调推进 `applied_revision`。投递确认保留待应用状态，失败或未应用时由 Outbox 重新领取。投递与读取共用 `RedisReadCircuit`，Redis 故障时可有界回源，刷新意图留在 MySQL。

### Bloom 分代和维护

V11 保存数据库 namespace 和创建屏障。创建事务在分配自增 ID 前持该行共享锁。构建器短暂取得排他锁并封存 `MAX(id)`，随后释放连接并分批扫描所有 **Video** ID，包括 **Draft** 和软删除行。超过封存上界的 ID 走主库。`VideoIdBloom` 仅依赖 `infra/redis` 暴露的窄接口 `VideoBloomBackend`（零 Redisson 依赖），由 `VideoBloomRedis` 在内部使用 Redisson 4.8.0 持有构建锁、构建新代并在 Redis 校验位图、布局和代标记后 CAS 发布。发布后的代保持只读，缺位、结构校验失败或 Redis 不可用时旁路，后续仍由主库确认权限。全局真实空值按 namespace 和已封存范围隔离，只有主库确认不存在或已 **Deleted** 才写入。

滚动升级时先在所有 API 停用 Bloom，待所有创建节点使用屏障后再启用。显式插入旧 ID、重置自增值、恢复旧库或将库克隆到复用 Redis 的环境时，先停止信任旧代，维护后轮换 `video_bloom_control.namespace`，再启用并重建。

## 会话、SSE 与 AI

`UserSessionLifecycle` 统一管理登录轮换、退出撤销、HTTP 请求准入校验与本地会话 SSE 复核。启用共享 Session 时，空闲寿命为 30 分钟；启用主库撤销（`session-revocations=true`）时绝对寿命为 24 小时（含 5 分钟未来时钟偏移容忍），且对共享 Session 与容器本地 Session 的 SSE 订阅均生效。退出和重新登录在删除或轮换 Session 前登记 ID 散列，撤销记录保留 48 小时。Redis Sentinel 切回旧会话时仍由主库确认是否撤销。普通演示共用一组 Redis，HA 分离缓存和会话 Sentinel。Lettuce 与 Redisson 选择同一缓存组，启用共享 Session 时另外注册专用会话连接。

SSE 创建订阅时复用首次权限读取。后续按 **Video** 合并通知，在两条后台线程和 128 个等待项内复用 **Video** 快照。只有 **Author** 收到 **Processing Task** 详情，同轮同会话复用身份检查最多 100 毫秒。失去 **Draft** 访问权限时关闭连接。对于 **Published** 状态的 **Video**，会话撤销或超期后继续推送公开状态，并停止发送 **Author** 专属的 **Processing Task** 诊断信息。暂时无法核对时发送保活注释。周期校对补偿遗漏的广播，前端在通道异常或权威校对超时后继续退避补查。REST（`/api/videos/{id}/subtitles`、`/api/videos/{id}/ai`）与 SSE（`VideoProcessingStatus`）统一依据类型化 `TaskExecutionStatus` 推导 **Readiness Stage**：在产物未就绪时，任何终态任务（`FAILED`、`CANCELLED` 或无产物的 `SUCCEEDED`）均映射为 `FAILED`，活跃或未创建任务映射为 `PENDING`。

### 在线问答限流

`POST /api/videos/{id}/questions` 校验访问权、当前 **Subtitle Track** 索引版本和问答可用性后，按以下顺序执行。

1. **全局短时限流**。所有账号、视频和 API 实例共用缓存 Redis 的 `kiravideo:ai:question-rate:global`。Lua 使用 Redis 时钟原子补充、判断和扣减。状态为 `时间戳:积分`，每毫秒补 1 积分，每次提问消耗 `kiravideo.ai.question-rate.refill-ms` 积分（默认 200），容量为 `kiravideo.ai.question-rate.capacity` 个请求（默认 100）。成功时 TTL 设为从空桶补满的时间。余额不足返回 429「问答服务繁忙，请稍后重试」，不扣个人额度。
2. **个人小时额度**。`AiRepository.consumeQuestion` 在同一事务内确保用户行存在，再按 MySQL 时间和 `used_count < 上限` 条件原子更新。跨整点后的首次提问从 1 开始，默认每账号每小时 20 次。用尽返回 429「本小时的提问次数已用完」。此时全局令牌已消耗，不回补。单个账号可以抢完一轮令牌，系统不保证账号间公平分配。
3. **检索与作答**。事务结束后才计算问题向量。Qdrant 只检索当前 **Video** 的已提交索引版本，有字幕上下文才调用回答模型。返回 **Evidence** 前再核对权限、版本和原始 **Subtitle Segment** 时间戳。一个请求令牌对应一次在线提问，无法据此推算模型调用总数、并发数或模型 Token 用量。Worker 的摘要和索引任务不经过该桶。

各 API 须使用同一 Redis 逻辑库和一致的开关、容量、补充间隔。升级时旧用户键自然过期，新全局键首次使用时满桶，混跑旧节点期间无法保证全局上限。Redis 键被逐出或故障切换丢失状态也可能提前放行。关闭功能或 Redis 访问异常时直接进入 MySQL 校验，保留个人上限，失去全局保护。若共享会话也依赖故障中的 Redis，请求可能在身份校验时就失败。配置见 [README](../README.md)。

默认参数按假设场景规划。若 1,000 人在线，高峰时每分钟有 20% 的人各提问一次，预留 50% 余量后需每分钟补充 300 个令牌，即每 200 毫秒补 1 个。容量 100 用于吸收集中提问，不能保证 100 个请求同时完成。该规划尚未通过端到端压测，部署时还需核对对话和向量模型各自的请求数、Token 限额及延迟。

#### 双实例问答实验

在有 Docker 的环境运行以下命令，确认测试没有跳过。

```powershell
.\mvnw.cmd -B -ntp test "-Dtest=RedisOptimizationIntegrationTest#sharesOneQuestionBucketAcrossUsersAndInstancesAndFallsBackToHourlyQuotas"
```

同一 JVM 启动两个独立 Spring API，各自监听随机端口，共用 Testcontainers 中的 MySQL 8.4.13 和 Redis 7.4.10。客户端走注册、登录、CSRF 和 HTTP 问答，向量检索和模型使用本地替身。测试固定 MySQL 会话时间以避免跨小时，单实例读并发名额调到 16，隔离数据库准入的影响。该实验验证限流语义，不测生产吞吐量。

| 条件 | 检查结果 |
| --- | --- |
| 测试固定容量 6，补充间隔拉长到 30 秒以隔离突发。两个账号各已用 1/8，各向不同 API 并发发出 16 次请求 | 合计 6 次 HTTP 200、26 次繁忙 429。每个账号的用量增量等于该账号的成功数，两人合计从 2 增至 8。向量化和回答替身各调用 6 次。 |
| 单独用两端 Redis 客户端验证容量 2、每秒补 1 个的桶 | 一端连取 2 个后另一端立即被拒，等待补充后另一端成功。另检查时钟回拨、TTL 和损坏状态。 |
| 一个账号已用 8/8，另一个还有余量 | 全局有令牌时，前者收到个人额度 429，后者仍能成功。 |
| 保持本地会话，停止限流 Redis，同一账号剩 1 次，向两个 API 各发 3 次并发请求 | 1 次成功、5 次个人额度 429，最终计数 8/8，向量化和回答各只新增 1 次。 |

早期用户桶实验由一个账号发出 32 次请求，放行 3 次。改成全局桶后，两个账号合计发出 32 次，容量设为 3 时仍只放行 3 次。另一次直接执行 Redis Lua 的实验使用容量 6、每 3 秒补 1 个的旧参数，满桶连续申请 7 次，前 6 次通过，等待 3.1 秒后再申请 2 次，仅第 1 次通过。

## 配置与启动

| `kiravideo.features.*` | 关闭时的路径 | 旧配置映射 |
| --- | --- | --- |
| `video-cache` | 直接查主库，跳过刷新 Outbox | `video-cache` Profile 或 `VIDEO_CACHE_ENABLED` |
| `video-bloom` | 跳过 ID 门禁与创建屏障 | `kiravideo.video-bloom.enabled`、`VIDEO_BLOOM_ENABLED`；旧 `video-cache` Profile 默认启用 |
| `upload-progress` | 从 MinIO 计算进度 | `upload-progress` Profile 或 `UPLOAD_PROGRESS_ENABLED` |
| `question-rate-limit` | 使用 MySQL 小时额度 | `question-rate-limit` Profile 或 `QUESTION_RATE_LIMIT_ENABLED` |
| `redis-session` | 使用容器 Session | `redis-session` Profile 或 `REDIS_SESSION_ENABLED` |
| `session-revocations` | 跳过主库撤销，沿用本机会话语义 | 默认跟随 `redis-session` |
| `read-replica` | 在主库加载目录 | `read-replica` Profile 或 `READ_REPLICA_ENABLED` |

代码用 `@ConditionalOnProperty` 装配已启用的实现，默认实现用 `@ConditionalOnMissingBean` 接入。新属性可覆盖旧 Profile 的值。恢复、任务消息、清理开关也可分别用 `upload-recovery`、`task-messaging`、`media-cleanup` 和 `ai-cleanup` 设置，原属性仍可用。两种角色在启用目录缓存的部署中应使用相同的 `video-cache` 值，Worker 负责随产物事务登记刷新。

普通演示使用 `compose.yaml` 和 `compose.demo.yaml`。监控使用这两个文件再叠加 `compose.observability.yaml`。`compose.perf.yaml` 提供隔离的负载测试环境。`compose.ha.yaml` 独立运行双 API、MySQL GTID 只读副本、RabbitMQ 三节点 Quorum、分离的缓存和会话 Sentinel 组。HA 的 RabbitMQ 同伴在种子容器启动后即可加入发现，API 和 Worker 等三个 Broker 健康后启动。HA 使用独立数据卷，MySQL 主库、MinIO、Qdrant 和入口仍各有单点边界。[运行与停止命令](../README.md) · [RabbitMQ 集群发现](https://www.rabbitmq.com/docs/cluster-formation)

## 验证记录

2026-11-20，第一、二、三阶段的定向测试分别通过 16、21、16 项，均无跳过。每阶段完成前端构建。Testcontainers 使用真实 MySQL、Redis、RabbitMQ 和 Qdrant，MinIO 测试连接了隔离演示栈中的对象存储。

| 检查 | 结果 |
| --- | --- |
| `mvnw.cmd -B -ntp test` | 隔离复跑 38 项通过，零失败、零跳过，包含真实 MinIO。运行前停止两个演示栈的应用服务，仅保留测试用 MinIO，并将本地地址加入 `NO_PROXY`。 |
| `mvnw.cmd -B -ntp verify` | 38 项通过，零失败、零跳过，含共享 Session 与同一批新增的 13 个回归测试类。已重建 `target/kiravideo-0.1.0-SNAPSHOT.jar`，其 SHA-256 与单机 API、Worker 镜像内产物一致。 |
| 前端和配置 | `npm run build`、`node --check scripts/dev.mjs`、基础、单机、监控、压测与 HA 的 Compose 配置解析通过。对照重构前的 28 个 MVC 接口声明，映射、媒体类型和显式响应状态一致。 |
| `load/first-release-smoke.mjs` | 单机及 HA 均以同一段生成的 1080p 双分片样例通过，覆盖续传、并发完成、1080/720/360 三档 HLS、SSE、下架和已签分片。 |
| `load/catalog.js` | 单机 5 VU、30 秒，735 次请求，零失败，1,470 项响应检查通过，P95 8.66 毫秒。发布、下架产生的目录刷新收敛到 `revision=2, applied_revision=2, pending=0`。 |
| HA 冷启动与关闭 | 两个 API 的健康端点均为 `UP`，代理目录返回 200。三个 RabbitMQ 节点在线，三条工作队列为 Quorum。MySQL 副本 I/O 及 SQL 线程均为 `Yes`，两组 Sentinel 容器健康。隔离的 HA 和单机栈均已停止，数据卷保留。 |

本次通过的是本机部署验收。云模型使用测试夹具，实际云模型调用、HA 节点故障切换和容量压测仍待独立验证。分阶段命令、文件清单和原始输出保存在 `target/refactor-verification/`。
