# MCP 日志本地压缩 demo

`client.callTool()` 调用 MCP Server，返回的是本地 `CallToolResult`，并不会直接调用 LLM。当前项目的转换点在 `agent/.../tool/McpToolProxy.java`：

```java
return Mono.defer(() -> client.callTool(remoteName, param.getInput(), meta))
        .map(raw -> DemoLogResultReducer.reduce(remoteName, raw)) // 本次新增
        .map(McpContentConverter::convertCallToolResult)
        // 保留原有状态转换、错误和取消处理
```

ReAct Runtime 接收 `ToolResultBlock` 后，将工具结果带进下一轮模型请求。压缩必须在这之前执行。这里用普通 Java 做解析和改写，无模型调用，也不是 gzip/base64。

## 一键运行：不需要数据库或 LLM 密钥

在仓库根目录运行（JDK 17+、Python 3，首次构建需要获取 Maven 依赖）：

```bash
bash resources/demo-log-compression/run.sh
```

脚本在本机随机端口启动仅包含模拟日志工具的 HTTP MCP Server，执行 `initialize → tools/list → tools/call`，再通过项目真实 `McpToolProxy` 调用一次相同的确定性数据，核对字段可还原，并自动关闭服务。两次调用用于对比，不是一次查询需要调用两次。

测试服务单独加载空配置，不读取应用里的数据库或模型连接配置；它不启动完整 Agent，也不验证 LLM 的分析质量。

本机实测结果：

```text
HTTP MCP + McpToolProxy: PASS
rawChars=2966
contextChars=1417
charSaving=52.23%
rows=16
losslessRoundTrip=PASS
```

查看 `results/raw.json`（远端原始页）、`results/context.json`（Proxy 返回的模型可见正文）、`results/metrics.txt`。这些文件只有固定模拟日志，每次运行覆盖；它们不是生产 Raw Result Store。

## MCP 工具与默认 3k 的含义

`mcp-server/.../common/DemoLogQueryMcpExecutor.java` 注册只读 `demo_query_logs`，总共生成 100 行固定的模拟支付日志。默认返回 **最多 3000 字符、约 3k 的完整 JSON 页**，不会为了凑长度切断 JSON 或日志行。3k 指 `content[0].text`，不包含 HTTP/JSON-RPC 包装层，也不表示 3k token 或 3KB。

```json
{"name":"demo_query_logs","arguments":{"traceId":"demo-trace-001","maxChars":3000,"offset":0}}
```

- `traceId` 可省略；已知样本是 `demo-trace-001`、`demo-trace-002`，各 50 行。
- `maxChars`：512..30000，默认 3000。
- `offset`：匹配结果中的行偏移。将 `next_offset` 作为下一次 `offset`，保持同一个过滤条件；`has_more=false` 时结束。
- `total_count` 是过滤后总行数，`returned_count` 是当前页行数。分页会限制本页数据，客户端压缩本身不会进一步删行。模型只能依据已获取页面推理，不能将一页计数误当全量异常数量。

## 本地字段压缩怎样做

远端原始行：

```json
{"event_timestamp":"2026-10-01T10:00:03+08:00","log_level":"ERROR","service_name":"payment-service","trace_id":"demo-trace-001","log_message":"TimeoutException: account-service exceeded 2000ms"}
```

客户端统一公共字段，并给数组列定义一次名称：

```json
{
  "shared": {"service_name":"payment-service","trace_id":"demo-trace-001"},
  "columns": ["event_timestamp","log_level","log_message"],
  "rows": [["2026-10-01T10:00:03+08:00","ERROR","TimeoutException: account-service exceeded 2000ms"]]
}
```

完整输出还保留分页元信息，并使用 `ragent.demo.logs.table.v1` 标识新表示。还原方式是将每一行按 `columns` 映射为对象，再合并 `shared`。服务名或 trace 不全相同时，不提取为公共字段。每行的时间、级别、消息和次序都保留，异常在末尾也不会被裁掉。

Reducer 仅处理远端原名 `demo_query_logs` 且内容版本匹配的单文本结果。工具别名 `log_demo__demo_query_logs` 仍正常压缩，因为 Proxy 使用远端原名选择策略。错误结果、未知字段、不合法 JSON、多块内容、带 `structuredContent` 的结果，以及压缩后反而更大的结果都原样通过。保留 MCP 错误标志、结果 `_meta`、文本 annotations 和文本 `_meta`。

