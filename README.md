# Enterprise Knowledge Agent

基于 Java 的知识库问答项目。用同一套文档和问题对比不同的检索、上下文管理与回答生成策略。

本仓库从 [nageoffer/ragent 的 `896390dc` 快照](https://github.com/nageoffer/ragent/tree/896390dc0668fb175dd054bc7a49f2fabf59bec4) 独立导入，沿用 [Apache License 2.0](LICENSE)。原作者及贡献者的工作见 [上游提交记录](https://github.com/nageoffer/ragent/commits/896390dc0668fb175dd054bc7a49f2fabf59bec4/) 和 [原项目说明](README.upstream.md)。导入时调整了项目展示名称、仓库链接、说明文档和本地文件忽略规则。Java 包名、Maven 依赖坐标、数据库结构和 API 路径保留原约定。

## 从哪里开始

`main` 保留初始化版本。以下实验各自在分支中维护，切换分支后可查看实现与测试。

| 想验证的问题 | 分支 |
| --- | --- |
| 对话变长后，如何保留用户早期提出的约束与更正？ | [上下文工程](https://github.com/Zhi-Xiang-Guo/enterprise-knowledge-agent/tree/feature-20261215-context_engineering) |
| 小块便于检索，如何在回答时补回上下文？ | [分块与上下文扩展](https://github.com/Zhi-Xiang-Guo/enterprise-knowledge-agent/tree/feature-20261213-advanced_chunking) |
| 错误发生在召回、重排还是生成阶段？ | [RAG 评测](https://github.com/Zhi-Xiang-Guo/enterprise-knowledge-agent/tree/feature-20261213-rag_evaluation) |

## 阅读代码

- **Workflow** 从 [StreamChatPipeline](rag/src/main/java/com/nageoffer/ai/ragent/rag/service/pipeline/StreamChatPipeline.java) 开始。它读取会话历史，改写当前问题，识别意图，再根据检索到的证据生成回答。
- **Agent** 由 [Agent 模块](agent) 管理对话和工具调用。知识库搜索经过 [KnowledgeSearchFacade](rag/src/main/java/com/nageoffer/ai/ragent/rag/service/KnowledgeSearchFacade.java)。
- **模型调用** 由 [infra-ai](infra-ai) 提供。模型、数据库和检索配置见 [application.yaml](bootstrap/src/main/resources/application.yaml)。

## 本地开发

1. 参照[上游开发环境说明](https://nageoffer.com/ragent/local-dev/)准备依赖服务。使用本地配置或环境变量提供凭据，避免将真实密钥或私有数据写入仓库。
2. 使用 JDK 21 和 Maven 导入根目录的 [pom.xml](pom.xml)，运行 [RagentApplication](bootstrap/src/main/java/com/nageoffer/ai/ragent/RagentApplication.java)。后端默认端口为 `9090`。
3. 在 [frontend](frontend) 目录执行 `npm ci` 和 `npm run dev`，访问 [localhost:5173](http://localhost:5173)。

对比不同分支时，请核对索引结构和数据库脚本，使用独立测试数据。
