# 2026-11-23 开发日志：流式主链路与 Controller 整合

> 今天主线：**补上流式主链路 sendChatMessageStream**，把 Service 层最后 8 个空壳接口填实，并完成 Controller 层整合——聊天主链路从"能用"走到"可被 HTTP 调用"。
> 踩了两个编译错误的坑（return 位置、流式接口类型），也埋了一个必须修的安全隐患（userId 硬编码）。

---

## 一、业务介绍

### 1.1 今天完成的三块工作

| 模块 | 内容 | 产出 |
| :--- | :--- | :--- |
| 流式主链路 | sendChatMessageStream 完整实现：Flux 流式输出、双 Buffer 累积、CAS 幂等初始化、完成/失败/取消三收尾 | AiChatMessageServiceImpl 新增约 130 行 |
| 后续接口填实 | 列表查询、删除 ×3、计数 Map、分页、完成、失败 8 个接口——"十个空壳"清零 | AiChatMessageServiceImpl 全方法实现 |
| Controller 整合 | 项目 Controller 从 1 个扩到 10 个，新建 AdminMessageController（消息分页 + 流式入口） | controller/admin 目录 10 个控制器 |

### 1.2 产出文件全景

```
AiChatMessageServiceImpl.java（723 行，全部方法实现）
├── sendChatMessageStream    # 流式主链路（今日核心）
├── getChatMessageListByConversationId   # 按对话查消息列表
├── deleteChatMessage                    # 删除单条（归属校验）
├── deleteChatMessageByConversationId    # 按对话批量删（首条 userId 校验）
├── deleteChatMessageByAdmin             # 管理员删除（只校验存在）
├── getChatMessageCountMap               # 批量统计消息数
├── getChatMessagePage                   # 分页查询
├── completeChatMessage                  # 完成回填（外部钩子）
└── failChatMessage                      # 失败处理（有内容更新/无内容删除）

AdminMessageController.java（新建，66 行）
├── GET  /admin/chat/message/page          # 消息分页（带默认值，实体转 RespVO）
└── POST /admin/chat/message/send-plan-stream  # SSE 流式入口（setUsePlan(true)）

其余 8 个控制器（角色/会话/知识库/知识文档/模型/工具/用户/文件 + Auth）
```

### 1.3 今天的套路总结

- **幂等初始化**：外层状态判断（buffer 为空）+ 内层 CAS（只放行一次），保证重活只做一次；
- **流式三收尾**：doOnComplete（落库 + 回填 + Redis + 向量库）、doOnError/doOnCancel（有内容更新、无内容删除）、onErrorResume（异常兜底成错误响应）；
- **实体与 VO 分层**：Controller 出口统一 BeanUtils 转 RespVO，不裸返实体。

---

## 二、业务流程

### 2.1 sendChatMessageStream 全链路

```
①-⑧ 与 sendMessage 完全一致：
    归属校验 → maxContexts → 短期记忆 → 模型校验 → 知识库召回
    → 联网搜索（条件）→ 用户消息落库 → assistant 空消息占位
    → buildPrompt 组装

⑨ 流式调用：chatModel.stream(prompt) 返回 Flux<ChatResponse>（模型逐 token 吐字）
⑩ map 逐 chunk 处理：
    - 双层判断（contentBuffer 为空 + CAS 只放行一次）→ 首次才做：
      documentMap 批量回填文档名 → 缓存 segments / webSearchPages
    - 解析 chunk 的 content / reasoningContent 增量 → 非空 append 进 StringBuffer 累积
    - 每个 chunk 返回一个响应对象：当前 chunk 内容 + 缓存的 segments/webSearchPages
⑪ doOnComplete：MySQL 落库 → 就地回填内存对象 → Redis ×2 → @Async 异步向量库
⑫ doOnError：记日志 → 有内容则更新入库，无内容则删除占位消息
⑬ doOnCancel：记日志 → 同上有内容更新、无内容删除
⑭ onErrorResume：异常兜底成 Flux.just(error(CHAT_STREAM_ERROR))，不让流裸断
⑮ return responseStream（今日踩坑：漏 return 直接编译不过）
```

