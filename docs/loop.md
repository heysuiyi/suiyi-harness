# 模型接入与运行结果

[设计首页](README.md) · [工作区与会话](workspace.md) · [完整示例](../README.md#构建和运行)

## 一次模型决策

接入方实现 [ModelClient](../src/main/java/online/putl/harness/client/ModelClient.java)，通过 `Harness.builder().model(client)` 交给框架。每轮接收一份 [ModelRequest](../src/main/java/online/putl/harness/client/ModelRequest.java)，只返回一个 [Decision](../src/main/java/online/putl/harness/client/Decision.java)。

| 返回动作 | 运行时处理 |
| --- | --- |
| `Use(call)` | 核对本轮工具声明、调用 ID、参数、目标和权限。保存工具结果后重新整理下一轮输入 |
| `Ask(question)` | 返回 `NEEDS_INPUT`，宿主收集答复并显式组织下一次请求 |
| `Finish(answer, changes)` | 检查阶段验收条件，按角色权限和成果版本提交变更。只回答时使用 `Finish(answer)` |

渠道支持原生工具时，分别发送 `messages()`、`tools()` 和 `observations()`。保留调用 ID 和工具交换顺序。纯文本渠道可按 `context().blocks()` 的类型和来源渲染。两种方式选一种，避免重复发送。网关凭证、超时、错误处理和协议校验由宿主负责。

## 每轮模型能看到什么

默认问答只有用户的 `task` 和轮次 `@turn`。工作区和角色可以提供可信指令、位置、事实、工具声明、可选资料和获准发送的历史。只有允许发布成果的角色才会在轮次信息中看到可写的成果键。文件内容、工具反馈以及技能摘要按数据处理。

`contextBudget(...)` 限制一轮输入块的文本总长度，单位是 UTF-16 码元。必需材料优先，放不下时停止调用模型。可选数据按优先级选取，最近一次工具结果必须保留。`trace()` 记录实际尝试过的模型请求的成本与选材来源。真实渠道的 token 计量和输出预留需由接入方核对。

### 撤权后的历史

`view.disable("edit")` 阻止本轮执行该工具。需要禁止向模型继续发送以前的读取结果时，在工作区注册 `context.authorizingRequests(...)`，对已选入的完整请求复核当前权限，返回 `false` 时本轮停止。工具请求、用户审批与最终写入分别在对应边界复核，见[开关、授权与写入](workspace.md#开关授权与写入)。

### 按版本分段读取

[TextSnapshot](../src/main/java/online/putl/harness/runtime/workspace/TextSnapshot.java) 保存逻辑相对路径和内容。文本版本取自 UTF-8 内容的 SHA-256。目录和规则引用由宿主决定如何使用。文件系统中的可信规范可用 [ProjectEnvironment](../src/main/java/online/putl/harness/runtime/environment/ProjectEnvironment.java) 按角色和路径加载。

[SnapshotReader](../src/main/java/online/putl/harness/runtime/tool/SnapshotReader.java) 接收 `path`、`version` 和 `start` 三个字符串。首次读取使用空版本和 `"0"`，续读使用上一页返回的版本和 `next`，直到 `next=EOF`。区间是 UTF-16 半开区间，每页至少允许两个码元。遇到 `CHANGED` 或 `MISSING` 时停止拼接旧片段。负偏移、越界、切开代理对或未带版本续读会产生 `FAILED` 观察。

### 核对本轮可见的正文

[TextEvidence](../src/main/java/online/putl/harness/runtime/observation/TextEvidence.java) 标明资源、版本、表示形式和 `[start, end)` 范围，正文在工具输出中的起点为 `offset`。可信读取端负责提供这些字段。空页或缺少来源信息的输出没有正文证据。

| 要核对的事实 | 使用的数据 |
| --- | --- |
| 当前角色在会话里是否读过指定范围 | `context.reads(role).covers(...)` |
| 哪些原始工具结果已在本阶段返回 | `RunResult.observations()` |
| 哪些片段实际选入本轮请求 | `ModelRequest.observations()` 中的 `evidence()` |

可以将 `CompletionChecks.shows("read", "input", version, "text", 250, 255)` 作为阶段验收条件。最终请求中至少有一段同版、同表示的正文完整覆盖指定区间才会通过。这个检查只证明请求包含该片段。外部版本是否仍有效、回答是否正确需要单独验证。参见[正文证据测试](../src/test/java/online/putl/harness/workflow/EvidenceContractTest.java)。

## 进度与取消

[流式示例](../examples/streaming/Streaming.java) 实现 `StreamingModelClient`。适配器只向回调发送新增的可展示文本，正常结束后返回完整决策。工具用 `Tool.StreamingHandler` 报告进度，最终的 `Observation.Output` 才会进入历史。增量不消耗额外轮次，也不会成为下一阶段的输入。

工作区通过 `context.communication(...)` 绑定宿主渠道。`progress(role, delta)` 根据角色和运行 ID 路由进度。回调同步执行，结束后的片段会被忽略。`cancelled()` 可接入宿主取消信号或 `Deadline`。协作式取消无法主动打断阻塞的网络请求，渠道应设置超时并清理连接。

在仓库根目录用 PowerShell 验证完整响应。删去结束标记可模拟断流。

```powershell
@("data: Hello", "", "data:  world", "", "data: [DONE]", "") | java -cp target/classes examples/streaming/Streaming.java
```

## 返回状态与重试

| `RunResult.status()` | 宿主处理 |
| --- | --- |
| `COMPLETED` | 使用 `message()`。`committedVersion()` 是本次任务的成果版本，外部文件和数据库有各自的版本 |
| `NEEDS_INPUT` | 向用户展示问题，补齐信息 |
| `REJECTED`、`DENIED` | 检查验收条件或请求权限。单次工具调用被拒绝时，模型可先收到 `DENIED` 观察并调整下一步 |
| `TURN_LIMIT`、`CONTEXT_LIMIT` | 检查轮次和必需材料成本。最后一轮可能已经执行工具 |
| `CONFLICT` | 核对成果版本及 `checkedArtifact` 指定的输入条件 |
| `DUPLICATE_CALL` | 同一阶段内复用了调用 ID，重复动作已被拦截 |
| `NO_PROGRESS` | 启用重复检测的执行循环发现连续相同的成功读取 |
| `CANCELLED` | 取消信号、线程中断或回调取消 |
| `MODEL_FAILED`、`RUNTIME_FAILED` | 检查模型网关、工作区配置和宿主回调 |

**失败不会撤销已经发生的外部操作。** 运行时不会自动重放请求。宿主应按业务回执核对结果，避免重复写入。`RunResult` 只返回最后实际执行阶段的记录。如果预算在阶段之间耗尽，返回空记录的停止结果，保护上一角色的私有数据。
