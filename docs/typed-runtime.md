# 将已有模型任务接入 Harness

[设计首页](README.md) · [模型循环](loop.md) · [多角色协作](collaboration.md)

已有服务通常能处理协议、流式输出、渠道、计量和取消。保留这些适配器，把与协议无关的控制逻辑交给以下组件。它们只依赖 JDK 17。

## 选择循环

| 入口 | 适用场景 | 结果与失败 |
| --- | --- | --- |
| AgentRuntime.agent | 使用 Harness 的角色、上下文预算、工具和模型接口 | 返回 RunResult 和已完成交换记录 |
| [ActionLoop](../src/main/java/online/putl/harness/core/ActionLoop.java) | 已有结构化决策和工具返回值，宿主负责组装模型输入 | 直接返回宿主类型，回调异常原样传播 |
| [ReviewLoop](../src/main/java/online/putl/harness/orchestration/ReviewLoop.java) | 生成候选、预检、独立评审、按意见返工 | 通过后返回候选，耗尽时返回空 Optional |
| Workflow | 在不同身份之间交接已发布成果 | 按阶段和总预算运行，失败停止 |

AgentLoop 与类型化调用共用 ActionLoop 内核。前者以工具调用 ID 去重。后者由宿主选择动作键，例如资源名、预期版本和区间组成的不可变 record。不要将会变化的对象用作键。允许反复轮询时，可以用每次调用唯一的 ID。

### 一次有界调查

以下代码段假设已经有一个 TextSnapshot 对象 snapshot。目标是检查一段真实证据，同一个版本和区间最多读取一次。

```java
record Selection(String path, String version, int from, int to) {}
String result = ActionLoop.<TextSnapshot.Read, String>run(4, turn -> {
    if (turn.observations().isEmpty()) {
        var selection = new Selection("log", null, 0, 3);
        return ActionLoop.invoke(selection, () -> snapshot.read(selection.path(),
                selection.version(), selection.from(), selection.to(), 200));
    }
    var evidence = turn.observations().get(0).excerpt();
    return ActionLoop.finish(evidence == null ? "unavailable" : evidence.text());
}, (reason, observations) -> reason.name());
```

- number 从 1 起，remaining 包含本轮。最后一轮提出的合法动作仍然执行。重复动作在执行前停止，优先于额度耗尽。
- invoke 接收延迟执行的 Supplier。把 I/O 写在 Supplier 内，重复检查才能生效。动作必须产生非空观察。可以使用带状态的对象表达缺失。
- observations 是不可修改的历史列表，元素由宿主保证稳定。每次 run 单独计数和去重。结构化入口不自动处理权限、取消或模型输入预算，回调必须保留宿主校验。

### 独立评审

ReviewLoop.run 的生成器首次收到两个 null。预检返回问题时，下一轮只收到问题，不会送审无效候选。独立评审返回问题时，下一轮收到上一候选和反馈。两种检查均用 Optional.empty() 表示通过。原始材料及版本应由宿主在进入循环前固定，避免把被拒绝的候选当成新的基线。任一回调抛异常都会中止，避免无意中重复请求模型。

## 文本快照与项目规则

[TextSnapshot](../src/main/java/online/putl/harness/runtime/workspace/TextSnapshot.java) 处理宿主传入的逻辑相对路径和内容。它不访问磁盘。目录按名称排序，内容版本是 UTF-8 文本的 SHA-256。规则文件名由宿主指定，返回从近到远的引用，不自动把文件内容提升为指令。可信本地项目规则另由 ProjectEnvironment 加载。

读取可能返回 FOUND、PARTIAL、MISSING 或 CHANGED。后两种情况不带正文。Excerpt.slice 使用 UTF-16 半开区间，拒绝切开代理对的显式边界，自动截断时将右边界向前移。续读使用实际 end 和同一 version。若单次限额小到无法容纳一个字符，宿主应增加预算或停止，避免在原位置反复请求。

版本在首次读取该资源或生成其规则引用时计算。若原文包含未配对的 UTF-16 代理项，计算版本会抛出 `IllegalArgumentException`，避免异常字符与字面量 `?` 编码后得到同一版本。有效文本仍使用原有摘要，跨分块的代理对可以正常读取。

### 按版本分段读取

