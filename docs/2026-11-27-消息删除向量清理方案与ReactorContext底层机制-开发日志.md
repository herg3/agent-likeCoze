# 2026-11-27 开发日志：消息删除向量清理方案 + Reactor Context 底层机制

> 日期：2026-11-27
> 项目：agent-admin（AI Agent 管理后台）
> 技术栈：Spring Boot 3.5 + Spring AI 1.1.7 + WebFlux + MyBatis-Plus + Qdrant + MySQL
> 主线：今天没有直接改代码，走了两段"深水区"——①把待修账 #12（消息删除不同步清理向量库）的修复方案彻底定稿，其间推翻了自己的一版错误改法；②把 Reactor Context 从"会用"下钻到"引擎怎么做到的"（反向订阅握手机制），形成完整的链式认知。核心产出是方案定稿 + 底层机制心智模型，代码改动待执行。

---

## 一、业务介绍

### 1.1 今日两个主题

| 主题 | 内容 | 产出 |
| :--- | :--- | :--- |
| 账 #12 方案定稿 | 删除聊天消息时同步清理长期记忆向量库的完整修法 | 三处改动的代码定稿（写入贴标签 / 声明表报备 / 删除侧 filter 清理） |
| Reactor Context 底层机制 | 从"怎么取 userId"追到"引擎怎么把 Context 送到每个操作符" | 反向订阅握手心智模型 + 两条通道辨析 |

### 1.2 账 #12 背景（为什么难）

- **存储映射不对称**：MySQL 存两条消息（用户提问 id=101 + 助手回复 id=102，`replyId` 关联），向量库存**一个问答对 chunk**（两条消息拼成一条向量）——**2 : 1 映射**；
- **写入时没留删除线索**：`asyncVectorizeChatPair` 只贴了 `conversationId`/`userId`/`msgType` 三个标签，没有贴消息 ID，也没有回填 vector_id（不像知识库切片有三阶段回填）；
- **后果**：删除消息时 MySQL 删了，向量库里的记忆副本删不掉——按 conversationId 整段删会误删整个会话的记忆，按消息 ID 删又没有标签可查。

### 1.3 今天动过的文件（均为读取/讨论，代码改动待执行）

- `AiChatMessageServiceImpl.java`（deleteChatMessage L660-690——用户写了一版有问题的草稿，已逐点推翻）
- `VectorMermoryServiceImpl.java`（写入侧贴标签点 + METADATA_TYPES 报备点）
- `SecurityFrameworkUtils.java` + `ReactiveContextFilter.java`（Reactor Context 存取两端）
- `AdminMessageController.java`（getLoginUser 消费端）

---

## 二、业务流程

### 2.1 账 #12 修复方案（三处改动，最终定稿）

```
改动① 写入侧贴两个消息 ID 标签（VectorMermoryServiceImpl.asyncVectorizeChatPair）
     document.getMetadata().put("userMessageId", userMessage.getId().toString());
     document.getMetadata().put("assistantMessageId", aisistMessage.getId().toString());
     ↓
改动② 声明表报备两项（METADATA_TYPES）
     Map.of(..., "userMessageId", String.class, "assistantMessageId", String.class)
     ↓
改动③ 删除侧按标签 filter 清理
     单条删除 deleteChatMessage：
         先查 message → vectorMermoryService.deleteByMessageId(id) → deleteById(id)
     批量删除 deleteChatMessageByConversationId：
         deleteByIds(...) 之后 → vectorMermoryService.deleteByConversationId(conversationId)
```

**两个删除方法的新增逻辑**（写在 VectorMermoryServiceImpl，因为 METADATA_TYPES 在那里）：

