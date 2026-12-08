# 2026-12-01 生产级 WebClient 连接池与高并发容错 - 开发日志

> 今日主题：配置生产级 Reactor Netty 连接池（WebClientAutoConfiguration 三 Bean），理解"连接"的 TCP 本质与流式场景容量公式，梳理高并发五层防线，并讲解 SSE 心跳保活（attachKeepAlivePing）与退避重试（executeWithRetry）。伴随四轮费曼复述与修正。

## 一、业务介绍

### 1.1 当天完成的模块

| 模块 | 内容 | 产出 |
| :--- | :--- | :--- |
| ConnectionProvider | agentLlmConnectionProvider：maxConnections 500 / 排队 1000 / 超时 15s / 空闲 45s / 寿命 5min / 后台清理 30s / metrics | 连接池 Bean |
| HttpClient | agentLlmHttpClient：SO_KEEPALIVE / TCP_NODELAY / 握手 10s / 读 120s / 写 30s / gzip | 底层管道 Bean |
| WebClient.Builder | customWebClientBuilder：@Primary 全局注入 + maxInMemorySize 16MB | 应用层 Bean |
| ReactiveStreamUtils | attachKeepAlivePing（SSE 心跳）+ executeWithRetry（429/502/503/504 退避重试） | 容错工具类 |
| 高并发架构理论 | 利特尔法则 / 五层防线 / 容量公式 | 理论梳理 |

### 1.2 产出文件全景图

```
src/main/java/com/szb/agent/admin/
├── config/
│   └── WebClientAutoConfiguration.java      # 连接池三 Bean（83 行）
├── util/
│   └── ReactiveStreamUtils.java             # 心跳保活 + 退避重试（66 行）
└── service/impl/
    └── AiChatMessageServiceImpl.java        # L882 attachKeepAlivePing 接入 SSE 主链路
```

### 1.3 连接池参数全景（14 项）

| 层 | 参数 | 取值 | 依据 |
| :--- | :--- | :--- | :--- |
| 池 | maxConnections | 500 | 并发流式请求峰值（每流独占一线）+ 上游配额取小 |
| 池 | pendingAcquireMaxCount | 1000 | maxConnections 的 1~2 倍，缓冲突发 |
| 池 | pendingAcquireTimeout | 15s | 排队最长等待，超时快速失败 |
| 池 | maxIdleTime | 45s | 躲云厂商 NAT 网关 60s 静默掐断 |
| 池 | maxLifeTime | 5min | 强制轮换刷新 DNS + 防泄漏 |
| 池 | evictInBackground | 30s | 清理轮询间隔，必须 < maxIdleTime |
| 池 | metrics | true | 监控池子水位，调参依据来源 |
| 管道 | SO_KEEPALIVE | true | TCP 保活探针 |
| 管道 | TCP_NODELAY | true | 禁 Nagle，SSE 逐 token 低延迟 |
| 管道 | CONNECT_TIMEOUT | 10s | 握手纯网络动作，快速失败 |
| 管道 | ReadTimeout | 120s | LLM 长响应保护，防半死无限等 |
| 管道 | WriteTimeout | 30s | prompt 写不出去必报错 |
| 管道 | compress | true | gzip 省带宽 |
| 应用 | maxInMemorySize | 16MB | 默认仅 256KB，防 DataBufferLimitException |

## 二、业务流程

### 2.1 连接池借还流程（流式 vs 非流式）

```
非流式：借线 ─── 发请求 ─── 收响应 ─── 还线     （毫秒级，线秒借秒还）
流式：  借线 ─── 发请求 ─── [token1][token2]...[tokenN] ─── 还线
                           ↑—————— 持续占用几分钟 ——————↑
```

**核心容量公式：流不结束，连接不归还；并发流式请求上限 = maxConnections。**

### 2.2 1000 个并发流式用户的完整剧本

配置 maxConnections=500 / 排队 1000 / 超时 15s：

```
第 1~500 个     → 借到线，正常流式（每人占线几分钟）
第 501~1000 个  → 进排队队列，15 秒倒计时
第 1001+ 个     → 队列满 → 立即快速失败
15 秒后……
第 501~1000 个  → 前 500 人还在流式，无线路归还 → 全部超时失败
```

