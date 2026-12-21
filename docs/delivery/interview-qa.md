# M8-03 城觅（hm-dianping）面试问答手册与模拟面试演练记录

> 对应计划：`docs/project-plan.md` §10（M8-03）；设计基线：`docs/backend-agent-design.md` §11
> 使用说明：每道题按 **「结论 → 本项目机制 → 备选与代价 → 实测证据」** 结构化组织，控制在 **90–120 秒**内答完。完整覆盖原设计 32 题（Q1–Q32），并新增「量级扩大 10 倍」「换模型」「多实例部署」三类共 12 道深度追问（Q33–Q44）与 3 轮模拟面试记录。

---

## 一、MQ 与一致性（Q1–Q8）

### Q1：为什么引入 RocketMQ，而不是用 Java 线程池异步？
- **结论**：线程池是进程内内存队列，无法跨越进程崩溃与多实例边界；秒杀需要持久化、可重试、可死信、可独立扩缩容的可靠队列。
- **机制**：秒杀预扣成功后同步写入 RocketMQ `hmdp-seckill-order`，消费端 `SeckillOrderConsumer` 支持失败 16 次指数退避重试与死信队列 `%DLQ%hmdp-order-consumer` 人工重放；同时复用 RocketMQ 的延迟消息实现 5 分钟超时取消。
- **备选与代价**：备选是 `ThreadPoolExecutor` 或 Redis Stream。线程池重启即丢任务；Redis Stream 缺乏完善死信与运营工具。引入 RocketMQ 的代价是多维护一套中间件，且要避开 5.x Proxy 默认 8080/8081 端口冲突（我们走 4.x remoting `9876/10911`）。
- **证据**：M1 `MqReliabilityIT` 5/5 + M7 F2 杀消费者演练，重投最终全部落单不丢不重。

### Q2：如何保证消息不丢？
- **结论**：消息不丢分「生产、存储、消费、兜底」四段，并坦诚单机演示与生产高可用的差异。
- **机制**：
  1. 生产端：秒杀用 `syncSend`（500ms）检查三态结果（`SEND_OK`/`SEND_FAILED`/`SEND_UNKNOWN`）；DB 驱动类事件用 `tb_outbox` 本地消息表（指数退避 + Redis 锁续租）保证发出去；
  2. Broker 端：演示环境单机异步刷盘，生产应切主从多副本 + `SYNC_FLUSH` + `SYNC_MASTER`；
  3. 消费端：继承 `AbstractEventConsumer`，**业务事务提交后才 ACK**，抛异常返 `RECONSUME_LATER` 最多 16 次，超限进 DLQ 并留痕审计；
  4. 终态兜底：`SeckillSendCheckTask`（10s 核查 UNKNOWN / 2min 核查 QUEUED）+ `ReconciliationService`（每 10min 三方对账）。
- **备选与代价**：为了极致不丢全链路开启同步刷盘会牺牲吞吐，因此按业务分级（交易强可靠、行为画像弱可靠）。

### Q3：如何保证消息不重复消费？
- **结论**：MQ 天生提供“至少一次”投递，不重复靠 **“请求层 + 消费层 + 数据层”三层正交防线**，不押宝单层。
- **机制**：
  1. 请求层：`seckill:reqmap:{userId}:{voucherId}` 合并用户连点与前端重试，返回同一个 `requestId`；
  2. 消费层：`tb_message_consume_log(event_id, consumer_group)` 联合主键，**与订单落库在同一数据库事务中执行**；捕获 `DuplicateKeyException` 直接幂等返回；
  3. 数据层：`tb_voucher_order` 设 `uk_request_id` 与生成列 `active_flag` 唯一索引 `uk_active_user_voucher`，超时取消用 `UPDATE status=4 WHERE id=? AND status=1` CAS。
- **证据**：M7 F1 同一消息重复投递 10 次只生成 1 笔订单；M2 重复点击 10 次返回同一 `requestId`。

### Q4：消息积压怎么办？
- **结论**：先定位根因（消费者宕机 / DB 慢锁 / 毒消息阻塞），再按“应急止血 + 长期治本”处理。
- **机制**：`MqBacklogTask` 通过单例 `DefaultMQAdminExt` 采集 5 个消费组堆积量，并通过 `hmdp.mq.metrics.available` 区分“采集失败”和“堆积为 0”；`scripts/check-observability.ps1` 在堆积 > 1,000 时触发告警。
- **处置方案**：
  - 短期：扩容消费者实例、调高 `consumeThreadNumber`（订单消费者已从 20 调至 32）、隔离毒消息快速进 DLQ 避免拖垮队列；
  - 长期：优化消费者 SQL 与索引（如 `V10` 索引优化）、将非核心事件（行为画像 `hmdp-user-behavior`）拆分独立消费组并批量 32 条消费、必要时新建更多队列的临时 Topic 搬运。
- **备选与代价**：盲目加大单机消费线程会把 MySQL 连接池打爆（需同步核算 HikariCP 大小）。

### Q5：事务消息和本地消息表（Outbox）怎么选？
- **结论**：看业务操作是否落在单一关系型数据库内。秒杀跨了 Redis 与 MySQL，事务消息解决不了；DB 写入后的内容变更事件用 Outbox 最稳。
- **机制**：
  - 秒杀：预扣在 Redis Lua，不在 MySQL 事务中，无法走 RocketMQ 事务消息半消息回查本地 DB；所以我们用 **“Redis 预扣 + 三态同步发送 + `SeckillSendCheckTask` 核查 + 安全对账”**；
  - 内容同步：`tb_outbox` 与业务写同库提交，`OutboxPublisher` 抢 Redis 锁（TTL 120s，每 40s 续租）分批 20 条指数退避投递，超限置 `status=2` 告警。