```java
// 单条删除：按消息 ID 双标签定位问答对 chunk
public void deleteByMessageId(Long messageId) {
    List<AiModel> models = aiModelService.getModelListByStatusAndType(
            CommonStatusEnum.ENABLE.getStatus(),
            AiModelTypeEnum.EMBEDDING.getType(), null);
    if (CollUtil.isEmpty(models)) {
        return;
    }
    VectorStore vectorStore = aiModelService.getOrCreateVectorStore(models.get(0).getId(), METADATA_TYPES);
    String id = messageId.toString();   // 写入侧是 String，删除侧必须同型
    vectorStore.delete(new FilterExpressionBuilder().eq("userMessageId", id).build());
    vectorStore.delete(new FilterExpressionBuilder().eq("assistantMessageId", id).build());
}

// 批量删除：按会话 ID 一把清（知识库切片无此标签，天然豁免）
public void deleteByConversationId(Long conversationId) {
    ... 同上取 vectorStore ...
    vectorStore.delete(new FilterExpressionBuilder()
            .eq("conversationId", conversationId.toString()).build());
}
```

**核心设计意图（逐条标注）**：

1. **`delete` 是"按 filter 批量删点"不是"流式删除"**——`FilterExpressionBuilder` 的 Filter 是过滤器（筛选条件），Qdrant 原生支持 delete points by filter，Spring AI 用 `delete(Filter.Expression)` 包装；
2. **知识库切片天然豁免**——知识库切片的 metadata 只有 `knowledgeId`/`documentId`/`segmentId`，**没有 conversationId 标签**；Qdrant filter 是"字段必须存在且值相等"，所以按 conversationId / 消息 ID 过滤永远碰不到知识库切片。这正是当初双维隔离埋的伏笔；
3. **单条删除不能按 conversationId 整段删**——删一条消息会把整个会话的长期记忆清光，过度删除；单条必须靠消息 ID 标签精确定位；
4. **问答对原子性**——chunk 文本同时嵌着两条消息，删任意一条都会带走整个问答对向量。这不是 bug，是"问答对是一对"的合理语义。

### 2.2 Reactor Context 存取全链路（今天下钻的部分）

```
HTTP 请求进来
   │
   ▼
ReactiveContextFilter（@Order(-100)，过滤器链最先执行）        ← ★ 存的地方 ★
   ① 从 Header 取 token（不是 URL！）：Authorization: Bearer <token>
   ② parseToken 解 JWT 出 userId
   ③ 三级降级：Bearer token → user-id 头 → X-User-Id 头
   ④ chain.filter(exchange) 放行 + contextWrite(ctx.put("user-id", userId))
   │
   ▼
Controller：SecurityFrameworkUtils.getLoginUser()              ← ★ 取的地方 ★
   Mono.deferContextual(ctx -> Mono.justOrEmpty(ctx.getOrEmpty("user-id")))
   ├─ 有值 → flatMapMany(userId → 业务方法)
   └─ 空   → switchIfEmpty(401 "请先登录")
```

**为什么不用 ThreadLocal**：MVC 一请求一线程，ThreadLocal 贴在"工位"上天然隔离；WebFlux 少数事件循环线程复用扛大量请求，数据存在线程上必然"串味"（请求 A 的 userId 被复用的线程泄露给请求 B）。Reactor Context 把数据贴在"工件"（信号）上，线程怎么换都跟得住。

---

## 三、重要 API / 知识点讲解

### 3.1 账 #12 相关的五个知识点

**① metadata 标签 ≠ 实体字段**

`document.getMetadata().put("userMessageId", ...)` 写的不是 `AiChatMessage` 实体字段，而是 Spring AI `Document` 容器里的 `Map<String, Object>`——向量库 payload 的原材料。key 是任意字符串（不需要实体有对应字段），value 抄实体已有字段即可。**活生生的反例就在现有代码里**：`put("msgType", "history_message")`——实体根本没有 msgType 字段，照样贴。

| 层 | 载体 | 键从哪来 |
| :--- | :--- | :--- |
| MySQL 行 | AiChatMessage 实体 | 字段 = 表列，改字段要改表 |
| 向量 point 标签 | Document.getMetadata() Map | 任意字符串 key，值随便拼 |

**② 为什么要 toString()——三方类型对齐**

Qdrant 的 payload 类型敏感：**整数 123 ≠ 字符串 "123"**，是两种标签。filter `eq("userMessageId", "101")` 永远匹配不到整数 101——而且**静默失败**（检索空/删不掉，零报错）。这是 11-22 真实踩过的坑。契约链：

