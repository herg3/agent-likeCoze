# 2026-12-01 Skill 沙箱体系深挖与 Docker 真沙箱演进 - 开发日志

> 今日主题：对 Skill 三段式流水线（向量入库 → RAG 检索 → 动态工具 → 沙箱执行）做逐环费曼核对，深挖两个"沙箱"的构建细节与 Python 环境探查器，最终定性"伪沙箱"并给出 Docker 真沙箱的完整落地路线。伴随七轮费曼复述与修正。

## 一、业务介绍

### 1.1 当天完成的模块

| 模块 | 内容 | 产出 |
| :--- | :--- | :--- |
| Skill 向量入库核对 | asyncVectorizeSkill：取第一个启用 EMBEDDING 模型 → getOrCreateVectorStore → name/displayName/description 三字段切片 → skillId + msgType=skill_vector 双键入库 | 检索侧首次真正启用 msgType 标签过滤 |
| Skill RAG 检索核对 | searchSkillIds(queryText, topK)：query=用户提问原始文本做相似度打分，filter=msgType 圈定打分范围，返回 skillIds 反查 MySQL 取完整 skill | 目录库与正文库分离的经典双库模式 |
| 动态工具封装核对 | buildSkillToolCallback → DynamicSkillToolCallback：工具名 = skill.getName()，BiFunction 回调注入 doExecuteScript | 回调注入解耦模式 |
| 沙箱执行器深挖 | doExecuteScript 三模式路由：SOP/PROMPT/MARKDOWN 文本规约 / PYTHON 子进程沙箱 / GROOVY-JAVASCRIPT JSR-223 | 三模式 + 三级降级兜底 |
| Python 环境探查 | getPythonExecutable：volatile 缓存闸门 + 五大候选来源 + print('OK') 实测三关 | 环境自适应探测 |
| 真沙箱方案设计 | Docker 七面旗容器沙箱（executePythonInDockerSandbox 设计稿）+ 四路线对比 + 三步落地 | 从伪沙箱到真沙箱的演进蓝图 |

### 1.2 产出文件全景

```
src/main/java/com/szb/agent/admin/
├── service/impl/AiSkillServiceImpl.java   ← 今日深挖对象（439 行）
│     ├── buildSkillToolCallback (L137)    ← 动态工具封装
│     ├── searchSkillsByRag (L199)         ← RAG 检索 + 降级
│     ├── doExecuteScript (L236)           ← 三模式路由引擎
│     ├── getPythonExecutable (L311)       ← 三段式环境探查
│     └── executePythonInSandbox (L386)    ← Python 进程沙箱
├── skill/DynamicSkillToolCallback.java    ← 工具回调（52 行）
└── service/impl/VectorMermoryServiceImpl.java ← 向量入库侧（SKILL_METADATA_TYPES 双键）
```

### 1.3 今日核心套路：回调注入模式

```
buildSkillToolCallback(skill)
  → new DynamicSkillToolCallback(skill, (s, args) -> doExecuteScript(...))
  → lambda 封装执行配方注入 executor 字段（BiFunction<AiSkill, String, String>）
  → 模型触发 call() 时 executor.apply(skill, arguments) 拆包点火
```

**两层包装**：内层 lambda 做参数适配（把 AiSkill 拆成 scriptType/scriptCode 凑齐三参数），外层 BiFunction 马甲做函数值化（让函数能当字段存、能传递）。包装目的不是增强，是改变身份——让私有方法变成可托运的函数货。

## 二、业务流程

### 2.1 Skill 向量入库（五入口全接）

```
createSkill / updateSkill / importSkillFromMarkdown / importSkillFromZip
  → asyncVectorizeSkill
  ① getModelListByStatusAndType(ENABLE, EMBEDDING) 取第一个启用嵌入模型（判空有 return）
  ② getOrCreateVectorStore(embeddingModelId, SKILL_METADATA_TYPES)
  ③ name（技能编码）+ displayName（显示名称）+ description（功能描述）三字段构造切片
  ④ 元数据只带两个键：skillId + msgType（声明表与写入侧类型对齐）
```

### 2.2 Skill RAG 检索（query 与 filter 分工）

```
searchSkillIds(queryText, topK)
  ① 用户提问原始文本 → 嵌入为 query 向量（角色：被打分者）
  ② msgType=skill_vector 作为 filter（角色：圈定打分范围，只与 skill 切片比）
  ③ 相似度 Top-K → List<Long> skillIds
  ④ selectBatchIds(skillIds) 反查 MySQL 取完整 skill
  ——向量库只是目录，MySQL 才是正文（scriptCode 等执行材料必须回库拿）
```

### 2.3 Skill 执行链（模型全程不知道环境）