### 2.2 与非流式 sendMessage 的差异对比

| 维度 | sendMessage（11-22） | sendChatMessageStream（今日） |
| :--- | :--- | :--- |
| 模型接口 | ChatModel.call() 一次性拿全文 | StreamingChatModel.stream() 逐 token 返回 |
| 响应形态 | AiChatMessageSendRespVO 单个对象 | Flux\<CommonResult\<VO\>\> 逐块推送 |
| 内容累积 | 直接取响应全文 | 双 StringBuffer 逐 chunk append 累积 |
| 首次重活 | 主流程内做一次 | CAS 幂等初始化，只做一次 |
| 收尾 | 主流程顺序执行 | doOnComplete/doOnError/doOnCancel/onErrorResume |
| 失败处理 | 异常直接抛 | 有内容更新、无内容删除占位消息 |

---

## 三、方法逐个详解

### 3.1 sendChatMessageStream（流式主链路）

见 2.1 流程图。三个细节强调：

1. **双层判断不是重复代码**（今日费曼点评重点）：

```java
if(StrUtil.isEmpty(contentBuffer)){                     // 外层：快速门
    if(firstExecuteFlag.compareAndExchange(true,false)){ // 内层：原子锁，只放行一次
        // 文档名回填 + 搜索缓存（重活，只做一次）
    }
}
```

外层判断"buffer 还空着"拦掉绝大多数 chunk；内层 CAS 兜底极少数"连续空内容"场景（比如首个 chunk 只有推理内容没有正文）。`compareAndExchange(true, false)` 返回**旧值**：首次返回 true 进入，同时把标记翻成 false。

2. **doOnComplete 里的四件事顺序不可乱**：先 updateById 落库，再就地 setContent 回填内存对象，再 Redis ×2、向量库异步——回填必须在 Redis/向量库之前，否则又踩 11-22 的"引用过期"坑。

3. **onErrorResume 是最后一道防线**：doOnError 里已经处理了落库/删除，onErrorResume 再把异常转成错误响应发给前端，流的生命周期完整闭环。

### 3.2 后续 8 个接口

| 接口 | 核心逻辑 |
| :--- | :--- |
| getChatMessageListByConversationId | 一行：selectListByConversationId |
| deleteChatMessage | 查消息 → null 或 userId 不等抛 CHAT_MESSAGE_NOT_EXIST → deleteById |
| deleteChatMessageByConversationId | 查列表 → 空或首条 userId 不等抛异常 → deleteByIds(提取 ID 集合) |
| deleteChatMessageByAdmin | 查消息 → null 抛异常 → deleteById（管理员免归属校验） |
| getChatMessageCountMap | 一行：selectCountMapByConversationId |
| getChatMessagePage | 一行：selectPage(pageReqVO) |
| completeChatMessage | updateById（外部钩子：流式完成后的补救回填入口） |
| failChatMessage | 有内容 → updateById 存半成品；无内容 → deleteById 删空占位 |

归属校验模式延续不变式：**报"消息不存在"而非"无权"**，防 IDOR 枚举探测。

### 3.3 AdminMessageController

- `/page`：分页查历史消息，pageNo 默认 1、pageSize 默认 1000；实体 BeanUtils 转 RespVO 再出参；
- `/send-plan-stream`：SSE 流式入口，`setUsePlan(true)` 强制走 Plan 模式，`Flux.defer + subscribeOn(boundedElastic)` 延迟订阅并切出请求线程（⚠️ userId 硬编码 1L，见待修账 #1）。

---

## 四、重要 API / 知识点讲解

### 4.1 lambda 的 return ≠ 方法的 return（今日编译错误一）

方法签名要求返回 `Flux<CommonResult<...>>`，但方法体最后没写 `return responseStream;`——在 map 的 lambda 里写了 `return success(...)`，误以为"已经有 return 了"。

**区分一句话：lambda 的 return 是给 map 交作业（映射当前元素），方法的 return 是给调用方交货（交出整条流）。** 编译器只认方法体的 return。