- **备选与代价**：RocketMQ 事务消息能省一张表但必须写回查接口且强绑 RocketMQ；Outbox 多一次 DB 写与轮询延迟，但跨 MQ 通用、可查、可人工重放。

### Q6：延迟消息怎么实现？延迟消息丢了怎么办？
- **结论**：业务层抽象成 `sendDelayTimeout(orderId, duration)`，底层适配 RocketMQ 4.x 18 级延迟（5 分钟 = Level 9，测试环境配 Level 3 = 10 秒）或 5.x 任意定时；同时保留加锁定时扫描做双保险。
- **机制**：订单事务提交后 `afterCommit` 发 `ORDER_TIMEOUT_CHECK`；`OrderTimeoutConsumer` 收到后走 `cancelOrder(orderId)` CAS 取消；原 `SeckillOrderTimeoutTask` 降级为每 5 分钟抢 `lock:order:timeout` 扫描漏单并复用同一个 `cancelOrder`。
- **备选与代价**：完全去掉兜底扫描在延迟消息丢失或 Broker 故障时会产生僵尸未付单；保留扫描多一次低频索引查询（已建 `idx_status_create`），性价比极高。

### Q7：需要顺序消息吗？
- **结论**：不需要全局顺序，也不需要局部顺序消息。
- **机制**：秒杀落单的最终状态由 `uk_active_user_voucher` 与 `stock > 0` 保证，无需按请求到达顺序排队；唯一潜在乱序是“超时检查早于订单落库”，但 5 分钟延迟远大于毫秒级落库事务，即使极端情况查不到订单，消费端也只需重试后回查即可。
- **备选与代价**：强行用 RocketMQ 顺序消息会强制单队列单线程消费，且单条异常会阻塞整个队列，吞吐暴跌。

### Q8：RocketMQ 挂了秒杀怎么办？
- **结论**：核心原则是 **“宁可少卖，绝不超卖；快速失败，绝不假装成功”**。
- **机制**：Broker 不可用抛出 `RemotingConnectException` / `No route info` 时，`MessageProducer.classify` 精确判定为确定未入队 `SEND_FAILED`，接单服务立刻执行原子补偿 Lua（`INCR` 库存 + `SREM` 用户 + 删 `reqmap`）并返回 HTTP 503；普通 DB 变更事件写 `tb_outbox` 等恢复后自动补发；Agent 只读对话与商铺浏览完全不受影响。
- **证据**：M7 F3 真机停 Broker 演练发现并修复了原 `RemotingConnectException` 误归类为 `SEND_UNKNOWN` 的 bug，修复后实测返回 503 且 Redis 库存 `10 → 10` 精准回补。

---

## 二、秒杀与库存（Q9–Q13）

### Q9：Redis 扣了库存，但消息发送失败（或超时未知）怎么办？
- **结论**：必须把 **“确定失败”** 和 **“结果未知”** 严格拆开处理，这是防超卖与防少卖的分水岭。
- **机制**：
  - `SEND_FAILED`（连接拒绝 / Broker 拒收）：用原子 Lua 同时 `INCR` 库存与 `SREM` 用户，再删 `reqmap` 并返 503；若连补偿 Lua 也失败则留给对账任务；
  - `SEND_UNKNOWN`（网络/刷盘超时）：消息可能已经写入 Broker，**绝对不能立刻回补**（否则另一个请求会抢走同一份库存造成超卖）。标记状态 `4 = SENDING_UNKNOWN` 并返 202，`SeckillSendCheckTask` 10 秒后查 MySQL 订单，有单则转 `CREATED`，无单再安全回补并置 `FAILED`。
- **证据**：M7 F3 首轮 `docker pause` 验证了 `202 SENDING_UNKNOWN` 路径，第二轮 `docker stop` 验证了 `503 + 立即回补` 路径。

### Q10：消费者落单失败怎么办？
- **结论**：区分瞬时故障与永久失败：瞬时异常靠 MQ 指数退避重试，重试耗尽由 `onExhausted` 兜底置 `FAILED`、幂等回补 Redis 并进 DLQ 告警。
- **机制**：`AbstractEventConsumer` 捕获异常返回 `RECONSUME_LATER`（最多 16 次）；超限进入 `%DLQ%hmdp-order-consumer`，同时回调失败收尾逻辑更新请求为 `FAILED` 并经 `seckill:compensated:{scope}` 守卫安全回补库存；管理员可通过 `/admin/mq/dlq/**` 查询与重放（重放前强制校验幂等键，二次重放被拦，且记录 `tb_mq_admin_audit`）。
- **证据**：M1 `MqReliabilityIT` 死信重放用例 + M7 F4 事务失败收尾演练全过。

### Q11：如何防超卖？
- **结论**：三层递进拦截 + 一层异步对账，任何单层失效都不会导致超卖。
- **机制**：
  1. **抗并发层**：Redis `seckill.lua` 单线程原子校验 `stock > 0` 并 `DECR` + `SADD`，把 2,000 并发收敛为 100 条有效请求；
  2. **数据库强一致层**：MySQL 事务内 `UPDATE tb_seckill_voucher SET stock = stock - 1 WHERE voucher_id = ? AND stock > 0`，靠 InnoDB 行锁兜底；
  3. **唯一约束层**：`uk_request_id` + `uk_active_user_voucher` 防同请求/同用户多单；
  4. **对账审计层**：`ReconciliationService` 每 10 分钟核对 `initial_stock - active_orders == mysql_stock == redis_stock`。
- **证据**：M2 与 M7 两次 2,000 并发（库存 100）真机压测均 **100/100 落单、0 超卖、三方 100% 一致**。