```
① 声明表 METADATA_TYPES："userMessageId" → String.class   ← 宪法定型号
② 写入侧 put：            put("userMessageId", id.toString())   ← 按型号贴值
③ 删除/检索侧 filter：    eq("userMessageId", id.toString())    ← 按型号取值
```

口诀：**"Qdrant 只认类型不认脸；声明表定型号，写入按型贴值，过滤按型取值——少一处就静默失效。"**

**③ 为什么贴两个标签而不是一个**

一个 chunk 对应**两条**消息 ID。只贴一个（比如贴用户消息 ID）：删助手消息时定位不到 chunk，覆盖不全。贴一个数组 `messageIds`：数组 payload 在声明表（List.class）和 filter 语义（eq 是"数组等于"还是"包含"？）上都会引入不确定性——又是静默失效的坑种。**两个独立标量标签**：与现有 conversationId/userId 同模式，删除侧两条 filter 双向覆盖，最傻也最稳。

**④ 单条删除的两个备选语义（决策点）**

| 方案 | 标签 | 删除逻辑 | 产品语义 |
| :--- | :--- | :--- | :--- |
| 成对删 | 1 个（userMessageId 锚点） | 改成对删：replyId 归一锚点 + 查配对 | 锁定"删一条 = 删一对" |
| 单条删 | 2 个 | 保持单条删不动 | 支持"只删一条"（撤回） |

成对删的锚点归一很优雅：`userMsgId = replyId != null ? replyId : id`——助手消息的 replyId 天然指向用户消息，不用查库。但**注意**：当前 `deleteChatMessage` 是单条删，"两条一起删"是尚未实现的业务规则（假设，不是代码事实）。最终定稿走两个标签的单条删方案——零假设、零反查。

**⑤ 绝对不能碰的：getSegmentIds()**

`message.getSegmentIds()` 存的是**这条消息引用的知识库切片 ID**（createChatMessage 时从 RAG 召回结果抄的快照），不是"记忆切片"。调 `deleteKnowledgeSegment(segmentId)` 会物理删除知识库切片（MySQL + Qdrant），等于删一条聊天消息把知识库打出洞。**删消息永远不动知识库切片**——这是今天用户自己提出的业务边界（"删除对话要删除对话相关的切片，但不能删除对话对应的知识库的相关切片"），而他的草稿代码恰好违反了这条边界。

### 3.2 Reactor Context 底层机制（五个层层递进的问答）

**① Context 不随数据信号传，随"订阅握手"传**

响应式编程有两条方向相反的通道：

| 通道 | 载体 | 方向 | 时机 |
| :--- | :--- | :--- | :--- |
| 订阅握手 | 订阅通知 + Context | 下游 → 上游 | 连接建立瞬间，一次 |
| 数据信号 | onNext 信号 | 上游 → 下游 | 握手完成后，持续 |

**② 为什么订阅是反向的（下游 → 上游）**

因为订阅这个动作天然由"想要数据的人"发起——Reactive Streams 协议的原始签名 `Publisher.subscribe(Subscriber)`：订阅者把自己递给发布者。链上每个操作符既是下游的 Publisher、又是上游的 Subscriber，所以要一层层往上"递订阅"。

**水管类比**：修水管方向 ≠ 流水方向——你从家出发往水库修管道（订阅反向），修好后水从水库流到你家（信号正向）。

**深层原因——背压**：`request(n)` 是下游驱动"先给我 n 条"，只有下游知道自己的处理能力。整条链的控制信号天然从下游发起。

**③ 引擎怎么把 Context 送到每个操作符——反向盖章 + Subscriber 焊 Context**

订阅握手从链尾出发向上游走：

```
① contextWrite 节点被订阅 → 拿到 Context → 执行 lambda put("user-id") → 新 Context C1
② 拿着 C1 继续订阅上游
③ 上游每个操作符收到握手 → new Subscriber → 把 C1 焊进 currentContext 字段
④ 信号正向流动时，谁处理信号就用谁焊好的那份
```

**关键**：Context 的载体是 Subscriber 实例（回调对象），不是线程——`subscribeOn` 换线程只是换"在哪个线程调用回调"，Subscriber 带着 Context 走。这是"工序单贴在工件上"的真正实现细节。