### 4.2 ChatModel vs StreamingChatModel（今日编译错误二）

Spring AI 中两个接口**相互独立**（无继承）：`ChatModel` 只有 `call()`，`StreamingChatModel` 才有 `stream()`。`getChatModel` 声明返回 ChatModel，直接赋给 StreamingChatModel 变量编译不过。

修法：用 `instanceof StreamingChatModel` 模式匹配判断，是流式实现走 stream()，否则降级 `Flux.just(chatModel.call(prompt))` 包装成单元素流。`DashScopeChatModel` 等实现类运行时同时实现了两个接口——编译期类型收窄，运行时能力判断。

### 4.3 Flux 与 SSE 流式输出

- Controller 用 `produces = MediaType.TEXT_EVENT_STREAM_VALUE` + 返回 `Flux<...>`，WebFlux 自动按 SSE 格式逐块推送；
- 适合大模型"一个字一个字蹦"的长输出场景——昨天学的"回转寿司传菜"在这里兑现：少数线程扛长流并发。

### 4.4 CAS 幂等初始化（AtomicBoolean.compareAndExchange）

`compareAndExchange(expected, newValue)`：当前值等于期望值时替换并返回**旧值**；不等则不动、返回旧值。首次调用返回 true（进 if）、翻 false；之后永远 false。与 `compareAndSet` 的区别只在返回值（返回旧值 vs 布尔）。

### 4.5 Flux 生命周期四操作符

| 操作符 | 触发时机 | 今日用途 |
| :--- | :--- | :--- |
| doOnComplete | 流正常完结 | 落库、回填、Redis、向量库四件事 |
| doOnError | 流异常中断 | 记日志 + 有内容更新/无内容删除 |
| doOnCancel | 订阅被取消 | 记日志 + 同上分支 |
| onErrorResume | 错误继续向下传播时 | 转成错误响应 Flux 兜底 |

### 4.6 Flux.defer + subscribeOn(boundedElastic)

- `Flux.defer(Supplier)`：**订阅时才**执行 Supplier 建流——避免 Controller 方法一进来就触发重活；
- `subscribeOn(Schedulers.boundedElastic)`：把流的订阅切到弹性线程池，不占 WebFlux 的请求线程。

### 4.7 SecurityFrameworkUtils.getLoginUser（Reactor Context 取用户）

`getLoginUser()` 返回 `Mono<Long>`——从 Reactor Context（ReactiveContextFilter 贴的"快递单"）里取登录用户 ID。Controller 的正确姿势：`getLoginUser().flatMapMany(userId -> service.xxx(userId))` + `switchIfEmpty(401 兜底)`。**绝不能让前端传 userId，更不能硬编码**。

### 4.8 硬编码 userId 的安全教训（今日发现的隐患）

`sendChatMessageStream(sendReqVO, 1L)` 把登录用户写死成 1L——归属校验彻底失效：不是用户 1 的会话永远报"不存在"，是用户 1 的会话任何人可操作。**写死身份 = 自废鉴权**，与 11-22 的"统一报不存在防枚举"正好反着走。

---

## 五、经验总结

### 5.1 可复用经验（6 条）

1. **lambda return 与 method return 分家**：写响应式代码前先分清"我在给谁 return"，方法体漏 return 是 Flux 场景第一高频编译错误；
2. **编译期接口、运行时能力**：接口返回 ChatModel 不代表不能流式——instanceof 判断 + 降级兜底，兼容所有 provider；
3. **幂等初始化双层保险**：状态判断当快速门、CAS 当原子锁，重活只做一次；
4. **流式三收尾模式**：doOnComplete 落库回填、doOnError/doOnCancel 存或删、onErrorResume 兜底响应——SSE 接口的收尾模板可背；
5. **身份从 Context 取，绝不硬编码**：userId 一律 getLoginUser()，硬编码 = 鉴权失效；
6. **实体与 VO 出口分层**：Controller 返回前 BeanUtils 转 RespVO，不把实体裸出去。