**排队对流式场景名存实亡**：线一占几分钟，15 秒内根本没线归还。排队的真正价值只在短流尖峰与混合流量（非流式快线）里捡线。**闸门宽度必须按真实并发流式峰值定，不能靠排队兜底。**

### 2.3 SSE 心跳保活（attachKeepAlivePing）

```
时间轴：─ token1 ─ token2 ─ [15s 静默] ─ ping(空content) ─ [15s] ─ ping ─ token3 ─ ... ─ complete
```

实现拆解（ReactiveStreamUtils L28-34）：

```
① publish(shared -> ...)   共享流：上游只订阅一次（避免 LLM 被调两次）
② Flux.interval(15s)       定时器：每 15 秒滴答
   .map(pingSupplier.get)  滴答 → 空 content 心跳帧
③ takeUntilOther(...)      业务流结束 → 心跳跟着停（防资源泄漏）
④ Flux.merge              业务流 + 心跳流合并输出
```

### 2.4 高并发五层防线

```
① 网关限流（Nginx/APISIX 令牌桶集中限流）
   统一入口削峰，集中控制总阈值
② 负载均衡 + 水平扩容
   容量 = 实例数 × 单机池上限，线性扩展
③ 实例内熔断 + 降级（Sentinel/Resilience4j）
   熔断器：错误率/慢调用超阈值 → 断路快速失败；降级：返回兜底方案
④ 连接池资源隔离（WebClientAutoConfiguration）
   复用握手、闸门、排队、快速失败——守单机最后一道关
⑤ 上游配额（LLM 供应商）
   并发连接配额 + QPS 限流——真天花板
```

## 三、重要 API / 知识点讲解

### 3.1 TCP 连接的本质

- **位置**：应用层 HTTP 之下、网络层 IP 之上的传输层虚拟电路；
- **标识**：四元组 (源IP:源端口, 目标IP:目标端口)；
- **生命周期**：三次握手（拨号接通）→ 数据传输（通话）→ 四次挥手（挂断）；
- **代码化身**：JDK 是 SocketChannel，Reactor Netty 是 Channel 对象，操作系统是一个文件描述符（fd）；
- **连接 vs 请求**：一条连接上可以跑多个请求（HTTP/1.1 keep-alive / HTTP/2 多路复用）——打完一通电话不挂线，下个请求接着用同一根线。

**电话线类比**：连接 = 拉好的电话线；请求 = 一次通话；连接池 = 预拉好的一捆线；流式对话 = 长时间占线通话。

### 3.2 连接池的三大使命（不是什么都能解决）

| 使命 | 内容 | 边界 |
| :--- | :--- | :--- |
| 复用 | 线建好还池，下个请求零握手 | 省握手开销，不省连接数 |
| 闸门 | maxConnections 限死活跃连接数，洪峰不崩 | 不能让 500 线服务 1000 流 |
| 有序拒绝 | 排队 + 超时快速失败 | 把"耗尽崩溃"变成"优雅说不" |

**推演法**：没有连接池时，洪峰下每请求新建连接 → fd 无限消耗 → 系统崩溃；有池后超出即排队/报错——优雅降级而不是雪崩。

### 3.3 利特尔法则（容量算账）

```
并发连接数 = QPS × 平均流时长

非流式 100ms：10000 QPS × 0.1s = 1000 并发连接——单机可扛
流式 60 秒：  10000 QPS × 60s  = 60 万并发连接——分布式问题
```

### 3.4 两个方向的"静默掐断"防御（今日最佳串联）

| 方向 | 链路 | 静默风险 | 防御手段 |
| :--- | :--- | :--- | :--- |
| 出站 | 你的服务 → LLM 供应商 | 云 NAT 网关 60s 掐断闲置连接 | 连接池 maxIdleTime(45s)：闲置线主动回收，永不借出半死线 |
| 入站 | 后端 → 前端浏览器 | Nginx/SLB 60s 掐断闲置流 | SSE 心跳 15s：活跃流持续发空包，永不触发闲置判定 |

**池子靠回收重建，流靠心跳保活**——同一问题两个方向两种解法。

### 3.5 executeWithRetry 退避重试（容错第三件套）