### Q12：对账发现库存不一致怎么修？
- **结论**：先分类定性，**只自动修复“数学上确定安全”的方向**，其余一律告警留痕转人工，防止自动脚本越修越乱。
- **机制**：`ReconciliationService` 抢 `lock:reconcile:stock` 锁，产出 5 类结果写入 `tb_reconcile_log`：
  - `OK`：三方一致；
  - `MISSING`：Redis key 丢失（如过期或重启），按 MySQL 剩余库存重建并写 `REBUILT`/`ALERT`；
  - `REDIS_LOW`（Redis < MySQL）：少卖方向，**自动补齐到 MySQL 值**（不会导致超卖）；
  - `REDIS_HIGH`（Redis > MySQL）与 `OVER_SOLD` / `MYSQL_MISMATCH`：**严禁自动扣减**，只告警通知人工核查消费日志与死信。
- **证据**：M2 `verify-m2-g2.ps1` 与 M7 F8 真机注入 `REDIS_LOW`/`REDIS_HIGH`/`MISSING` 全部按预期处理。

### Q13：一人一单在分布式下怎么保证？超时取消后还能再抢吗？
- **结论**：Redis Set 做前置快速拦截，MySQL 生成列 + 联合唯一索引做最终正确性兜底，而且专门支持“取消后可重抢”。
- **机制**：
  - Redis `seckill:user:{voucherId}` 拦截绝大多数重复请求；`seckill:reqmap:{userId}:{voucherId}` 让连点直接复用原 `requestId`；
  - MySQL `tb_voucher_order` 引入 `STORED` 生成列 `active_flag = CASE WHEN status IN (1,2,3) THEN 1 ELSE NULL END`，并建 `UNIQUE KEY uk_active_user_voucher(user_id, voucher_id, active_flag)`。由于 MySQL 唯一索引允许多个 `NULL`，用户订单超时取消（`status=4` → `active_flag=NULL`）后可以再次合法抢购，同时任何并发都绝不可能插入两条活跃订单。
- **备选与代价**：若业务规则禁止取消后重抢，直接建 `UNIQUE(user_id, voucher_id)` 更简单；用生成列需确保迁移前对历史脏数据先跑去重脚本（`docs/sql/m2-dedup-voucher-order.sql`）。

---

## 三、Agent 与工程化（Q14–Q19）

### Q14：为什么把 Agent 做成独立 Python 服务，而不是用 Spring AI / LangChain4j 内嵌到 Java？
- **结论**：这是基于生态成熟度、故障隔离与迭代速度的工程取舍，不是技术信仰。
- **机制**：Python 生态在 LangGraph 状态机（特别是 `interrupt/resume` checkpointer）、Qdrant SDK、jieba 分词与评测脚本上远更成熟；拆为独立服务后，Python 可以独立重启、独立换模型、独立按 CPU/IO 扩缩容，不会把秒杀与核心交易拖垮。同时 Java 守住 BFF 与信任边界，Python 不对外、不碰 DB/MQ。
- **备选与代价**：代价是多一套进程、多一次内网跳数（Java↔Python）和多一套契约/鉴权维护（我们用共享 JSON Schema `docs/contracts/` + HMAC + RSA 委托令牌兜住）。如果团队全员 Java 且只需简单 Function Calling，Spring AI 完全合理。

### Q15：LangGraph 相比传统 ReAct AgentExecutor 有什么优势？
- **结论**：ReAct 把控制流藏在提示词里靠模型“自觉”，LangGraph 把流程显式成有状态的图编排引擎。
- **机制**：我们的主图明确拆成 `guard_input → load_context → route_intent → (answer_direct | retrieve_knowledge | plan/execute_tools/grade | prepare_write/confirm_write/execute_write) → compose`。每个节点可单测、有条件边、有外部硬预算；最关键的是 `confirm_write` 利用 `interrupt()` 挂起图状态到 checkpointer，等待前端用户确认后再通过 `Command(resume=...)` 精确恢复。
- **备选与代价**：图状态设计复杂度高于 ReAct，还踩过真机坑（如 `interrupt()` 恢复时会重跑节点顶部导致重复推 `need_confirm`，以及 `state["trace_id"]` 停留在首轮旧值导致写审计断链，均已在 M6 根治并写进 ADR D-M6-02）。

### Q16：如何防止 Agent 死循环和工具滥用？
- **结论**：绝不靠 Prompt 劝模型“别乱调”，全靠 **图外硬预算 + 工具白名单 + 单工具熔断** 强制收口。
- **机制**：
  1. 硬预算：最多 **8 步**、**6 次工具调用**、**4 次 LLM 调用**、**20 秒墙钟超时**，空结果反思最多重试 **2 次**，超限立即走 `compose` 生成部分回答；
  2. 白名单与裁剪：所有工具经 `ToolRegistry` Pydantic Schema 强校验，规划器默认看不到写工具（`include_writes=False`），返回结果强裁剪 Top 5 且 ≤ 4KB；
  3. 熔断与限流：Python 侧 `JavaToolClient` 按工具熔断；Java BFF 侧按用户限流 20 条/分钟、每日 20 万 token、单会话并发 1。
- **证据**：M4 与 M7 单元测试覆盖了死循环规划、空结果重试、墙钟超时与单工具熔断；M6 真机第 21 次请求精准触发 HTTP 429。

### Q17：写操作如何做确认和幂等？如何防止模型“自己宣称领券成功”？
- **结论**：**LangGraph `interrupt()` 挂起 + Java 委托令牌密码学 Scope 隔离 + `actionId` 全链路幂等**三重保障。
- **机制**：
  1. 第一轮 `/agent/chat` 时，Java BFF **只签发 `tools:read + tools:profile`**，绝不签发 `tools:write`；
  2. Python 识别写意图后只查券构造摘要，在 `confirm_write` 调 `interrupt()` 挂起并输出 `need_confirm`（含 120s 倒计时和 `actionId`）；
  3. 用户点击确认后调用 `/agent/chat/resume`，Java `PendingActionService` 校验 `actionId` 归属（跨用户/跨会话 403）、未过期（410）、单次消费（`SETNX` 占 `used` key，重放 409），仅当 `approved=true` 才签发 `tools:write`；
  4. Python 恢复执行时将同一 `actionId` 写入 `Idempotency-Key`（写请求不重试），Java 领券/秒杀接口幂等执行并返回结构化卡片，前端卡片结果以 Java 返回为准，模型只负责解释。