### 5.2 待修账（今日）

| # | 位置 | 问题 | 修法 |
| :--- | :--- | :--- | :--- |
| 1 | AdminMessageController L62 | **userId 硬编码 1L**，归属校验失效（安全漏洞） | `SecurityFrameworkUtils.getLoginUser().flatMapMany(...)` + `switchIfEmpty(401)` |
| 2 | AdminMessageController | 普通 `/send` 同步接口未暴露 | 补 POST /send，getLoginUser().map 调 sendMessage |
| 3 | AiChatMessageServiceImpl deleteChatMessageByConversationId | 归属校验用 `messages.get(0).getUserId()`，依赖"同会话同主人"数据假设 | 先查会话记录，比对会话的 userId（与 sendMessage 口径一致） |
| 4 | AdminMessageController 注释 | 标"仅管理员可见"但消息发送/分页是用户端能力 | 澄清定位或迁移到用户端路径 |

（11-22 待修账中 #1/#2 NPE 隐患、#4 截断口径不对称等仍未修，继续挂账。）

### 5.3 演进方向

- **Plan 模式落地**：sendReqVO 已有 usePlan/graphId 字段，controller 已埋 send-plan-stream 入口——下一步实现 Planning + ReAct 自主任务链；
- **流式细化**：chunk 可加 SSE 事件类型区分（思考内容 vs 正文），前端做差异化渲染；
- **消息管理补强**：删除消息同步清理向量库副本（MySQL 删了、Qdrant 还留着历史问答对）。

---

## 六、费曼复盘记录

### 6.1 sendChatMessageStream 流式方法复述（90 分）

**原文**：

"然后我又新写了一个流式输出的一个方法。那么这个方法在构建提示词之前跟非流式输出是一模一样的那么在构建提示词之后，就有些区别了。首先，它的response是一个flux的流式输出的类，然后model也是流式输出的chat model，然后第一个任务就是不能让每一个chunk都带有我们的切片检索和网络搜索结果，所以呢，我用了一个atomic的boolean去判断是否是第一个chunk具体是怎么做的呢？我们取出每一个chunk，先判断我们的content Buffer是不是空的，如果是空的，说明它是第一个chunk。然后我们通过CAS去修改状态，修改完之后，把检索片段转化成文档ID和片段的一个map，然后手动设置片段的缓存……然后等输出完成之后再更新内存Redis和向量数据库。如果中途出现了失败或者用户取消，那么就分情况，如果有内容就更新内容并且入库，如果没内容的话，就删除对应的助手回复的ID"

> 点评修正：首次缓存、双 Buffer 累积、完成/失败/取消三分支全部说对。三个偏差：①"用 AtomicBoolean 判断是否是第一个 chunk"——准确说是**双层保险**：外层 `StrUtil.isEmpty(contentBuffer)` 是快速门，内层 `compareAndExchange(true,false)` 是原子锁保证"只执行一次"（第一个 chunk 正文为空时外层会重复放行，靠 CAS 兜底）；②"更新内存"表述不准——doOnComplete 里是 MySQL 落库 → 就地回填内存对象 → Redis ×2 → 异步向量库四件事；③漏了 onErrorResume 兜底（异常转成错误响应返回，不让流裸断）。

---

## 附：今日关键词速查

| 词 | 一句话 |
| :--- | :--- |
| 流式三收尾 | doOnComplete 落库回填、doOnError/Cancel 存或删、onErrorResume 兜底 |
| 幂等初始化 | 外层快速门 + 内层 CAS 原子锁，重活只做一次 |
| lambda return | 给 map 交作业；方法 return 才是给调用方交货 |
| instanceof 降级 | 编译期接口收窄，运行时判断流式能力 |
| SSE | produces TEXT_EVENT_STREAM + Flux 返回，逐块推送 |
| boundedElastic | 弹性线程池，把重活切出 WebFlux 请求线程 |
| getLoginUser | 从 Reactor Context 快递单取用户，绝不硬编码 |
| 存或删分支 | 中断时有内容更新入库，无内容删占位消息 |