```java
Retry.backoff(3, Duration.ofSeconds(2))     // 最多 3 次，起步 2 秒
    .maxBackoff(Duration.ofSeconds(10))     // 退避上限 10 秒
    .jitter(0.5)                            // ±50% 抖动，防惊群效应
    .filter(429 || 502 || 503 || 504)       // 只重试限流与临时不可用
```

**抖动（jitter）的意义**：大量客户端同时退避重试会在同一时刻再次打爆服务（惊群效应），随机抖动把重试时间打散。

### 3.6 熔断 vs 降级（概念辨析）

- **熔断是开关**：统计错误率/慢调用，超阈值"打开"断路器，快速失败不再调下游；
- **降级是行为**：熔断（或异常）后返回兜底方案。项目现成例子：AiGraphEngine 调大模型失败 → 返回"模拟执行结果"；
- **令牌桶的位置**：一般放网关做集中限流（统一阈值）；实例层用信号量/连接池做资源隔离。每实例各自令牌桶会导致总限流 = 实例数 × 单实例阈值，规则难统一。

## 四、经验总结

### 4.1 可复用经验

1. **流式容量公式**：并发流式请求上限 = maxConnections，配池子先估并发流峰值，再与上游供应商配额取小。
2. **云上必配 maxIdleTime**：小于 NAT 网关静默掐断时间（60s → 45s），否则池子里全是半死连接。
3. **流式必开 TCP_NODELAY**：SSE 逐 token 小包，禁 Nagle 保低延迟。
4. **maxInMemorySize 显式调大**：Spring 默认 256KB，大 prompt/文档一超就抛异常。
5. **publish(shared) 单订阅**：多下游消费同一流必须共享，否则上游被订阅多次（SSE 场景 = LLM 重复调用）。
6. **takeUntilOther 防心跳泄漏**：心跳流必须监听业务流结束信号，否则 merge 永不完结。
7. **退避重试加抖动**：只重试 429/502/503/504，加 jitter 防惊群。
8. **监控闭环**：metrics(true) 上仪表盘，池子水位/排队时长是调参的唯一依据。

### 4.2 待修账（承接 11-30）

| 编号 | 位置 | 问题 | 修法 |
| :--- | :--- | :--- | :--- |
| 1 | AiGraphEngine L217 | `&&` 恒 false，AGENT/LLM 分支死代码 | 改 `\|\|` 或拆两分支 |
| 2 | AiGraphEngine L230 | AGENT 分支 replyText 没 put 进 output | 补 `output.put(customOutputKey, replyText)` |
| 3 | AiGraphEngine L245 | resolve(toolName) 被调两次 | 先 resolve 存局部变量 |
| 4 | AiGraphEngine L180 | setVariables(workspace) 中文 key 无效 + 覆盖别名 | 删掉该行 |
| 5 | AiChatMessageServiceImpl L936 | getExecution(graphId) 应传 executionId | 改 getExecution(executionId) |
| 6 | AiGraphEngine 边查询 | 顺序依赖 SQL 无排序返回 | 加 ORDER BY id ASC |

### 4.3 演进方向

1. 验证 LLM 上游是否支持 HTTP/2——一线多流是流式并发连接瓶颈的根本解法；
2. 把 executeWithRetry 接入 sendChatMessageStream 的大模型调用点；
3. 网关层接入限流组件（Nginx limit_req / APISIX 令牌桶），实例层引入 Sentinel 熔断降级；
4. 连接池 metrics 接入 Prometheus + Grafana，按真实水位调 maxConnections。

## 五、费曼复盘记录

### 5.1 连接池理解复述（80 分）

> 原文："每一次我发送请求，那么都会有一次TCP的连接。那么，在传统的这种场景下，连接发请求收响应，然后解除握手，它都是毫秒级的。但是在流式推送的场景下，它可能一个token一个token要持续占用几分钟。那么在高并发的场景下，连接就可能很快会被耗尽，那我们是怎么通过这个连接池去解决这个问题的呢"

点评修正：
- "每一次发送请求都会有一次 TCP 连接"——**关键偏差**：这正是没有池时的低效模式，连接池要消灭的恰恰是它。有池后线建好还池，下一个请求复用同一根线，零握手；
- "解除握手"应为"四次挥手"（关闭连接）；
- 流式长占用、高并发耗尽 ✅ 全对；
- "连接池解决耗尽"——**认知要掰**：池子不能让 500 线服务 1000 流。它解决的是复用、闸门、有序拒绝三件事，容量问题靠扩容/HTTP/2/排队失败。