**④ contextWrite 为什么写在链尾却能影响上游——它模拟"函数传参"**

```java
service.handle(userId);   // 参数从【调用者】流向【被调用者】
flux.contextWrite(ctx.put(userId));   // Context 从【链尾调用者】反向流向【链头被调用者】
```

方向完全一致。反向不是凑巧，是一箭双雕：订阅本来就必须反向建立 + Context 借这个方向实现传参语义。

**⑤ deferContextual 是两条通道的"换乘站"**

握手经过 deferContextual 时，它**当场读** Context（此时 C1 已经递到它手上），把 userId **取出来装进数据信号**发往下游。下游的 flatMapMany 从头到尾没碰过 Context——它只是收了一个普通的 `Mono<Long>` 信号。所以"下游需要什么"不是等数据信号到了才揭晓，是握手时当面递交的。

**类比汇总**：修水管（订阅反向）→ 水质单上门盖章（contextWrite）→ 每节点复印钉墙（Subscriber 焊 Context）→ 水流下来各看各的单（信号正向）→ 换乘站（deferContextual 把 Context 值装进信号）。

---

## 四、经验总结

### 4.1 可复用经验（今日新增 5 条）

1. **删除设计先画存储映射**：MySQL 2 条消息 ↔ 向量 1 个 chunk 的不对称映射，是一切删除方案的根源——先画映射，再决定标签粒度；
2. **metadata 标签是贴纸不是字段**：key 任意字符串、值抄实体已有字段；贴了必须进 METADATA_TYPES 报备，报备了必须按型贴值；
3. **filter 删除按条件删点**：有 id 用 id 删（知识库切片三阶段回填），没 id 靠标签筛（长期记忆问答对）；按 conversationId 整段删只适用于"删整个会话"场景；
4. **双维隔离的删除红利**：知识库切片没有 conversationId 标签，按身份标签删除天然豁免——当初多贴一个维度，删除时少写一段排除逻辑；
5. **响应式上下文分两条通道**：Context 走握手（下游→上游，一次），数据走信号（上游→下游，持续）；deferContextual 是换乘站——排查"上下文"问题先确认是哪条通道。

### 4.2 待修账更新（跨日志合并）

| # | 位置 | 问题 | 状态 / 修法 |
| :--- | :--- | :--- | :--- |
| 12 | 消息删除 | MySQL 删了消息，Qdrant 长期记忆副本还在 | ✅ **方案定稿，代码待改**：写入侧贴 userMessageId/assistantMessageId 双标签 + METADATA_TYPES 报备两项；deleteChatMessage 调 deleteByMessageId（按双标签 filter）；deleteChatMessageByConversationId 调 deleteByConversationId（按 conversationId filter）。**禁止**删 getSegmentIds() 对应的知识库切片 |

### 4.3 演进方向

- 账 #12 三处改动落地后，`VectorHistoryMemoryTool` 可同步验证"删过的消息搜不到"闭环；
- 成对删语义（如果产品要求"删一条 = 删一对"）可后续以锚点方案补充；
- Reactor Context 机制已通，下一阶段可对比研究 `publishOn/subscribeOn` 对 Context 可见性的边界。

---

## 五、费曼复盘记录（核心章节）

> 今日两段深水区里，用户的认知呈现清晰的**链式演进**：每个新问题都由上一轮答案引出，且每轮都带着自己的推理和假设。以下按对话时间顺序记录原文与点评。

### 5.1 账 #12 链路（假设 → 证伪 → 修正 → 定稿）

**复述 1（业务边界，得分 95）**：
> "帐12，从业务角度考虑，删除对话要删除对话相关的切片，但是不能删除对话对应的知识库的相关切片"

点评修正：**完全正确**，这正是双维隔离伏笔——知识库切片 metadata 无 conversationId，按身份标签过滤删除天然豁免。这条边界直接成为后文推翻草稿代码的判据。

**复述 2（删除入口，得分 90）**：
> "不对，这里是删除单条对话，不是删除整个对话"

