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

只取最终消息可直接调用 `client.generate("精简这句话").result()`。上例使用本地模拟响应。已接入同步网关的应用可以用 `ModelClient.of(gateway::complete)`，方法接收一个 `ModelRequest` 并返回 `AssistantMessage`。

每次 `generate` 对应一次模型交互，可以脱离工作区和 Agent 使用。将同一个客户端交给 `Harness.builder().model(client)`，即可由 [Agent Loop](loop.md) 处理多轮工具调用。参见[持续会话示例](../examples/model/ContinueWriting.java)。

## 接入实际模型

给 [OpenAiChatModelAdapter](../src/main/java/online/putl/harness/model/openai/OpenAiChatModelAdapter.java) 传入完整的 Chat Completions URL，例如以 `/v1/chat/completions` 结尾的 HTTPS 地址。密钥只交给适配器。使用 Maven 引入框架时，Jackson 会作为依赖引入。

```java
import java.net.URI;
import online.putl.harness.model.ModelClient;
import online.putl.harness.model.ModelRef;
import online.putl.harness.model.openai.OpenAiChatModelAdapter;

var model = new ModelRef("editor", System.getenv("MODEL_NAME"));
var adapter = new OpenAiChatModelAdapter(
        URI.create(System.getenv("MODEL_ENDPOINT")), System.getenv("MODEL_API_KEY"));
var client = ModelClient.of(model, adapter);
var answer = client.generate("请精简这句话。").onText(System.out::print).result();
```

默认使用 SSE。若网关只接收普通 JSON，改用 `adapter.withStreaming(false)`。这会返回新的适配器，原实例可继续使用。完整 JSON 响应不会生成模拟的文字增量，界面应按最终消息完成显示。

### 按路由声明能力

同一应用可以把多个端点、模型与凭据分别装配到 [ModelCatalog](../src/main/java/online/putl/harness/model/ModelCatalog.java)。以下片段接上例，第二个端点使用 Messages 协议，传入完整的 `/v1/messages` 地址。

```java
var reviewer = new ModelRef("reviewer", System.getenv("REVIEW_MODEL"));
var messages = new online.putl.harness.model.anthropic.AnthropicMessagesModelAdapter(
        URI.create(System.getenv("REVIEW_ENDPOINT")), System.getenv("REVIEW_API_KEY"));
var catalog = new online.putl.harness.model.ModelCatalog(java.util.Map.of(
        model, adapter, reviewer, messages));
var routed = ModelClient.of(model, catalog);
var request = online.putl.harness.model.ModelRequest.builder()
        .model(reviewer).user("检查这段话的逻辑").build();
var review = routed.generate(request).result();
```

- `ModelRef(provider, model)` 是完整路由键。目录按构造时的映射选择适配器，未登记的路由会失败。单个适配器直接接受请求指定的模型名，端点和凭据保持不变。需要限制可用模型时使用目录。
- `client.capabilities()` 查询默认路由。`client.capabilities(ref)` 查询指定路由。自定义适配器未声明的能力默认为未知，各标志为 `false`。每次有模型覆盖时，使用本次实际路由查询能力。
- `textWithToolCall()` 表示同一条消息能包含正文和工具调用。它不能保证每次都出现两者。Chat Completions 仅在验证实际网关后使用 `adapter.withTextWithToolCall(true)` 开启此声明。Messages 默认开启。两种适配器都会保留实际返回的正文和调用。单次普通回复不会改写路由能力。
- 实际响应的模型名、响应 ID、协议和供应商由 `answer.response()` 提供。用量取自 `answer.usage()`，缺失值和零分别表示未知和明确报告为零。

### 网关兼容配置

例如某个网关支持工具，不支持图片和流式用量，且只接受 `max_tokens`。可以注入应用复用的 `HttpClient`、动态密钥、超时时间和路由配置。每次执行只在发送前获取一次凭据。

