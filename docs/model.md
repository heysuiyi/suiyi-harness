# 用一次模型调用取得增量和完整消息

```java
import online.putl.harness.model.ModelClient;
import online.putl.harness.model.message.AssistantMessage;

var client = ModelClient.of((request, output) -> {
    output.text("我们");
    output.text("马上出发。");
    return AssistantMessage.text("我们马上出发。");
});

var call = client.generate("精简这句话").onText(System.out::print);
AssistantMessage answer = call.result();
```

只取最终消息可直接调用 `client.generate("精简这句话").result()`。上例使用本地模拟响应，换成真实网关时实现 [ModelAdapter](../src/main/java/online/putl/harness/model/ModelAdapter.java)。已经有同步方法的网关可以用 `ModelClient.of(gateway::complete)`，方法接收一个 `ModelRequest` 并返回 `AssistantMessage`。

每次 `generate` 对应一次模型交互，可以脱离工作区和 Agent 使用。将同一个客户端交给 `Harness.builder().model(client)`，即可由 [Agent Loop](loop.md) 处理多轮工具调用。参见[持续会话示例](../examples/model/ContinueWriting.java)。

## 用两轮请求验证工具历史

在仓库根目录执行以下命令。示例使用本地数据，无需密钥。

```powershell
mvn package
java "-Dfile.encoding=UTF-8" "-Dstdout.encoding=UTF-8" -cp target/suiyi-harness-0.5.0-SNAPSHOT.jar examples/model/Generate.java
```

[Generate.java](../examples/model/Generate.java) 第一轮只声明可读稿件的工具，模型返回带有调用 ID 的 `ToolCallBlock`。示例检查工具名和稿件 ID，提供固定的读取结果。第二轮按顺序传入系统指令、用户问题、第一轮完整回复和工具结果。应用只打印正文增量与最后的统计信息。

```text
把「现在我们即将开始出发。」改成「我们马上出发。」
第二轮输入 4 条消息，终止原因 STOP
```

```java
var next = ModelRequest.builder()
        .messages(request.messages())
        .message(first)
        .message(ToolResultMessage.success(readCall, "现在我们即将开始出发。"))
        .build();
```

保留完整的 `first` 可以延续同一条回复中的多次调用、正文、用量及来源信息。只保留 `first.text()` 会丢失工具调用。每组调用需要连续的结果消息，用 ID 和工具名配对，允许结果逆序返回。历史中的工具不会自动加入下一轮可用工具。需要继续使用时显式传入 `tool` 或 `tools`。

## Call 的执行时机

- `generate` 创建惰性的 [ModelCall](../src/main/java/online/putl/harness/model/ModelCall.java)。首次 `result()` 在调用线程执行。重复和并发取值共享同一次执行及结果或异常。需要重新请求时创建新调用。
- 启动前可以注册多个 `onEvent` 和 `onText` 监听器。它们同步接收事件，无历史补发。避免在回调中等待同一个调用。慢监听器会延迟上游读取。
- `onText` 只转发实际收到的正文增量。同步网关可以完全不发增量。最终显示和保存以 `result()` 的完整消息为准，避免重复拼接正文。
- `cancel()` 可以在另一个线程调用。启动前取消会阻止请求发出。正在进行的 I/O 需要适配器用 `output.onCancel(...)` 注册中止动作，或定期检查 `output.isCancelled()`。释放资源时关闭注册。适配器报告中断或取消时，也会触发仍有效的清理动作。框架不会强制终止线程。

| 观察到的结局 | 终态事件 | 取值行为 |
|---|---|---|
| 适配器返回完整的消息对象 | `Completed` | 返回同一个对象，根据 `stopReason()` 判断模型的结局 |
| 传输失败或分块协议冲突 | `Failed(MODEL)` | 抛出 `ModelException`，原因可通过 `getCause()` 排查 |
| 本地取消或适配器报告执行中断 | `Failed(CANCELLED)` | 抛出 `CancellationException` |
| 进度监听器抛出运行时异常 | `Failed(LISTENER)` | 停止调用并抛出包含原始原因的 `IllegalStateException` |

模型明确报告的 `ERROR` 和 `ABORTED` 可以带有部分内容及用量，仍以消息返回。终态监听器的运行时异常不会改写已确定的结果。原始异常、正文、图片、工具参数和协议签名可能包含敏感信息，日志需自行筛选。

## 接入网关

1. 通过 `ModelClient.of(defaultModel, adapter)` 设置默认模型。请求的 `model` 优先。未设置时由适配器自行解析。对无法支持的显式 `GenerationOptions` 应报告错误。
2. 适配器确定实际的供应商、协议和模型后，用 `request.messagesFor(provider, api, model)` 读取待编码消息。仅来源完全匹配时保留响应 ID 和分块签名。`messages()` 保留原始历史。适配器负责按目标协议转换摘要、图片和工具调用 ID，并保持调用与结果的对应关系。
3. 用 `output.emit(...)` 发送可选的 [ModelDelta](../src/main/java/online/putl/harness/model/event/ModelDelta.java)。索引从 0 开始，对应最终内容列表，允许不同块交错。索引 0 为文本时可用 `output.text(delta)` 发送。框架为已发送增量的块补齐缺省的起止事件。显式结束的块须与最终消息一致。异步 SDK 必须等回调结束后再返回消息。
4. 只将供应商明确提供的推理摘要放入 `ReasoningSummaryBlock`。`AssistantMessage.text()` 只拼接 `TextBlock`。图片可用 `ImageBlock.from(bytes, mediaType)` 或 `ImageBlock.from(path)` 创建，路径方式依赖系统识别媒体类型并立即读取快照。
5. 工具参数和参数定义使用不可变的 `JsonObject`。根对象计一层，对象和数组合计最多 128 层。编码、解码和参数校验由接入层及工具执行层负责。参数解析失败时可用 `ToolCallBlock.invalid(...)` 保留错误。仅 `TOOL_USE` 且参数有效的最终调用可进入后续执行检查。分片、截断或失败响应都不能触发执行。

`ModelRequest` 是一次可发送的输入快照。带有未配对结果、无效调用、失败或中止消息的历史需在构造请求前处理。原始交互的保存、展示、工具授权与 Agent 循环由上层负责。