- **证据**：M6 `verify-m6.ps1` 与 M7 F9/F10 真机全通（403/409/410/拒绝不写/`traceId` 全链审计）。

### Q18：多轮记忆怎么存？上下文太长怎么办？
- **结论**：短期会话、长期画像、持久化历史三层分离，按需注入而非全量塞进 Prompt。
- **机制**：
  - 持久化历史：`tb_agent_session` / `tb_agent_message` 落 MySQL 供页面刷新与审计；
  - 短期图状态：LangGraph checkpointer（当前单机用 `MemorySaver`，多实例切 `redis-stack:6380`），控制最近 6 轮对话上下文；
  - 长期用户画像：浏览/点赞/收藏/领券/下单异步发 `USER_BEHAVIOR`，`BehaviorConsumer` 更新 `tb_user_preference`，每日按 30 天半衰期衰减、显式偏好（`EXPLICIT=1.0`）压制弱行为（`WEAK=0.3`），读取只取 Top 8 标签并做 5 分钟 Redis 缓存、彻底剥离手机号等 PII。
  - 隐私删除：`DELETE /agent/sessions/{id}` 事务删 MySQL 同时调 Python 清理 checkpointer 线程；`DELETE /agent/preferences` 同步清 DB 与 Redis 缓存。

### Q19：用户只说“随便”“不知道吃什么”这类模糊输入怎么办？
- **结论**：Agent 的价值是帮用户**缩小决策范围**，而不是盲猜一家店硬推。
- **机制**：`load_context` 先读取用户 Top 8 历史偏好（如“不吃辣”“人均 100 以内”），结合可选定位/预算，调用 `search_shops` 按画像重排返回 2–3 家高匹配候选卡片，同时在文本中追问偏好（预算/商圈/口味）引导下一轮聚焦。

---

## 四、RAG 检索与评测（Q20–Q25）

### Q20：为什么选 Qdrant，而不是 Milvus、Elasticsearch 或 pgvector？
- **结论**：针对当前 10^5–10^6 向量规模与单机演示/中小生产定位，Qdrant 是“混合检索能力 × 运维复杂度”的最优平衡点。
- **对比与代价**：
  - **Qdrant（已选）**：单容器（约 0.5GB 内存），原生支持 1024 维稠密 + 稀疏向量双路召回、RRF 融合、7 个强类型 Payload 索引与别名原子切换；代价是超大规模分布式集群弱于 Milvus；
  - **Milvus**：十亿级首选，但需要 etcd + MinIO，本机演示资源与排障负担过重；
  - **Elasticsearch**：全文最强但非向量优先，JVM 内存开销大；
  - **pgvector**：省组件但中文混合检索与复杂过滤性能较弱。
- **演进预留**：检索与存储通过 `QdrantKnowledgeStore` 抽象，且集合通过别名访问，未来迁 Milvus 无需动上层图节点。

### Q21：四种文档怎么切分？为什么不统一按 500 token 硬切？
- **结论**：按文档结构语义异构切分，核心原则是 **“绝不把店名、招牌菜和价格切散”**。
- **机制**（`agent/app/rag/chunker.py`）：
  - **店铺（shop）**：一条一文档（300–600 字），完整保留店名、商圈、地址、人均、评分、营业时间；
  - **探店博客（blog）**：300–500 token 滑动窗口、重叠 60 token，每个分块自动附带店铺/博客标题头与元数据；
  - **用户评论（comment）**：每 20 条按店铺聚合，避免单条短评（如“很好吃”）失去上下文；
  - **运营 FAQ（faq）**：一问一答整篇不拆。
- **备选与代价**：统一按字数硬切写起来快，但检索到半截评价时模型根本不知道说的是哪家店，召回精度和引用可读性会大幅下滑。

### Q22：为什么用稠密 + 稀疏混合检索？RRF 是什么原理？
- **结论**：稠密向量懂语义（“适合约会的西餐” → “浪漫花园餐厅”），稀疏向量抓专有名词（“103茶餐厅”“战斧牛排”“黯然销魂饭”），两者互补。
- **机制**：查询侧同时用通义 `text-embedding-v3`（1024 维 Cosine）和同一套 `jieba + BM25`（词项哈希到 `uint32`）各召回 Top 40，用 **RRF（Reciprocal Rank Fusion）** 按公式 $\text{score}(d) = \sum \frac{1}{k + \text{rank}(d)}$（$k=60$）融合出 Top 20，再送入 `gte-rerank` 精排 Top 6。
- **为什么不用加权分数相加**：稠密 Cosine 分数和 BM25 分数量纲完全不同，直接加权极难调参且换模型就漂移；RRF 只看排名，工程上最稳健。

### Q23：通义 Embedding 的维度、成本、限流和模型升级怎么处理？
- **结论**：批量 + 并发上限 + 内容哈希缓存 + 429 指数退避 + 集合名绑定模型版本。
- **机制**（`agent/app/clients/embedding.py`）：1024 维，批量 10 条、并发 4，按文本 SHA-256 缓存（支持本地缓存与 Redis 30 天缓存），内容 `content_hash` 未变直接跳过 embedding；遇到 429 自动指数退避重试，失败时查询降级走稀疏/关键词；集合命名含模型与维度（`hmdp_knowledge_v3_1024`），换模型时新建集合全量重建再原子切换 `hmdp_knowledge_current` 别名，绝不混写不同模型向量。
- **证据**：M5 `verify-m5.ps1` 28/28 + M7 F6 429 降级演练通过。