已有类型化任务可调用 `snapshot.readPage(path, null, 0, 1024)`。后续读取传入首次返回的 `version()` 和上一段的 `excerpt().end()`。每页至少允许两个 UTF-16 单元，保证能容纳完整的 Unicode 码点。`hasMore()` 表示是否仍有正文可读。最后一页只要没有覆盖整份资源，状态仍为 `PARTIAL`。分页结果不携带其他路径的规则引用。

使用模型循环时，宿主可以显式注册 [SnapshotReader](../src/main/java/online/putl/harness/runtime/tool/SnapshotReader.java)。下例假设 `current` 是一个 `AtomicReference<TextSnapshot>`，逻辑路径与角色可读键一致。

```java
var reader = SnapshotReader.tool("read", current::get,
        invocation -> invocation.role().readable().contains(invocation.call().arguments().get("path")), 1024);
var tools = new ToolRegistry(List.of(reader));
```

身份还需允许使用 `read`。每次调用都要提供 `path`、`version`、`start` 三个字符串。首次可用空版本和 `"0"`。工具返回首行元数据和换行后的正文，形如 `PARTIAL version=sha256:… start=0 end=1023 next=1023`。用首行中的版本和 `next` 继续，遇到 `next=EOF` 时停止。按实际页大小、元数据和其他必需块预留输入预算，避免再次裁剪分页结果。

每次请求都由注册表重新授权，通过后才取得当前快照。若结果仅为 `CHANGED` 或 `MISSING`，停止拼接旧片段。这两项表示读取操作正常返回但未取得正文。负偏移、越界、切开代理对或续读未带版本会得到 `FAILED` 观察。单页上限只约束工具返回的正文量，原文保存、快照更新与过期仍由宿主管理。

### 核对本轮可见的正文

`SnapshotReader` 用实际返回的页面生成 [TextEvidence](../src/main/java/online/putl/harness/runtime/observation/TextEvidence.java)。在 `ModelRequest.observations()` 中查看每条观察的 `evidence()`。每个片段给出资源、内容版本、表示形式和 UTF-16 区间 `[start, end)`。对应正文从该观察的 `text()` 中的 `offset` 开始，长度为 `end - start`。分页头和省略标记不计入正文。空页、未取得正文或没有来源信息时列表为空。

内置首尾摘录会分别计算保留的区间。普通自定义渲染器改写文本后默认清空证据。宿主可用 `Tool.Reader` 返回带来源的 `Observation.Output`，并在自定义 `ObservationRenderer.project` 中维护准确的映射。资源标识和版本应由可信读取端确定，切勿解析模型提供的字符串来证明读取。元数据供宿主核验，协议适配器只发送选定的内容。模型是否实际接收并理解内容仍取决于渠道和模型。

`RunResult.observations()` 保留每次读取时的原始范围。验收当前提案时应检查本次请求中选入的片段，并独立核对权限和版本。原始历史无法证明本次请求包含全文。

宿主已知必查区间时，可用 `agent.requiring(CompletionChecks.shows("read", "input", version, "text", 250, 255))`。在最终请求中，指定工具的一段同版、同表示正文必须完整包含 `[250, 255)`，分散的首尾片段不能跨过省略区间。未通过时返回 `REJECTED`。该检查只证明请求包含指定范围，答复是否正确和外部版本是否仍有效仍需分别验证。[端到端用例](../src/test/java/online/putl/harness/workflow/EvidenceContractTest.java) 展示了中段缺失、同版取回和续读时版本变化的结果。

## 工具可用性

[ToolCatalog](../src/main/java/online/putl/harness/runtime/tool/ToolCatalog.java) 以宿主状态和注册项的同一谓词计算 visible 和 resolve。lookup 只查询元数据，不能授权执行。使用内置 ToolRegistry 时，动态谓词只能收窄 AgentProfile 的静态许可。运行中途撤销的工具会在实际调用前被拒绝，中途新增的工具到下一轮才能被选择。业务层仍需在写入时核对身份、资源版本与批准记录。

## 可运行的契约

[有界动作](../src/test/java/online/putl/harness/core/ActionLoopTest.java) · [候选复验](../src/test/java/online/putl/harness/orchestration/ReviewLoopTest.java) · [文本快照](../src/test/java/online/putl/harness/runtime/workspace/TextSnapshotTest.java) · [分页与续读授权](../src/test/java/online/putl/harness/runtime/tool/SnapshotReaderTest.java) · [动态授权](../src/test/java/online/putl/harness/runtime/tool/ToolRegistryTest.java)