### 5.2 1000 个并发用户的容量追问

> 原文："那如果我有1000个用户同时发送请求"

讲解要点：
- 1000 并发流式打 500 的池：500 服务、500 排队 15 秒后失败、超出的立即失败；
- 排队对流式名存实亡：线一占几分钟，15 秒内无线路归还；
- 硬约束：maxConnections ≥ 并发流式峰值，且与上游配额取小。

### 5.3 高并发传统方案复述（90 分）

> 原文："按照后端的传统的方案，对可以通过网关限流，然后负载均衡把请求分配到不同的实例上。然后，每个实例我们可以用令牌桶算法进行限流，然后也可以通过降级熔断去返回一些降级操作。然后最后也可以通过这个连接池去去增加增加这个连接的复用啊，然后排队啊，快速失败啊"

点评修正：
- 网关限流 → 负载均衡 → 实例限流 → 熔断降级 → 连接池，骨架完全正确；
- "每个实例用令牌桶"→ 位置问题：令牌桶一般**集中放网关**（统一阈值）；实例层用信号量/连接池做资源隔离；
- "降级熔断"→ 两件事：熔断是开关（错误率超阈值断路），降级是行为（返回兜底方案）；
- 漏两层：水平扩容（容量主力）与上游供应商配额（真天花板）。

### 5.4 SSE 心跳作用追问

> 原文："你能告诉我这个心跳脉冲有什么用吗"

讲解要点：
- 防静默掐断：LLM 思考期流上无数据，Nginx/SLB 按闲置超时（60s）掐断；
- publish(shared) 单订阅（防 LLM 重复调用）、Flux.interval 定时、takeUntilOther 防心跳泄漏、merge 合并；
- 与连接池 maxIdleTime 呼应：出站防 NAT 掐断靠回收重建，入站防代理掐断靠心跳保活。

### 5.5 认知演进链

```
连接 = TCP 电话线（四元组 + fd + 握手成本）
   ↓
流式独占连接 → 容量公式 = maxConnections
   ↓
1000 并发剧本 → 排队对流式名存实亡
   ↓
上万 QPS → 利特尔法则 + 五层防线
   ↓
SSE 心跳 ↔ maxIdleTime → 双向静默掐断防御
   ↓
退避重试 + 熔断降级 + 心跳保活 → 生产级容错三件套
```

## 附：今日关键词速查

| 词 | 一句话 |
| :--- | :--- |
| TCP 连接 | 四元组标识的虚拟电路，代码里是 Channel，系统里是 fd |
| 连接池三使命 | 复用握手、上限闸门、有序拒绝 |
| 容量公式 | 并发流式请求上限 = maxConnections |
| 流式独占 | 流不结束连接不归还 |
| 排队对流式 | 名存实亡——线一占几分钟，15 秒内无线路归还 |
| maxIdleTime 45s | 躲云 NAT 网关 60s 静默掐断，永不借出半死线 |
| maxLifeTime 5min | 强制轮换刷 DNS + 防泄漏 |
| TCP_NODELAY | 禁 Nagle，SSE 逐 token 低延迟 |
| maxInMemorySize | 默认 256KB 太小，调 16MB 防缓冲异常 |
| 利特尔法则 | 并发 = QPS × 平均流时长 |
| 五层防线 | 网关限流 / 负载均衡+扩容 / 熔断降级 / 连接池 / 上游配额 |
| 熔断 vs 降级 | 熔断是开关，降级是行为（兜底方案） |
| 令牌桶位置 | 集中放网关；实例层用信号量/连接池隔离 |
| SSE 心跳 | 15s 空包防 Nginx 60s 闲置掐断 |
| publish(shared) | 共享流单订阅，防 LLM 被调两次 |
| takeUntilOther | 业务流结束心跳跟着停，防泄漏 |
| 退避重试 | 3 次 2s 起步 10s 封顶 + 抖动防惊群，只重试 429/502/503/504 |
| 静默掐断双防御 | 出站 maxIdleTime 回收重建；入站心跳保活 |