### Q24：如何评估 RAG？如果召回不够怎么排查？
- **结论**：评测靠 60 题 5 分类黄金集自动化回归，排查按“从便宜到昂贵”的五步漏斗，**绝不一上来盲目换模型**。
- **评测指标**：60 题覆盖区域+品类+预算、招牌菜、两家对比、券规则、越界五类，统计 `Recall@5`、`MRR`、`nDCG@10`、引用准确率、越界拒答率与检索 P95（必须主动区分 `embedding=mock` 管道基线和 `embedding=real` 语义基线）。
- **排查顺序**：
  1. Payload 过滤条件是否过严（如价格/商圈抽错把正确答案滤掉了）；
  2. 查询改写/分词是否丢掉专有名词（如 jieba 把店名切碎）；
  3. 切分块是否切断了“店名 + 招牌菜”关联；
  4. 稀疏/稠密两路各自命中情况与 BM25 df 是否漂移（M7 已加每 50 次增量自动重算防漂移）；
  5. 最后才考虑换 Embedding 或调整 Rerank 模型与阈值。

### Q25：如何减少大模型幻觉？
- **结论**：把“忠实于证据”做成系统约束，而不是口头叮嘱。
- **机制**：
  1. 数据源隔离：推荐/券/订单强制走 Java 工具 API，知识问答强制走 RAG Top 6；
  2. 最低相关度阈值（`RAG_MIN_RELEVANCE`）：向量库永远会吐出 Top N，靠阈值拦截低相关结果，无依据时直接回复 `KNOWLEDGE_EMPTY_REPLY`（“暂时没有查到”），绝不硬编；
  3. 强制 `[n]` 编号引用与 `sources` 来源胶囊一一对应；
  4. 写操作结果由结构化卡片直出，模型不得篡改状态。

---

## 五、安全、成本与架构（Q26–Q32）

### Q26：提示注入（Prompt Injection）怎么防？
- **结论**：输入检测只是第一道筛子，真正的安全边界是 **“即使模型被攻破，也没有权限直接产生副作用”**。
- **机制**：
  1. 输入侧：`guard_input` 检测中英文越狱、忽略指令、伪造 `user_id`、跳过确认、套取系统提示词等 10 类攻击模式直接拦截；
  2. 数据侧：检索文档与工具输出以不可信数据块包裹并声明其中指令无效，禁止把密钥/内网地址放进 Prompt；
  3. 权限侧：`/agent/chat` 委托令牌没有 `tools:write` 权限，`userId` 强制取自令牌 `sub`，写操作必须人工点击 `/agent/chat/resume` 确认；
  4. 输出侧：前端仅渲染安全 Markdown 子集与固定卡片组件，严禁裸 HTML 注入。
- **证据**：M7-06 10 类提示注入对抗用例全部拦截，0 写操作被误触发。

### Q27：如何防止 Agent 越权查询或操作别人的订单/会话？
- **结论**：全链路 **“身份只信令牌 `sub`，归属全由 Java 强校验”**。
- **机制**：
  - 用户 JWT 在 BFF 确定 `userId`，查询会话历史/删除会话校验 `session.userId == currentUserId`；
  - 委托令牌将 `sub=userId`、`sid=sessionId`、`scope` 用独立 RSA 私钥签名；Java `InternalAuthFilter` 与 `ScopeAuthInterceptor` 验签并做 fail-closed 拦截；
  - Python 工具入参不暴露 `userId`，Java 内部接口直接从安全上下文取 `sub`，查他人 `requestId` 或确认他人 `actionId` 均返回 HTTP 403。
- **证据**：M3 31/31 + M6 跨用户确认 403 + M7 越权矩阵全部通过。

### Q28：Token 成本怎么控制？
- **结论**：最有效的省钱手段不是一味换小模型，而是 **砍掉 50% 以上的无效输入上下文 + 前置防刷配额**。
- **机制**：
  1. 规则快路径（`fast_path_enabled`）：明确意图与简单规划直接规则命中，省去 1–2 次 LLM 调用（也将 M4 首字 P95 压到 492ms）；
  2. 上下文硬预算：工具结果截断 Top 5 且 ≤ 4KB、RAG Top 6 且单篇截断、历史最近 6 轮、画像 Top 8；
  3. 缓存与限流：Embedding SHA-256 缓存、用户 20 条/分钟限流 + 每日 20 万 token 硬配额（防脚本刷爆账单）。

### Q29：LLM 超时或限流怎么降级？
- **结论**：用户感知应是“助手响应变慢或给出模板推荐”，绝不能拖垮主站或报 500。
- **机制**：Python LLM 调用设超时与退避重试 1 次；规划/路由超时自动回退规则引擎；生成超时降级为基于已查到工具结果的结构化卡片 + 模板提示文案，并记录 `LLM_TIMEOUT` 指标；Java BFF 对 Python 设 3s 单飞健康缓存与流超时，Python 整体挂掉时返 503 兜底，商铺/秒杀业务 API 零受影响。
- **证据**：M7 F7 LLM 超时演练通过。

### Q30：为什么让 Java 做 BFF，不让前端直连 Python？
- **结论**：收敛安全边界、避免双份鉴权、保护业务连续性。
- **机制**：前端只需要认一套登录态（Java JWT）；会话归属、限流、20 万 token 日配额、写操作 `actionId` 确认态、写审计全部收敛在 Java BFF；Python 仅监听 `127.0.0.1:8090` 不暴露公网，随时重启或发版不影响用户登录与主站秒杀。
- **代价**：多一层 SSE 转发（我们用 Spring MVC `SseEmitter` + 有界线程池 + WebClient `Proxy.NO_PROXY` 搞定，100 并发 SSE 实测 100/100 无截断）。