```
模型看到工具三件套（name/description/inputSchema）——scriptType 不在清单里
  → 模型报 { name: skill.getName(), arguments: JSON }
  → ToolCallingManager 按 name 查号表（AiUtils 预建 Map）
  → DynamicSkillToolCallback.call(arguments)
  → executor.apply(skill, arguments)（延迟点火）
  → doExecuteScript(scriptType, scriptCode, args)（环境路由发生在服务端）
  → 三模式分发 → 结果 String 回喂模型（错误也包装成字符串，fail-safe）
```

### 2.4 两个沙箱的构建流程

**Python 子进程沙箱（七步）**：

```
① createTempFile("skill_sandbox_", ".py") 独立工作区（随机后缀防并发踩踏）
② r'''...''' 原始字符串包装 + ''' 转义（防注入闭合）
③ 模板层预声明 arguments 变量（脚本作者零感知传参）
④ getPythonExecutable 全路径扫描实测探测解释器
⑤ ProcessBuilder + redirectErrorStream(true) 合并输出流
⑥ waitFor(10s) 硬超时 → destroyForcibly 强杀
⑦ 退出码分诊返回 + finally 删除临时文件
```

**JSR-223 引擎模式（四步）**：

```
① 按 scriptType 查引擎（blankToDefault 默认 groovy）
② 双层降级：groovy 找不到 → JavaScript → 都没有 → 回显模拟执行
③ createBindings 注入 arguments 全局变量
④ eval 求值 + 无返回值兜底 "Skill Execution Succeeded."
```

## 三、重要 API / 知识点讲解

### 3.1 getPythonExecutable 三段式探查（今日最扎实的工程细节）

```
第一段 缓存闸门：static volatile cachedPythonExecutable，一次探测终身复用
        （volatile 保可见性不保原子性，并发首查可能重复但无害）
第二段 候选清单五大来源按优先级：
        ① Apple Silicon Homebrew 标准路径（python3 符号链接优先 + 3.13→3.10）
        ② Cellar 地窖三层嵌套扫描（筛 python* 包名 + 挡 config 编译脚本 + canExecute 可执行位）
        ③ Intel/Linux Homebrew 路径
        ④ 家目录 conda/pyenv/miniconda
        ⑤ /usr/bin/python3 + PATH 裸命令兜底
第三段 实测三关：真启动 print('OK') + waitFor(2s) 限时 + exitValue()==0
        全灭后缓存 "python3" 兜底——把失败延迟到执行点用友好文案降级
```

**为什么探针是 print('OK') 而不是 --version**：版本输出格式各版本不同，print('OK') 是所有 Python 3 保证可跑且退出码 0 的最小可用代码，一行通吃。

### 3.2 伪沙箱定性：判断标准是权限边界，不是进程边界

| 防线 | Python 分支 | JSR-223 分支 |
| :--- | :--- | :--- |
| 独立进程/内存 | ✅ | ❌ 同 JVM |
| 超时强杀 | ✅ 10s | ❌ |
| 文件系统权限 | ❌ 继承宿主用户 | ❌ 全裸 |
| 网络权限 | ❌ | ❌ |
| 系统调用 | ❌ | ❌ System.exit 可杀整个服务 |

真沙箱三要素：① 资源限制（CPU/内存/时间/进程数）② 权限隔离（文件/网络/系统调用白名单）③ 逃逸防护。当前只有"资源防呆"的半条腿（时间限制）。

### 3.3 真沙箱四路线对比

| 路线 | 做法 | 适用 |
| :--- | :--- | :--- |
| Docker 容器（业界标准） | --network=none + --read-only + --user nobody + --memory/cpus/pids-limit + --cap-drop=ALL + no-new-privileges | 单体系统首选 |
| microVM（最硬核） | Firecracker / gVisor / Kata，每个脚本一个微虚拟机 | 多租户 SaaS |
| 进程级加固 | setpriv 降权 + seccomp 白名单 + ulimit + chroot | 不想引容器 |
| 语言级限制 | Groovy SecureASTCustomizer（仅作纵深防御，JDK17 已移除 SecurityManager，历史逃逸多） | 辅助防线 |

### 3.4 Docker 落地方案（设计稿）

- **Java 侧**：ProcessBuilder 调 docker CLI（零新依赖，与现有代码风格延续，优于 docker-java 库的改造量）
- **镜像**：python:3.12-slim 预装常用库 + sandbox 用户 + /job 目录
- **执行**：建专属临时目录 → 防注入包装写 script.py → docker run 挂七面旗 → 10s 超时强杀 → 透传 stdout → finally 清理
- **降级链**：Docker 异常 catch 里降级本机 ProcessBuilder 沙箱 → 再降回显。三层防线永不断链
- **性能**：冷启动 1~2s 当前够用；量大了上容器池预热或常驻执行服务

## 四、经验总结

### 4.1 可复用经验