点评修正：**对**——`deleteChatMessage` 是单条删除，按 conversationId 整段 filter 删会把全会话记忆清光。按 conversationId 整段删只适用于 `deleteChatMessageByConversationId`。

**复述 3（存储语义，得分 88）**：
> "但是我们对话存的时候就是两条一起存，删的时候应该也是两条一起删啊"

点评修正：前一半是代码事实（`asyncVectorizeChatPair` 成对拼 chunk）；**后一半是假设不是事实**——当前 `deleteChatMessage` 只 `deleteById(id)` 删传进来的那一条，"成对删"业务规则尚未实现。若锁定成对删语义，一个锚点标签（userMessageId）+ replyId 归一即可行。

**复述 4（2:1 映射，得分 92）**：
> "哦我理解了，在sendmessage的时候，用户提问和模型回答本身就是分开去存的，是两个不同的messageid"

点评修正：**对，且是关键突破**——MySQL 两条独立记录（不同 messageId）↔ 向量一个问答对 chunk，这个不对称映射是全部删除方案设计的根源。

**复述 5（字段质疑，得分 85）**：
> "你刚刚的改法有问题……本身AiMessage里面没有这两个字段，而且在异步切片写入的时候也没有存这两个字段"

点评修正：混淆了 **metadata 标签与实体字段**。`put` 写的是 Document 的 Map（向量 payload 原材料），key 是任意字符串、不需要实体字段；现有 `put("msgType", "history_message")` 就是反例（实体无 msgType 字段）。"异步写入时没存"正是改动点本身——这两行代码就是"开始存"。

**复述 6（标签定位，得分 90）**：
> "我理解你刚刚说的了getMetadata().put就是给我们这个问答对的切片贴一个标签……而所谓的userMessageId，assistantMessageId实际上就是messageid，但是这两个messageid是不同的"

点评修正：方向对。精确化：两个标签的值都是 ai_chat_message 表主键 id（同字段、两条记录，值不同）；名字带"用户侧/助手侧"是为了删除时知道按哪个标签过滤。检索用 conversationId 标签，messageId 标签是给删除用的。

**复述 7（toString，得分 88）**：
> "为什么要tostring"

点评修正：问题本身极好——引出三方类型对齐契约：Qdrant 里整数 123 ≠ 字符串 "123"，filter 静默失效零报错；声明表定 String，写入/过滤必须同型。

### 5.2 Reactor Context 链路（一层一层追问到引擎内部）

**复述 1（存取链路，得分 80）**：
> "所以总结下来就是请求进来先拦截，从url中解析出token，解析出userid，然后存入filterMono，它是一个map……跟threadlocal有什么区别"

点评修正：两处偏差——① token 从 **Header**（`Authorization: Bearer`）解析，不是 URL；② userId 是 `contextWrite` 放进 **Reactor Context**（不可变键值对容器），`filterMono` 只是 Mono 对象不是 Map。ThreadLocal 对比：MVC 一线程一请求贴工位可行；WebFlux 线程复用会串味（请求 A 的 userId 泄露给复用线程上的请求 B），必须贴工件。

**复述 2（放行 + 绑定，得分 85）**：
> "我大概理解了，chain.filter(exchange) 是放行请求，在放行请求的同时我把id存入reactorcontext，一整个流式请求本身就是一个对象，而上下文信息是依附在这个对象上的reactorcontext一个map字段上，所以就算切换线程了也不会串"

点评修正：方向全对、结论全对，一处措辞要精确——**Context 不是依附在"请求对象"上的 map 字段**，而是 Reactor 引擎随**信号传播过程**携带的不可变键值对容器；若真是"对象的字段"，那和 ThreadLocal 一样死了。contextWrite 不是"边放行边存"两个动作，是"在放行的链上挂一个写入操作"。

**复述 3（引擎机制，得分 80）**：
> "在有请求的时候，框架识别到需要context信息，于是反向通知操作符，并且把信息绑定在操作符的一个字段上"

点评修正：因果要掰正——**反向通知是每次订阅的固定流程，不是"识别到需要 Context 才发生"**；contextWrite 只是这趟通知沿途的"盖章关卡"。绑定位置精确为：**每个操作符为本次订阅创建的 Subscriber 实例**的 `currentContext` 字段，不是操作符类本身的字段。

