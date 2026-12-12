# 流式输出

[多轮运行](loop.md) · [串行工作流](collaboration.md) · [可直接运行的示例](../examples/streaming/Streaming.java)

`AgentLoop.runStreaming` 在模型生成文本和工具执行期间逐段调用宿主传入的接收器。方法本身同步返回 `RunResult`。**增量用于预览，发布和交接以最终状态为准。** 流式输出可以早于验收、版本冲突或取消。只允许展示已验收结果的场景应使用 `run`。

## 从现有渠道接入模型

让渠道适配器实现 [StreamingModelClient](../src/main/java/online/putl/harness/client/StreamingModelClient.java)。它仍可直接传给 `AgentRuntime.agent`。下例假设宿主已有 `gateway`，其 `stream` 方法接收请求和文本回调，消费完响应后返回一个 `Decision`。

```java
StreamingModelClient client = gateway::stream;
var agent = runtime.agent(profile, environment, tools, client);
var deadline = Deadline.after(Duration.ofSeconds(30));
var result = agent.runStreaming(task, 4, deadline, delta -> {
    if (delta.source() == StreamDelta.Source.MODEL) {
        view.appendDraft(delta.runId(), delta.turn(), delta.text());
    } else {
        view.showProgress(delta.runId(), delta.turn(), delta.text());
    }
});
if (result.status() == RunResult.Status.COMPLETED) {
    view.replaceDraft(result.message());
} else {
    view.discardDraft();
    view.showStatus(result.status());
}
```

1. 在 `stream(request, onText)` 中打开本轮响应，按渠道格式解码。每次只把新增、允许展示的文本传给 `onText.accept(text)`。保留空格和换行，空字符串不会产生回调。若渠道返回累计文本，由适配器提取增量。
2. 在适配器内部组装完整工具参数并检查终止原因。工具参数碎片、内部推理、凭证和原始报文不要转给接收器。正常结束后只返回一个 `Use`、`Ask` 或 `Finish`。允许只返回决策，全程没有文本。
3. 响应截断、意外断流或解析失败时抛出异常。不要把已收到的部分文本拼成成功结果。适配器负责限制缓冲大小，配置传输超时，并在正常结束、失败或取消时关闭上游连接。

单参 `ModelClient` 仍可配合 `runStreaming` 使用，其完整答复不会被拆分重放。流式客户端配合 `run` 时只使用最终决策。调用次数、授权、重复检测、上下文预算和验收规则在两种入口下相同。每轮只有一次模型请求，增量条数不消耗额外轮次。

## 工具进度

使用 `Tool.StreamingHandler` 显式报告进度。下例假设宿主已有带授权检查的读取工具定义和有界读取函数。

```java
Tool.StreamingHandler handler = (invocation, report) -> {
    report.accept("开始读取");
    String text = readBounded(invocation);
    report.accept("读取结束");
    return new Observation.Output(text);
};
var reader = new Tool(spec, authorize, handler);
```

只有已通过授权并进入处理器的调用才能上报。进度带 `TOOL` 来源，不自动包含调用参数或工具返回值。只有最终 `Observation.Output` 会生成成功观察并参与下一轮输入。自定义 `TurnRuntime` 可以在带 `Tool.Attempt` 的 `execute` 重载中先调用 `markStarted()`，再用 `report(text)` 上报。

## 接收、取消和失败

- 每个 [StreamDelta](../src/main/java/online/putl/harness/core/StreamDelta.java) 带运行 UUID、从 1 开始的轮次、来源和文本。可按 UUID 与轮次关联 [RunEvent](loop.md#核对工具是否已经执行)。诊断事件、输入轨迹和运行历史不额外保存预览。不要把含正文的增量对象直接序列化到诊断日志。
- 接收器在生产者调用它的线程上同步执行，返回后生产者才能继续。适配器可以从工作线程发送，但须保证顺序并在返回决策前完成发送。库不建立后台队列。每次模型请求和工具执行结束后关闭对应回调，迟到的片段会被忽略。接收器不能等待当前运行完成。
- 取消信号和线程中断在发送前后检查。接收器抛出 `CancellationException` 会停止运行，其他 `RuntimeException` 表示输出交付失败。两种情况都会通知生产者停止，即使生产者捕获异常后返回决策，运行也不会继续执行该决策。协作式取消无法主动打断阻塞的网络读取。

| 情况 | 运行结果 |
| --- | --- |
| 请求授权或预算检查未通过 | 本轮无预览、无模型调用、无新增轨迹 |
| 网关已发送片段，随后抛出普通运行时异常或返回空决策 | `MODEL_FAILED`，保留之前完成的工具交换 |
| 接收器取消、截止时间耗尽 | `CANCELLED`，停止后续派发 |
| 接收器发生其他运行时异常 | `RUNTIME_FAILED`，异常详情不传给生产者 |
| 返回完整提案，验收失败或工作区已变化 | `REJECTED` 或 `CONFLICT`，该提案未提交 |

工具已经开始后中断，外部操作可能已经生效。根据 `ToolFinished` 和业务回执核查状态。正常返回的观察仍然保留，运行库不会自动重试。

## 按阶段接收

```java
var outcome = workflow.runStreaming(6, deadline, (stage, delta) ->
        view.preview(stage, delta.runId(), delta.turn(), delta.source(), delta.text()));
```

每个阶段有独立的运行 UUID 和观察记录。仅宿主接收带阶段名的输出，下一角色只读取获准访问的已发布成果。各阶段共享总轮次和取消信号，某阶段停止后不启动下一阶段，已完成的提交仍保留。

回归用例见[模型增量](../src/test/java/online/putl/harness/core/StreamingModelTest.java)、[工具进度](../src/test/java/online/putl/harness/core/StreamingToolTest.java)和[串行交接](../src/test/java/online/putl/harness/orchestration/WorkflowTest.java)。