1. **函数值化包装**：BiFunction 字段 + lambda 注入 = 回调类只认"一个函数"不认"具体服务"，换执行逻辑只改 lambda 一行；
2. **环境不可靠就自己兜底**：getPythonExecutable 全路径扫描、Stdio PATH 拼接、双层引擎降级——同一个工程哲学；
3. **实测代替猜测**：路径存在 ≠ 能用，print('OK') + 2s + exit 0 三关实测才算数；
4. **失败延迟到执行点**：探测阶段静默、执行阶段用友好文案降级，模型收到错误字符串还能自己决策；
5. **模板层传参**：Python 用包装模板预声明 arguments、JSR-223 用 Bindings 注入——脚本作者对传参零感知；
6. **fail-safe 全覆盖**：超时/退出码非零/引擎缺失/无输出，每个异常路径都有兜底文案，永不断链。

### 4.2 待修账（今日新增）

| 编号 | 位置 | 问题 | 修法 |
| :--- | :--- | :--- | :--- |
| 1 | DynamicSkillToolCallback L30 | 工具名直接用 skill.getName()，中文/特殊字符/与静态工具重名会导致调用失败或静默消失 | 构造时正则合法化 + skill_ 前缀，或 AiSkill 加独立 toolName 字段并校验查重 |
| 2 | AiSkillServiceImpl L258-286 | JSR-223 零隔离：System.exit 能杀服务、反射可摸全部 Bean | 默认关闭该分支，或 SecureASTCustomizer 白名单化 + 后续 Docker 化 |
| 3 | executePythonInSandbox | 进程级隔离非权限隔离：子进程继承宿主权限可读任意文件/联网 | 上 Docker 七面旗方案（见 3.4） |
| 4 | getPythonExecutable L315-368 | 候选清单无 Windows 路径（无 python.exe/C:\Python/conda Windows 落点），Windows 开发机必降级 | 补 Windows 路数（where python 解析、注册表、%USERPROFILE% 路径） |
| 5 | executePythonInSandbox L413 | destroyForcibly 后未 waitFor 收尸，存在僵尸进程窗口 | 强杀后补 process.waitFor() 收尸 |
| 6 | AiSkillServiceImpl L139 | 一个 name 字段扛两个角色（业务唯一标识 vs 模型工具名），约束不对等 | 与账 1 同源，解耦方案见 4.3 |

### 4.3 演进方向

1. **skill 名字与工具名解耦三方案**：A. 构造时合法化衍生（轻）；B. AiSkill 加独立 toolName 字段（正规）；C. 靠约定（现状的指望，注释不是约束）；
2. **沙箱三步落地**：立即关闭 JSR-223 白名单化 + Python 降权限资源 → Docker 容器池化 → 独立沙箱服务；
3. **现有代码保留为降级层**：真沙箱上线后链路变成"容器沙箱 → 本机进程沙箱 → 回显"多级防线，与全链路"永不断链"哲学一脉相承。

## 五、费曼复盘记录

### 5.1 向量入库复述（88 分）

> 原文："好，我们一个个去看，首先看skill的向量入库，还是先取可用模型，构造实例，通过技能编码，名称，功能描述去构造切片，绑定SKILL_METADATA_TYPES去入库，这个跟之前一样没什么新意"

点评修正：
- ✅ 四步骨架全对（取模型 → 构造实例 → 切片 → 绑定入库）；
- ⚠️ 切片三字段漏了 displayName（name=技能编码 + displayName=显示名称 + description=功能描述）；
- ❌ "没什么新意"不对：这版藏着两个新意——检索侧**首次真正启用 msgType 标签过滤**（与对话记忆切片同库分拣），以及确定性 docId 的 Upsert 覆盖语义。

### 5.2 RAG 检索复述（主线对，角色混）

> 原文："然后再看搜索，根据用户传入的提问进行检索到skill的ids再从数据库里去取出完整的skill列表，然后检索就是传入用户的切片再根据切片'msgType', 'skill_vector'去定位向量数据库里面的skill"

点评修正：
- ✅ 两段主线全对（提问检索 ids → 反查 MySQL 取完整 skill；向量库是目录、MySQL 是正文）；
- ❌ "传入用户的切片"不存在——传的是用户提问**原始文本**，它作为 query 去和 skill 切片做相似度打分；
- ❌ query 和 filter 两个角色搅在一起：msgType=skill_vector 是 **filter**（圈定打分范围），不是"定位的依据"。圈定的是"只和 skill 切片比"，而不是"凭它找到 skill"。

### 5.3 工具嵌入复述（88 分）

> 原文："然后再看，是如何将skill嵌入到对话流程中的，实际上是在构造提示词的时候把skill封装成toolcallback去进行，跟封装工作流为skill的思路类似，通过重写两个核心方法，以skill的名字，描述，前端名，和给模型提供的标准入参格式为工具描述，当模型判定需要执行该skill的时候，通过触发器去调用对应的方法"