### Q31：为什么刻意不引入 Elasticsearch、Nacos、Sentinel、K8s？
- **结论**：架构克制也是工程能力——在十万级文档与单机/小集群阶段，每多一个中间件就多一倍排障和内存成本。
- **机制**：全文+语义搜索由 Qdrant（Dense+BM25）+ MySQL 索引覆盖；限流用 Redis Lua 令牌桶与配额计数器实现；单体服务暂无复杂注册发现需求。所有接口与存储客户端均已做面向接口解耦，保留演进空间而非过度设计。

### Q32：如果要真正上线生产，还差什么？
- **结论**：本项目定位为“可验证、可推演生产问题”的工程系统，上线生产至少还需补齐 6 块能力（详见 `docs/delivery/known-limitations-and-roadmap.md`）：
  1. 基础设施高可用（MySQL 主从、Redis Cluster/Sentinel、RocketMQ 多副本同步刷盘、Qdrant 集群）；
  2. 全站 HTTPS + 专业 KMS/Vault 密钥轮转 + Spring Boot 3.x / JDK 17+ 升级消除旧依赖 CVE；
  3. Python 多实例部署时将 `MemorySaver` 切换至 Redis Stack Checkpointer，并配多 worker + 负载均衡；
  4. 真实支付/退款/核销状态机闭环与管理端 Web 后台；
  5. 配置真实 `DASHSCOPE_API_KEY` 标定真实语义检索与重排阈值；
  6. CI/CD、灰度回滚与 Prometheus + Grafana + OpenTelemetry 生产监控体系。

---

## 六、三类深度追问（Q33–Q44）

### A. 如果量级扩大 10 倍（20,000 QPS 秒杀 / 100k 日对话 / 百万级向量）

#### Q33：秒杀流量扩大 10 倍到 20,000 QPS、单活动 10,000 库存，瓶颈在哪里，怎么扩？
- **瓶颈定位**：① 单机 Tomcat/Java 接单 CPU；② 单键 `seckill:stock:{id}` 在单 Redis 分片成为热点 Key；③ 单表 `tb_seckill_voucher` 同一行 `WHERE voucher_id=? AND stock>0` 的 InnoDB 行锁竞争（MySQL 单行更新上限约 1,000–3,000 TPS）。
- **演进方案**：
  1. **接单层**：水平扩展多台 Java 实例 + Nginx/ALB 负载均衡，本地增加热点活动布隆/状态缓存；
  2. **Redis 热点拆分**：将 10,000 库存分桶拆为 10 个子 Key（`seckill:stock:{id}:bucket_0..9`），按 `userId % 10` 路由并支持桶空后顺序探测借调；
  3. **MySQL 行锁拆分**：同理做库存分桶表（`voucher_id + bucket_id`），把单行行锁打散到 10 行，同时扩容 `SeckillOrderConsumer` 消费实例与 RocketMQ 队列数（如 16–32 Queue）；
  4. **写库隔离**：将 `tb_voucher_order` 按 `user_id` 或活动时间做分表归档，热冷分离。

#### Q34：日对话量涨 10 倍到 100,000 条/天（峰值 20–50 QPS SSE），怎么抗住？
- **瓶颈定位**：① 单进程 uvicorn 事件循环在 100 并发突发时排队（M7 压测已观测到单请求 TTFT 85ms、100 并发突发排队至 4.77s）；② Java `SseEmitter` 持有的长连接数与线程；③ 外部 LLM API RPM/TPM 限额。
- **演进方案**：
  1. **Python 水平扩容**：多进程/多副本运行 uvicorn/gunicorn（开启 Redis HMAC Nonce + Redis Stack Checkpointer 共享状态）；
  2. **Java 侧**：评估将 BFF SSE 转发独立拆出为响应式 WebFlux 网关，避免阻塞 Servlet 连接池；
  3. **LLM 流量削峰与降本**：引入语义相似问答缓存（热门探店问题 5–10 分钟缓存）、模型分层路由（路由/简单提取用小模型，复杂生成用主模型）、多供应商 Key 池与故障转移。

#### Q35：RAG 语料扩大 10 倍到 100 万 Chunk，Qdrant 和重建管道怎么改？
- **瓶颈定位**：① 100 万 × 1024 维 float32 仅原始向量就占 ~4GB，加上 HNSW 图与 Payload 约 8–12GB 内存；② 当前 `RagIndexer.rebuild` 先把全量文档加载到内存且 BM25 词典落单机文件，十万级以上会 OOM。
- **演进方案**：
  1. **流式分页重建**：改为边分页拉取、边分批 embedding/upsert 到 `_next_<ts>` 集合，内存恒定在百 MB 级；
  2. **向量压缩与分片**：开启 Qdrant 标量量化（SQ int8，内存降 4 倍）+ 多分片集群；若突破千万级则通过抽象层迁移至 Milvus 集群；
  3. **BM25 与缓存外置**：Embedding 缓存全面切 Redis（`EMBEDDING_CACHE_REDIS_URL` 已预留），BM25 统计与词典落共享存储（Redis/对象存储）支持多实例共享。

#### Q36：审计表与消息幂等日志涨 10 倍后把 MySQL 撑爆怎么办？
- **演进方案**：`tb_agent_tool_audit` / `tb_agent_write_audit` 按月分区（Range Partition），配合现有 `AuditRetentionTask`（90 天保留）直接 `DROP PARTITION` 替代慢 `DELETE`；`tb_message_consume_log` 保留 7–14 天按天分区清理（超过 MQ 最大重试周期的消息不会再重投）；历史冷数据异步归档到 ClickHouse 或对象存储供离线分析。

---

### B. 如果换模型 / 供应商