```java
var capabilities = new online.putl.harness.model.ModelCapabilities(true, true, false, false);
var options = new online.putl.harness.model.openai.OpenAiChatOptions(capabilities, false, true);
var custom = new OpenAiChatModelAdapter(
        java.net.http.HttpClient.newHttpClient(), URI.create(System.getenv("MODEL_ENDPOINT")),
        () -> System.getenv("MODEL_API_KEY"), java.time.Duration.ofSeconds(90), options);
```

| 协议 | 请求与响应 | 范围 |
|---|---|---|
| Chat Completions | 默认启用 `stream_options.include_usage`，显式输出上限使用 `max_completion_tokens`。支持用户图片、文本工具结果、交错的多个函数参数增量 | 只请求一个候选。支持 `reasoning_effort` 并保留供应商报告的推理令牌数。私有推理内容不会作为正文或摘要展示。需要回传原始推理的兼容网关应单独适配 |
| Messages | 默认 `max_tokens` 为 4096，支持开头的系统指令、用户图片、工具结果中的图片和错误标志 | 仅支持正文和客户端工具块。不支持扩展思考、服务端工具、`reasoningEffort` 和 `JSON_OBJECT`，遇到时报告失败 |

两种协议均不能重建带推理摘要或签名的历史块。适配器拒绝无法保真回放的此类输入，原始历史由应用保留。需要这些能力时可接入专用适配器。

HTTP 默认总超时两分钟，包含读取响应体。单次响应上限为 16 MiB。注入的客户端须关闭自动重定向。生产端点使用 HTTPS，明文 HTTP 只适合可信的本地测试。框架不会自动重试。取消会中止等待响应头或正在读取的响应体，不能撤回服务端已经发生的操作。

调用失败时可从 `ModelException.getCause()` 取得 [ModelTransportException](../src/main/java/online/putl/harness/model/ModelTransportException.java)，根据 `kind()` 和可选的 `status()` 分类处理。内置 HTTP 适配器不会把服务端错误正文、密钥或解析片段附在异常中。缺失终止标记的流会失败，已收到的参数增量不构成可执行调用。

本地协议测试只访问回环地址上的临时 HTTP 服务，无需账号。可执行 `mvn "-Dtest=ModelCatalogTest,OpenAiChatModelAdapterTest,AnthropicMessagesModelAdapterTest" test`。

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

## 自定义 ModelAdapter

1. 通过 `ModelClient.of(defaultModel, adapter)` 设置默认模型。请求的 `model` 优先。未设置时由适配器自行解析。对无法支持的显式 `GenerationOptions` 应报告错误。
2. 适配器确定实际的供应商、协议和模型后，用 `request.messagesFor(provider, api, model)` 读取待编码消息。仅来源完全匹配时保留响应 ID 和分块签名。`messages()` 保留原始历史。适配器负责按目标协议转换摘要、图片和工具调用 ID，并保持调用与结果的对应关系。
3. 用 `output.emit(...)` 发送可选的 [ModelDelta](../src/main/java/online/putl/harness/model/event/ModelDelta.java)。索引从 0 开始，对应最终内容列表，允许不同块交错。索引 0 为文本时可用 `output.text(delta)` 发送。框架为已发送增量的块补齐缺省的起止事件。显式结束的块须与最终消息一致。异步 SDK 必须等回调结束后再返回消息。
4. 只将供应商明确提供的推理摘要放入 `ReasoningSummaryBlock`。`AssistantMessage.text()` 只拼接 `TextBlock`。图片可用 `ImageBlock.from(bytes, mediaType)` 或 `ImageBlock.from(path)` 创建，路径方式依赖系统识别媒体类型并立即读取快照。
5. 工具参数和参数定义使用不可变的 `JsonObject`。根对象计一层，对象和数组合计最多 128 层。编码、解码和参数校验由接入层及工具执行层负责。参数解析失败时可用 `ToolCallBlock.invalid(...)` 保留错误。仅 `TOOL_USE` 且参数有效的最终调用可进入后续执行检查。分片、截断或失败响应都不能触发执行。

`ModelRequest` 是一次可发送的输入快照。带有未配对结果、无效调用、失败或中止消息的历史需在构造请求前处理。原始交互的保存、展示、工具授权与 Agent 循环由上层负责。