点评修正：
- ⚠️ "构造提示词的时候"半对——精确版是**组装工具集（ChatOptions 的 toolCallbacks 列表）**时封装，工具三件套随 ChatOptions 交给模型看，提示词是另一个东西；
- ❌ "封装工作流为 skill"口误——是封装**工作流为 tool**（11-30 的 buildWorkFlowToolCallBack），两者都是"动态业务 → ToolCallback"；
- ✅ 重写两个核心方法（一动一静）、三件套（name/description/inputSchema）、触发器调用全对。

### 5.4 查号钥匙追问 → 高质量质疑

> 追问："当模型判定需要调用skill的时候是拿什么去查号"

答案：拿 `ToolDefinition.name`（当前实现 = skill.getName()）查号——钥匙四环节共用：构造器定义 → AiUtils 按 name 建 Map 索引（putIfAbsent 同名先到先得、后者静默丢弃）→ 清单发给模型 → 模型报同一个 name → Manager 查表命中。

> 追问："但是问题是skill的名字并不一定是工具的名字"

这是全天**最高质量的一问**——戳中设计本质：name 一个字段扛两个角色（业务唯一标识：RAG 反查/DB 唯一键，约束只要唯一；模型工具名：供应商格式/不撞静态工具/模型可稳定复述，约束苛刻）。当前实现把两个角色压进同一个字符串——能跑但脆弱。正确做法：解耦（构造时合法化衍生 / 加独立 toolName 字段）。

### 5.5 执行链复述（主语反了）

> 原文："所有现在是通过skillname去调用相关工具，在沙箱环境里执行代码并像模型输出结果"

点评修正：
- ⚠️ "通过 skillName 去调用"主语反了——skillName 是钥匙不是主体：**模型报 skillName → Manager 查号后调用**；
- ⚠️ "在沙箱环境里执行代码"过度概括——三模式路由里只有 PYTHON 是真进程沙箱，JSR-223 是 JVM 内 eval，SOP 类根本无代码；
- ✅ "向模型输出结果"对：call() 返回 String → Spring AI 包装成 toolResult 塞回消息链。

### 5.6 executor 追问与复述

> 追问："executor是什么"

答案：BiFunction<AiSkill, String, String> 字段——装的不是数据而是函数：吃技能对象和入参 JSON、吐出结果字符串。

> 复述："所以它是一个包装用于包装doExecuteScript"（✅ 方向对，精度校准）

精确版：executor 是 doExecuteScript 的**两层包装**——内层 lambda 做参数适配（把 AiSkill 拆成 scriptType/scriptCode），外层 BiFunction 马甲做函数值化。包装目的不是增强，是改变身份：让私有方法变成可托运的函数货。

### 5.7 环境路由双误解掰正

> 追问："模型通过什么知道会到对应环境执行，doExecuteScript我看也没调用它"

掰正两点：
- **模型不知道也不需要知道**：环境路由的决策者是落库的 scriptType 字段，实现细节对模型是黑盒（换沙箱实现模型零感知）。类比：拨 95588 客服电话，你只知道号码能办业务，客服在哪个工位你无需知道；
- **doExecuteScript 确实被调用了两处**：L133 直通接口直接调用；L139 以 lambda 形态注入 executor 字段，注册时不执行、call() 触发时经 executor.apply 延迟点火——函数当数据托运，时机到了才拆包。

## 附：今日关键词速查

| 词 | 一句话 |
| :--- | :--- |
| SKILL_METADATA_TYPES | skill 向量切片只带 skillId + msgType 两个键的元数据声明表 |
| query vs filter | query=用户提问原文（被打分者），filter=msgType 圈定打分范围（圈定者） |
| 目录库与正文库 | 向量库存切片做检索，MySQL 存完整 skill（scriptCode 等）做反查 |
| ToolDefinition.name | 查号钥匙，定义/索引/报号/查表四环节共用 |
| 一个字段两角色 | skill.name 同时当业务标识和工具名，约束不对等需解耦 |
| BiFunction | 函数式接口马甲，让函数能当字段存、能传递（函数值化） |
| executor | 回调类抽屉里的执行单，lambda 托运、call() 拆包 |
| 三模式路由 | SOP 文本规约 / PYTHON 子进程沙箱 / JSR-223 引擎评估 |
| 三段式探查 | 缓存闸门 → 五路候选清单 → print('OK') 实测三关 |
| 伪沙箱 | 只有进程隔离和超时强杀，无权限隔离——判断标准是权限边界 |
| 真沙箱三要素 | 资源限制 + 权限隔离 + 逃逸防护 |
| Docker 七面旗 | --rm/--network=none/--read-only/--user nobody/--memory/--pids-limit/--cap-drop=ALL |
| fail-safe | 所有异常路径都包装成字符串回喂模型，永不断链 |