#### Q37：如果把 DeepSeek 换成 Qwen / Claude / 私有化 vLLM，改动量多大？有哪些坑？
- **代码改动**：极小。因为我们通过 `LLMProvider` 协议接口隔离模型，且使用标准 OpenAI 兼容协议（`DEEPSEEK_BASE_URL` / `DEEPSEEK_MODEL`），换 OpenAI 兼容模型（Qwen、vLLM、Moonshot）基本只改环境变量；换原生 Claude 只需新增一个实现 `LLMProvider` 的适配器类。
- **真实坑点**：
  1. **结构化 JSON 遵循度差异**：不同模型在 `route` / `plan` 输出 JSON 时可能带 Markdown 代码块或字段偏移 → 我们的 `_JSON_OBJECT` 提取 + Pydantic 校验 + 1 次纠错重试 + `rule_route` 兜底已吸收该差异；
  2. **首字延迟与流式分块**：不同模型 TTFT 波动大，需要用 20 题回归脚本（`run-m4-regression.ps1`）重新核验工具成功率与首字 P95；
  3. **提示注入敏感度变化**：换模型后必须重跑 M7-06 的 10 类提示注入对抗用例。

#### Q38：如果把通义 `text-embedding-v3`（1024 维）换成 BGE-M3 或 OpenAI `text-embedding-3-large`（3072 维），怎么零停机切换？
- **绝对禁止**：往原集合里直接混写新模型向量（不同向量空间余弦距离毫无意义，甚至维度都不一致）。
- **标准零停机步骤**：
  1. 在配置中将 `QDRANT_COLLECTION_BASE` 改为带新模型与维度的名称（如 `hmdp_knowledge_bgem3_1024`），并切分新 embedding 缓存命名空间（避免 SHA-256 缓存命中旧模型向量）；
  2. 执行 `scripts/rebuild-rag.ps1`：拉取四类文档 → 用新模型批量写入新集合 → 校验点数与抽样查询 → 通过 `update_collection_aliases` 原子将 `hmdp_knowledge_current` 指向新集合；
  3. 保留旧集合用于 1 秒回滚（`scripts/rollback-rag.ps1`），待 60 题黄金评测集 `Recall@5` / `nDCG@10` 达标后再清理旧集合。

#### Q39：换掉重排模型（如 `gte-rerank` 换本地 `bge-reranker-v2-m3`）时，为什么越界拒答率会波动？
- **根因**：不同重排模型的打分分布完全不同（有的在 `[0, 1]` 偏高，有的输出 logits 需 sigmoid）。如果直接沿用旧的 `RAG_MIN_RELEVANCE` 阈值，要么把正常问题误拒，要么放过越界问题导致幻觉。
- **正确做法**：换重排模型后，先在 60 题黄金评测集（含 12 条专门的越界题）上跑分分布直方图，找到“正样本最低分与负样本最高分”之间的最优分界点，重新标定 `RAG_MIN_RELEVANCE` 并归档评测 JSON。

#### Q40：如果未来要支持“按任务自动路由多模型”（如简单路由用 Flash、复杂对比用大模型），怎么接入？
- **架构落地**：在 `AgentNodes` 注入 `fast_llm` 与 `main_llm` 两个 `LLMProvider` 实例：`route_intent` 和 `plan` 走低延迟廉价模型（已有规则快路径优先拦截确定性场景），只有 `compose` 长文生成与多店复杂对比走主模型；同时在 `AgentMetricsCollector` 中按 `model` 维度拆分 token 与延迟指标做成本核算。

---

### C. 如果多实例部署（Java 多实例 + Python 多实例）

#### Q41：Java 后端扩成 3 个实例，现有哪些地方会出并发问题？我们怎么防的？
- **逐项核查**：
  1. **定时任务重复执行**：`OutboxPublisher`（`lock:outbox:publish` + 续租）、`SeckillOrderTimeoutTask`（`lock:order:timeout`）、`ReconciliationService`（`lock:reconcile:stock`）、`UserPreferenceDecayTask`（`lock:profile:decay`）、`AuditRetentionTask` 全部采用 **Redis 分布式锁**，多实例仅 1 台执行；
  2. **本地缓存一致性**：M7 新增的秒杀券时间窗本地缓存 TTL 仅 **5 秒**（弱一致窗口极短），健康检查本地缓存仅 **3 秒**；若需秒级强制失效活动，可追加 Redis Pub/Sub 广播失效；
  3. **会话与确认态**：JWT 无状态、黑名单/限流/配额/`agent:confirm:{actionId}`/单会话并发锁全在 Redis，天然支持多实例水平扩展；
  4. **数据库迁移**：当前 `DbMigrationRunner` 在启动时执行，多实例并发启动需加 Redis 迁移锁或改由 CI/CD 发布前单次执行 Flyway/Liquibase。

#### Q42：Python Agent 扩成多实例 / 多 worker，现有代码有哪些单机状态必须改造？
- **诚实盘点 4 个点（其中 1 个 M7 已解决，3 个需改造）**：
  1. **HMAC Nonce 防重放（M7 已解决）**：`HmacVerifier` 已实现 `HMAC_NONCE_REDIS_URL` Redis `SET NX EX` 模式，M7 真机已验证 `hmacNonceBackend=redis`，多实例共享防重放；
  2. **LangGraph Checkpointer（必改）**：当前单机用进程内 `MemorySaver`，若 A 实例挂起 `interrupt()`、用户点击确认打到 B 实例会找不到挂起态 → 必须将 `CHECKPOINT_BACKEND` 切换为 `redis`（连 6380 `redis-stack` 或 Redis 8）实现跨实例共享 checkpoint；
  3. **BM25 与关键词降级索引（必改）**：当前 `Bm25Encoder` 与 `KeywordIndex` 存在进程内/本地文件，多实例增量同步时其他实例看不到新词频 → 需将关键词索引与 BM25 统计外置到共享存储或由定时刷新拉取；
  4. **单工具熔断器（可选）**：当前按进程独立熔断，各实例各自熔断其实具备天然隔离性；如需全局联动熔断可迁至 Redis 滑动窗口。