**复述 4（为什么反向，追问到底）**：
> "为什么是反向通知呢"

点评修正：这是今日最深的一问。答案三层：① Reactive Streams 协议 `Publisher.subscribe(Subscriber)`——订阅者把自己递给发布者，链只能下游找上游；② 水管类比——修水管方向（订阅）≠ 流水方向（信号）；③ 背压 `request(n)` 下游驱动，只有下游知道要多少。且 Context 反向传播恰好等于"函数传参方向"（调用者 → 被调用者），一箭双雕。

**复述 5（时序疑惑，得分 82）**：
> "信号还有到达请求还没有传递下去，怎么知道下游需要context"

点评修正：关键误解——以为 Context 随**数据信号**传。实际 Context 随**订阅握手**传（下游→上游，一次性）：握手走到哪 Context 带到哪，`deferContextual` 在握手经过自己的那一刻当场读，比第一个数据信号早整整一个阶段。下游需要什么，是握手时当面递交的，不是上游猜的。

**复述 6（链式总结，得分 88）**：
> "所以在连接的一瞬间，context会经过需要它的每一处地方，然后将值绑定给执行者，执行者拿到这个值再去执行任务，所谓的上游到下游 AdminMessageController.java 就是这个过程"

点评修正：主线对，两处掰正——①"执行者"若指线程就错了，是 Subscriber 实例；② **两条线混了**：Context 走"下游→上游"握手线（一次性传参通道），数据走"上游→下游"信号线（持续数据通道）。`deferContextual` 是换乘站——把 Context 里的值取出来装进数据信号，下游 flatMapMany 从头到尾没碰过 Context。

### 5.3 今日认知演进链总结

```
账 #12：业务边界假设 → 选中删除方法 → 草稿代码（被4个问题推翻，含误删知识库切片）
        → 质疑 filter 删除 → 纠正单条/批量落点 → 争论一个标签 vs 两个标签
        → 争论成对删 vs 单条删 → 突破 2:1 映射 → 澄清 metadata ≠ 字段 → 追问 toString
        → 方案定稿（双标签 + 报备 + 双 filter）
Reactor Context：问存取 → 总结有偏差（URL/filterMono）→ 修正+ThreadLocal 对比
        → 问 chain.filter → 理解"对象字段"偏差被掰正 → 问引擎怎么做到
        → 反向订阅机制 → 复述因果反了被掰正 → 问为什么反向（最深一问）
        → 问"怎么知道下游需要" → 握手 vs 信号两通道 → 链式总结（换乘站闭环）
```

---

## 附：今日关键词速查

| 词 | 一句话 |
| :--- | :--- |
| 2:1 映射 | MySQL 两条消息 ↔ 向量一个问答对 chunk，删除方案设计的根源 |
| metadata 标签 | Document 的 Map 贴纸，key 任意字符串，≠ 实体字段 |
| 三方对齐 | 声明表定型号，写入按型贴值，过滤按型取值，少一处静默失效 |
| filter 删除 | 按 payload 条件批量删点；有 id 按 id 删，没 id 靠标签筛 |
| 双维隔离红利 | 知识库切片无 conversationId 标签，身份删除天然豁免 |
| 反向订阅 | 订阅由下游发起（Publisher.subscribe），链从尾到头建立 |
| 订阅握手 | Context 的通道：下游→上游，一次性，盖章式传递 |
| 数据信号 | onNext 的通道：上游→下游，持续，携带业务数据 |
| currentContext | Subscriber 实例焊上的 Context 快照，与线程无关 |
| deferContextual | 换乘站：握手时读 Context，装进数据信号发往下游 |
| 背压 | request(n) 下游驱动，反向订阅的深层原因 |
| 修水管 vs 流水 | 订阅方向 ≠ 信号方向，最直观的类比 |

---

*本文档为今日两段深水区的完整复盘：账 #12 方案定稿（三处改动待落地）+ Reactor Context 反向订阅握手机制。费曼复盘记录了用户 13 次复述原文与点评，认知演进链完整保留，供复习与面试准备。*
