# NexusMind 智能体编排中台

> Java 版 Dify / FastGPT —— 基于 Spring AI 的通用 AI 智能体平台，业务解耦、能力可插拔。

通过配置把「模型 + 角色 + 工具 + 知识 + 技能 + 工作流 + 外部 MCP」装配成可执行智能体，提供 **普通对话 / 自主规划（Planning）/ 确定性工作流（AI Graph）** 三种执行模式。

## 界面预览

| 模型配置（多供应商统一管理） | 智能体工作台（对话 + 自主规划 + 工作流） |
|---|---|
| ![模型配置](docs/images/preview-model-config.png) | ![智能体工作台](docs/images/preview-workbench.png) |

| 自主规划（实时展示执行进度） | 工作流编排（可视化节点画布） |
|---|---|
| ![自主规划](docs/images/preview-planning.png) | ![工作流编排](docs/images/preview-workflow.png) |

## 核心特性

| 模块 | 说明 |
|---|---|
| **Planning 自主规划** | 外部化工作记忆：执行状态以对象账本承载、每步仅回灌 150 字摘要，5 步任务上下文回灌量实测降低约 82%；配 10 步熔断 + 反思重规划 |
| **AI Graph 图编排** | SpEL 条件表达式存库热插拔、checkpoint 每步快照 + 四态状态机，支持人工审批挂起与断点续跑 |
| **Skill 动态技能** | 按语义召回动态挂载，脚本按类型分路由沙箱执行（Python 子进程防注入 + 超时强杀、Groovy/JS 走 JSR-223） |
| **MCP 外部生态** | SSE / Streamable HTTP / Stdio 三协议接入 + 连接池化，外部工具自动翻译为 ToolCallback |
| **RAG 切片与检索** | 多策略切片（语义/段落/Markdown QA 等）+ 两段式检索（粗筛放大 ×4 → rerank 精排 → token 预算裁剪） |
| **对话记忆** | 短期 Redis + 长期异步向量化沉淀，写入相似度去重 + 检索时间衰减重排 |
| **可观测性与评测** | 全链路 trace（模型调用 + 工具调用落库）+ 自建评测集，实测工具调用 100%、RAG 100%、记忆召回 75% |

## 架构

```mermaid
flowchart TB
    U[用户] --> C[聊天主链路 /chat/message/send-stream]
    C --> M1[普通模式: 直接对话]
    C --> M2[Planning: Plan-Execute-Reflect 闭环]
    C --> M3[AI Graph: 图节点状态机]
    M2 --> T[统一 ToolCallback 工具箱]
    M3 --> T
    T --> A["@Tool 静态工具"]
    T --> S[Skill 沙箱]
    T --> MC[MCP 外部服务]
    T --> W[工作流]
    C --> K[RAG 知识库: 切片 + 检索]
    C --> MEM[记忆: Redis + Qdrant]
    C --> TR[trace 落库]
```

## 技术栈

Java 17 · Spring Boot 3 · Spring WebFlux（Reactor）· Spring AI · Qdrant · MySQL + MyBatis-Plus · Redis · MinIO · MCP · Tika · Reactor Netty · SSE

## 快速开始

### 1. 前置依赖

- MySQL 8（库名 `agent-law`，建表 SQL 见 `docs/sql/`）
- Redis
- Qdrant（向量库）
- MinIO（文件存储）

### 2. 配置

```bash
cp src/main/resources/application-dev.yaml.example src/main/resources/application-dev.yaml
# 编辑 application-dev.yaml，填入数据库 / Redis / Qdrant / MinIO / 模型 API Key
```

`application-dev.yaml` 已被 `.gitignore` 排除，填入的密钥不会提交。

### 3. 启动

```bash
./mvnw spring-boot:run
```

### 4. 评测

```bash
# 启动应用后
python docs/eval/eval_runner.py --skip-planning
```

## 文档

- `docs/` — 开发日志与模块总结
- `docs/eval/` — 评测集与评测脚本
- `docs/sql/` — 建表 SQL

## License

[MIT](LICENSE)