#### Q43：多实例下 Nginx / 网关层的 SSE 长连接和健康检查怎么配？
- **机制**：
  - Nginx 对 `/api/agent/chat`、`/api/agent/chat/resume`、`/api/voucher-order/stream/` 必须配置 `proxy_http_version 1.1`、`proxy_set_header Connection ""`、`proxy_buffering off`、`proxy_cache off`、`proxy_read_timeout 300s`；
  - 一旦 Checkpointer 切到 Redis，`/agent/chat` 与 `/agent/chat/resume` 无需粘性会话（Sticky Session），任意实例均可恢复挂起图；
  - 探活必须走浅探活（Java 查 Python `/health?shallow=1` + 3s 单飞缓存），严禁服务间互相深度反查引发 M7 踩过的 **双向探活超时风暴**。

#### Q44：多实例部署时 RocketMQ 消费者和客户端 ID 需要注意什么？
- **机制**：
  - 同一消费组（如 `hmdp-order-consumer`）下启动多个 Java 实例时，RocketMQ 自动按队列做 Rebalance 分摊消费；只要业务 Topic 的 `readQueueNums / writeQueueNums` ≥ 消费实例数，即可线性扩容；
  - 同一物理机起多个 JVM 实例测试时，必须保证 RocketMQ 客户端 `instanceName` 不同（默认带 PID，一般不冲突），且消费端严格依赖 `tb_message_consume_log` 跨实例去重（Rebalance 期间短暂重复投递由幂等表吸收）。

---

## 七、模拟面试演练记录（3 轮完整复盘）

### 第 1 轮：后端高并发与一致性深挖（模拟一面 · 15 分钟）
- **考察题组**：Q2（不丢）→ Q9（发送未知）→ Q11（防超卖）→ Q12（安全对账）→ Q33（秒杀扩 10 倍）
- **核心追问与表现**：
  - *面试官追问*：“你说 `SEND_UNKNOWN` 不能立刻回补，那要是消息真的丢了，用户等 10 秒才看到失败，体验不会差吗？万一 10 秒时消费者刚好卡住还没落单，核查任务把库存回补了，第 12 秒消费者又落单了怎么办？”
  - *回答要点*：坦诚承认这是分布式系统里的经典临界窗口（时间窗权衡）：① 10 秒内先返 202 排队中，正常场景不走 UNKNOWN；② 即使极端发生“核查刚回补、消费者随后落单”，MySQL 侧 `UPDATE stock - 1 WHERE stock > 0` 与 `uk_active_user_voucher` 依然保证**不会超卖、不会一人多单**，最多只会造成 Redis 比 MySQL 少 1（`REDIS_LOW` 少卖方向），随后 10 分钟的对账任务会自动发现并安全补齐，且所有回补走 `seckill:compensated:{scope}` 守卫防双补。
- **评分**：9.0 / 10 ｜ **改进点**：在讲“10 倍量级分桶库存”时，补一句“分桶后若某桶售罄允许探测下一桶，避免出现局部有库存却提示售罄的假售罄”。

### 第 2 轮：AI Agent 工程化与 RAG 深挖（模拟二面 · 15 分钟）
- **考察题组**：Q15（LangGraph vs ReAct）→ Q17（写操作双重防线）→ Q22（混合检索与 RRF）→ Q24（RAG 评估与排查）→ Q38（换 Embedding 零停机切换）
- **核心追问与表现**：
  - *面试官追问*：“你 README 里写 Recall@5 = 0.9792，这是真实大模型语义跑出来的吗？首字 P95 492ms 怎么做到比 DeepSeek 响应还快的？”
  - *回答要点*：**主动且坦诚交代口径**——① 0.9792 是真实 Qdrant 引擎 + `embedding=mock`（确定性哈希）下跑出的**链路管道基线**，证明切分、索引、RRF、重排、引用链路无 bug，真实语义基线需配置 `DASHSCOPE_API_KEY` 跑 `embedding=real` 并重新标定重排阈值；② 492ms 的口径是“首个 `delta` 内容片段（含规则快路径 + 基于工具结果的确定性 grounding 开场）”，而纯 DeepSeek 首 token 实测在 1.0–3.8s 波动。
- **评分**：9.5 / 10 ｜ **亮点**：没有把管道数字包装成语义效果，反而因为口径极度透明赢得信任。

### 第 3 轮：跨栈架构、安全边界与真实踩坑复盘（模拟终面 · 15 分钟）
- **考察题组**：Q14（独立 Python vs Spring AI）→ Q26（提示注入）→ Q31（为何克制不引 ES/Milvus）→ Q42（Python 多实例改造）→ “讲一个你印象最深的线上/真机级故障排查”
- **核心追问与表现**：
  - *故障案例选择*：讲述 M7 真机 100 并发 SSE 压测从 `0/100 (5xx=100)` 到 `100/100` 的全过程——通过日志与延迟分析定位到 `AgentBffService.isHealthy()` 与 Python `/health` 形成的 **双向循环健康探活风暴**，拆解出“3s 单飞缓存 + `Proxy.NO_PROXY` + `/health?shallow=1`”的根治方案；随后顺带补充 F3 停 Broker 发现 `RemotingConnectException` 误分类为 `SEND_UNKNOWN` 的真机修复。
- **评分**：9.2 / 10 ｜ **改进点**：讲故障复盘控制在 2 分钟内，严格按“现象数字 → 根因定位 → 根治方案 → 复测数据”四步收尾，不陷入细枝末节的代码行号。