目前是一个便于阅读的 demo 策略。后续可将这一行扩成 `ToolResultReducerRegistry.reduce(serverName, remoteName, raw)`，按服务 + 工具 + 输出契约选 reducer；不要对所有工具 JSON 盲目改字段。

## Prompt 瘦身、字段压缩和摘要是不同操作

运行 `python3 resources/demo-log-compression/prompt_and_fields.py`：

| 示例 | 原始字符 | 压缩后字符 | 字符减少 |
| --- | ---: | ---: | ---: |
| `请你仔细认真地帮我详细分析以下内容` → `分析：` | 17 | 3 | 82.35% |
| 1000 个固定点 `{point_x_coordinate:1, point_y_coordinate:2}` → columns + rows | 48001 | 6064 | 87.37% |
| 默认模拟日志页 | 2966 | 1417 | 52.23% |

点例使用标准 JSON、紧凑分隔符，压缩长度包含列名字典。合法的数组表示是 `[[1,2],[1,2]]`，`{[1,2],}` 不是合法 JSON。你提到的 20000 → 8000 是另一组假设长度，不能套用于所有数据，也不据此认定特定公司的实测效果。

字符节省不等于 token 节省；中文、英文、数字与标点的分词不同。需要目标模型 tokenizer 或两次同条件请求的 usage 才能报告 token 节省。本 demo 不估造 token 数。

Prompt 瘦身应在 prompt 模板层手工去掉冗词，同时保留任务、约束和输出要求。不能将任意复杂 prompt 自动替换为“分析：”。本次只展示对比，不修改现有 Agent 系统提示词。

筛选 ERROR、去重、聚合、摘要属于可能有损的结果缩减，不是这里的无损字段表示变换。后续处理大型真实日志时，可以在这个接入点加上按用户/会话隔离且有 TTL、容量上限的原文存储，以及可受控读取的 `read_result` 工具，再进行带计数和遗漏标记的缩减。本 demo 没有实现这套存储/回读，也没有实现执行模型生成代码的 Sandbox / Code Mode。

## 接入正常 ragent 聊天

1. 按项目原有方式运行编译后的 `mcp-server`（默认 9099）；新工具会通过 Spring 注册。
2. 启动 bootstrap 时加入 `SPRING_PROFILES_INCLUDE=log-demo`，加载新增的 `application-log-demo.yaml`。该 profile 为日志工具启用白名单自动发现，现有默认配置不自动导入所有新工具。
3. 在聊天中输入：“分析模拟支付日志 demo-trace-001 的异常，必要时继续翻页。”搜索会发现 `log_demo__demo_query_logs`，Proxy 自动执行本地压缩。

profile 中的 `servers` 是整张列表；如果还启用了 `mcp-public` 或其他 MCP profile，需要合并配置，避免列表覆盖。真实聊天仍依赖原有后端服务及可用模型，本次验收到模型调用前为止。

## PlantUML 与验证

时序图源码：[`../../docs/examples/mcp-log-compression.puml`](../../docs/examples/mcp-log-compression.puml)。图中 LLM 往返展示正常 Agent 的接入位置；一键 demo 本身不调用 LLM。

定向回归（JDK 17+）：

```bash
./mvnw -pl agent,mcp-server -am test \
  -Dtest=DemoLogResultReducerTest,DemoLogQueryMcpExecutorTest,McpToolProxyTest,McpHttpProtocolTest \
  -Dsurefire.failIfNoSpecifiedTests=false -Dspotless.skip=true
```

覆盖默认预算、JSON 完整性、过滤分页无重复无遗漏、非法参数、字段往返、末尾异常、不同 trace、未知/混合结果旁路、错误与取消，以及真实 MCP HTTP 协议和 Proxy 流程。

协议背景：[MCP tools/call 和 Tool Result](https://modelcontextprotocol.io/specification/2025-06-18/server/tools)。`content` 和 `structuredContent` 都是工具结果数据，后者并不天然保证不会被 Host 转给模型；必须以实际 Runtime 转换链为准。因此本 demo 对已有结构化输出工具先保留原样。
