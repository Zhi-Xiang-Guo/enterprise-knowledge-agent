# 工具搜索 Docker 自测

对已启动的本地演示环境，通过登录和 Agent SSE API 验证真实模型调用；不重置数据库。需已配置 `leave_query` 及 `learning-demo` 意图根节点，模型供应商可用。

```sh
python3 resources/regression/tool-search/smoke.py
```

默认验证首次搜索后查询、同会话复用、新会话重新发现、无匹配结果。可用 `RAGENT_URL`、`RAGENT_USER`、`RAGENT_PASSWORD` 指定环境，凭证只留在内存，不写入结果。

仅针对仓库自带的本地模拟 MCP 服务，增加技能和确认流程验证：

```sh
python3 resources/regression/tool-search/smoke.py \
  --approval-fixture --restart-container ragent-backend
```

这个选项临时注册模拟 `leave_submit` 意图与技能，验证加载技能、等待确认、重启后批准继续、拒绝不执行。脚本的 `finally` 只删除本次创建的技能和意图；对话证据保留。不要针对真实请假服务运行该选项。`--restart-container` 会重启指定的本地后端容器。

每次运行的 SSE、耗时与汇总写入 `results/<时间>/`，该目录不提交 Git。出现断流、失败工具、工具次序不符或缺少确认会以非零状态退出。真实模型可能有输出波动；这套少量冒烟用例不代表准确率或负载测试。

实现与边界见 [设计说明](../../../docs/tool-search.md)。

## 2026-09-30 本机验收

分支：`feat/tool-search-deferred-schema`。Docker 后端已更新，前端 HTTP 200，后端/MCP/前端容器健康。

| 场景 | 结果 |
| --- | --- |
| 新会话自然语言查询年假 | `search_tools` → `leave_query`，正常完成 |
| 同会话再次查询 | 复用 `leave_query`，未再次搜索 |
| 另一新会话查询 | 重新 `search_tools` → `leave_query` |
| 搜索“星际飞船” | 空工具列表，无业务调用 |
| 技能加载 → 系统确认卡 → 重启后批准 | `leave_submit` 成功执行一次 |
| 技能加载 → 系统确认卡 → 拒绝 | 无成功的业务工具调用 |

临时意图与技能均已清理，未删除测试对话。最初的审批用例因技能标识格式及模型文字确认行为未通过；修正测试夹具后，审批与重启路径通过。基础四项证据位于 `results/20260930-110709/`，审批两项位于 `results/20260930-110813/`，统一校验记录为 `results/verification.json`（均为本地忽略文件）。

Agent 模块最终运行 292 项测试：291 通过、1 项可选 PostgreSQL Dashboard 测试因未提供专用连接参数而跳过；没有失败。全 reactor 另有 15 项既有 RAG Spring 集成测试因缺少 `DashboardService` 装配而报错，没有将其计入通过结果。
