# 真实 MCP 接入验收

本目录验证两条实际链路：

1. `Ragent → 本地 MCP Server → GitHub 公共 REST API`：公开仓库概况与 Issue 搜索，无 token。
2. `Ragent → https://mcp.deepwiki.com/mcp`：公开仓库文档目录，以及配置中提供的文档内容、源码问答工具。

第一条是本仓开发的 GitHub 公共适配器，不能称作 GitHub 官方 MCP 已通过鉴权验收。官方远端配置另行提供，默认关闭。

## 启动

本地 `.env` 沿用项目现有模型配置；不要将密钥提交 Git。Compose 已配置 `SPRING_PROFILES_INCLUDE=mcp-public`，同时保留内部业务服务的用户身份传递。

```sh
docker compose -f compose.local.yaml build backend mcp-server
docker compose -f compose.local.yaml up -d --no-deps mcp-server backend
```

独立启动 JAR 时可设置 `SPRING_PROFILES_INCLUDE=mcp-public`、`MCP_DEFAULT_URL=http://localhost:9099`。覆盖 servers 列表会替换整个列表，应保留仍需使用的原有服务。

## 验证

```sh
# 真实 MCP 协议 + 真实模型 Agent SSE
python3 resources/regression/external-mcp/smoke.py

# 只验证真实 MCP 协议，适用于模型暂不可用时
python3 resources/regression/external-mcp/smoke.py --direct-only
```

脚本默认读取本地后端 `http://127.0.0.1:9090/api/ragent` 与 MCP `http://127.0.0.1:9099/mcp`。可通过 `RAGENT_URL`、`RAGENT_USER`、`RAGENT_PASSWORD`、`RAGENT_MCP_URL` 覆盖。应用登录凭证只保存在脚本内存中。

检查内容：

- 真实 initialize、分页 tools/list、tools/call，保留服务端实际 Schema 和原始返回。
- GitHub 数据明确标记真实公共 API 来源、查询时间、仓库标识和链接；Issue 列表排除 PR。
- 新会话中先 `search_tools`，然后调用 GitHub 的两个业务工具。
- 另一个新会话先搜索，再读取 DeepWiki 文档目录。
- 原 GitHub 会话再次查询时复用发现状态，无需重新搜索。
- 任一工具失败、确认意外出现、缺少正常结束事件或调用顺序不符均导致失败。

每次的原始 JSON、SSE、耗时及汇总写入 `results/<时间>/`，已加入 Git 和 Docker 构建忽略规则。每次重跑会新建证据目录，不覆盖失败记录。

## 发现并修正的问题

- DeepWiki 当前实际暴露的问答工具名是 `ask_wiki_question`；按真实 `tools/list` 配置，未沿用旧名称。
- 首次 GitHub 搜索也可能召回 DeepWiki。验证 DeepWiki 首次发现必须用新会话，不能要求已发现的工具重复搜索。
- 真实模型曾向 Issue 查询传入排序参数，参数校验阻止了未知字段。随后将 GitHub 支持的 `sort` / `direction` 正式加入 Schema，并验证枚举和 HTTP 参数传递，没有关闭参数校验。

实现背景、流程图、权限和版本边界见 [Tool Search 设计说明](../../../docs/tool-search.md)。

## 2026-09-30 当前验收记录

当前代码已打包到本地 `ragent-backend` 和 `ragent-mcp-server`，两者健康；前端继续使用现有容器。后台实际发现了 29 个远端工具，外部服务按配置自动进入目录，内部业务仍按意图节点挂载。

| 验证项 | 结果及证据 |
| --- | --- |
| Agent 标准测试 | 312 项：310 通过、2 跳过，无失败 |
| MCP Server 标准测试 | 50 项：49 通过、1 跳过，无失败 |
| GitHub MCP 协议及真实数据 | 仓库概况、Issue 查询通过；最新一次完整直连证据 `results/20260930-192102/` |
| DeepWiki MCP 实际工具 | 目录、全文、问答均通过；全文/问答证据 `results/20260930-192651/` |
| 真实模型：先搜索再查 GitHub | 通过，9.67 秒，`results/20260930-182841/agent-01-github.json` |
| 真实模型：同会话调用已发现的 DeepWiki | 通过，5.98 秒，`results/20260930-182841/agent-02-deepwiki.json` |
| 最新整轮模型验收 | **按用户要求暂不执行**：Gateway 接口返回 HTTP 403，发生在模型请求阶段，见 `results/20260930-192102/agent-01-github.json` |
| 独立真实 Runtime 测试 | **未完成**：公开 GitHub API 随后达到匿名限流，仓库调用返回错误；不计为通过 |
| 最新 Docker 技能/确认/重启全链路 | **按用户要求暂不执行**：需要 Gateway 模型；对应确定性集成测试通过，不冒充 Docker 实测 |
| GitHub 官方 MCP 鉴权 | 未执行：没有提供 token，默认关闭；公开 GitHub 适配器的结果不用于证明此项 |

标准测试合计 362 项，359 通过、3 跳过。跳过项分别需要专用 PostgreSQL 测试连接、`YDC_API_KEY`、或显式启用真实 MCP 测试。汇总在 `results/verification.json`。不把已知失败的真实外部测试归入“全部通过”。

1000 个合成工具的确定性测试：Recall@5 为 1.00，多工具召回通过；全目录估算 64902 Schema tokens，单次选中集合估算 320；最新一次 100 次查询耗时 145 ms。此数据是短 Schema 合成夹具、字符估算和单次本机测试，不是实际业务准确率、模型计费或受控性能对比。常见词可能仍命中整个目录，倒排结构不能保证每个查询都更快。

Gateway 返回的是供应商 HTTP 403。GitHub 返回了匿名 API 限流及 reset 时间，本次响应换算为北京时间 2026-09-30 20:08:04；以之后的真实响应为准。脚本不会改用模拟返回来掩盖这两类失败。

外部条件恢复后补跑：

```sh
# 真实 MCP + 生产 Catalog/Middleware/Proxy，使用确定性模型驱动器，不依赖 Gateway。
# 这仍是外部服务测试，不等同真实 LLM 评测。
RAGENT_LIVE_MCP=true mvn -pl agent -am test \
  -Dtest=ExternalMcpRuntimeLiveTest -Dsurefire.failIfNoSpecifiedTests=false

# Gateway 可用后，真实 LLM 验收
python3 resources/regression/external-mcp/smoke.py

# 仅本地模拟请假服务的技能、批准/拒绝、重启续跑
python3 resources/regression/tool-search/smoke.py \
  --approval-fixture --restart-container ragent-backend
```

真实 Runtime 测试结果写入 `agent/target/external-mcp-live.json`；它断言首次隐藏、搜索后披露、真实远端执行、压缩删除搜索消息后换 Agent 复用、另一会话仍隐藏。当前受限流影响尚未完成整个测试。
