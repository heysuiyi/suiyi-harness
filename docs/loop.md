# 模型接入与运行结果

[设计首页](README.md) · [工作区与会话](workspace.md) · [完整示例](../README.md#构建和运行)

## 选择运行入口

```java
var harness = Harness.builder().model(client).workspace(workspace).build();
var once = harness.run("校对标题").result();

try (var chat = harness.conversation(store)) {
    var first = chat.prompt("读稿").result();
    var second = chat.prompt("写一段导语")
            .model(editor)
            .options(GenerationOptions.builder().maxOutputTokens(600).build())
            .onText(System.out::print)
            .result();
}
```

只调用一次模型用 `client.generate(...)`。需要模型和工具循环时，用 `harness.run(...)` 打开临时会话，或在同一个 `Conversation` 里多次 `prompt(...)`。配置了资源提供者的应用需要先[打开工作区](workspace.md#如何选择入口)。以上 `editor` 是客户端可用的 `ModelRef`，`store` 是当前用户在该工作区的私有会话存储。

这些入口都返回惰性的 Call。第一次 `result()` 执行调用，重复取值共享同一结果。开始前可配置监听器。`run`、`prompt` 和 `resume` 返回的 [RunCall](../src/main/java/online/putl/harness/core/RunCall.java) 支持用 `model(ref)`、`options(generationOptions)` 覆盖本次提交的模型与生成参数。后续提交重新使用默认配置。

### 运行中的补充消息

```java
var call = chat.prompt("找出文中的时间线冲突").onText(System.out::print);
call.steer("先检查第 3 章");
call.followUp("再列出需要作者确认的问题");
var result = call.result();
```

- `steer` 在工具批次结束后、下一次模型请求前补充一条用户消息。它也可以在模型给出答案时接续，不会中断已开始的工具。
- `followUp` 在模型给出答案后接续。两类消息各自按加入顺序消费，同一时点优先取 `steer`。可以在 Call 运行中从其他线程加入。
- 只有进入下一次模型调用的补充消息才记入历史。它们共用本次任务的轮次、上下文和工具额度。任务结束、等待审批、取消或额度耗尽时，未消费的消息不会转入下一次提交。

### 定制每轮模型请求

通过 `Harness.builder().model(client).interceptor(customizer)` 注册 [AgentInterceptor](../src/main/java/online/putl/harness/agent/AgentInterceptor.java)。例如最后一轮改走短回答路由。

```java
var customizer = new AgentInterceptor() {
    @Override public ModelRequest prepareRequest(ModelRequest request, TurnBudget budget) {
        if (budget.remainingTurns() > 1) return request;
        return new ModelRequest(Optional.of(shortAnswerModel), request.messages(),
                request.tools(), request.options());
    }
};
```

拦截器按注册顺序接收已组装的请求和额度快照，可修改路由、消息、工具声明或生成参数。随后运行时按实际路由能力决定是否提供工作区终结声明，并对最终请求执行发送授权和窗口估算。应用仍须在业务工具处校验权限。拦截器由多个会话共享，应保持线程安全。

模型给出正文且调用方的追问队列为空时，循环依次检查 `AgentInterceptor.followUp(answer)`，采用第一个非空的追问。每次返回追问都会消耗后续轮次，条件满足时返回 `Optional.empty()` 让循环进入验收。

### 模型调用

`builder.model(client)` 接收 [ModelClient](../src/main/java/online/putl/harness/model/ModelClient.java)。网关只需处理 [模型协议](model.md)，每次返回一条完整的 `AssistantMessage`。两种决策来源共用授权、预算、工具调度、审批和最终验收。一个 Harness 只能选择一种来源。

| 模型结束原因 | 循环动作 |
| --- | --- |
| `STOP` | 没有后续消息时以正文进入验收，保留原始内容块和用量 |
| `TOOL_USE` | 校验整批业务调用，按工具定义派发并按原顺序反馈。独立的工作区终结声明进入完成流程 |
| `LENGTH` | 返回 `TRUNCATED`，保留部分回复，不执行任何工具 |
| `ERROR`、`ABORTED` | 保留模型报告，分别返回 `MODEL_FAILED`、`CANCELLED` |

工具协议里的 ID 只在一条模型回复内唯一。运行时为每次执行分配独立 ID，用于工具观察、资源关联和审批回执，发回模型的结果仍引用原 ID。无效 JSON 或已声明参数的类型错误会在派发前拒绝整批。缺少顶层必填字段等问题可通过工具错误反馈给模型。参见[结构化参数](#公开参数与私有输入)。增量和未结束的回复不会触发派发。

### 持续会话与历史

`result.messages()` 仅含本次新增消息，`chat.messages()` 包含活动分支的原始消息，`chat.entries()` 包含所有分支的条目。模型路径记录用户任务、完整助手消息与真实工具结果。展示前由应用按用户权限筛选。工作区指令、临时资料和可用工具每轮重新生成。

默认单角色会话从最近的完整问答开始选择历史。在绑定资源的工作区，框架只投影[来源仍获授权的问答](workspace.md#追问与资源范围)，不会把原始工具结果直接跨任务重放。审批暂停、截断和失败等记录仍可审计。显式指定 `plan(...)` 时，阶段通过[已提交成果](workspace.md#5-同一套规范如何用于写作)交接，不自动传递先前任务的私有历史。

用 `chat.branch(entryId)` 从指定条目继续，`chat.compact(summary, keepLastPrompts)` 为历史前缀提供应用生成的摘要。两个操作都保留原始消息，也不会撤销工具写入。存在待恢复记录时不能分支或压缩。详见[历史、分支与恢复](history.md)。

## 宿主决策

[DecisionSource](../src/main/java/online/putl/harness/client/DecisionSource.java) 每轮接收 [TurnRequest](../src/main/java/online/putl/harness/client/TurnRequest.java)，只返回一个 [Decision](../src/main/java/online/putl/harness/client/Decision.java)。宿主可提供私有命令、引用和阶段产物。这些决策没有对应的模型消息，框架不将它们写入模型历史。

| 返回动作 | 运行时处理 |
| --- | --- |
| `Use(call)` | 核对本轮工具声明、调用 ID、参数、目标和权限。记录工具观察后，按工具结果继续、验收或暂停 |
| `Batch(calls)` | 整批检查调用 ID、额度和组合，逐项授权，按原顺序交给下一轮 |
| `Ask(question)` | 返回 `NEEDS_INPUT`，宿主收集答复并显式组织下一次请求 |
| `Finish(answer, changes)` | 检查阶段验收条件，按角色权限和成果版本提交变更。只回答时使用 `Finish(answer)` |

渠道支持原生工具时，分别发送 `messages()`、`tools()` 和 `observations()`。保留调用 ID 和工具交换顺序。纯文本渠道可按 `context().blocks()` 的类型和来源渲染。两种方式选一种，避免重复发送。网关凭证、超时、错误处理和协议校验由宿主负责。

### 一次决策发出多个调用

通过 `maxCallsPerTurn(n)` 设置单轮上限。模型适配器返回含多个 `ToolCallBlock` 的完整 `AssistantMessage`。宿主决策源可返回 `Decision.batch(a, b)`，有私有输入时用 `new Decision.Batch(List.of(useA.withInput(dtoA), useB.withInput(dtoB)))`。断流或缺少终止信号时适配器应报错，避免只执行部分计划。

- 默认工具为 `SINGLE`，必须独占本轮。`SERIAL` 按原序单独执行，相邻的 `PARALLEL` 调用在 `maxConcurrency(n)` 内并行。默认每轮和并发上限都是 1。并发度为 1 时仍可批量决策。
- 每个模型决策耗一轮，所有阶段共享 `maxTurns`、`maxToolCalls` 和 `maxConflictReplans`。工具总额度默认跟随 `maxTurns`，通过整批检查后按项预留，拒绝和失败也消耗额度。启用多调用时，`@turn` 列出 `maxCalls` 与 `singleOnly`。
- 原生工具协议按 `Observation.turn()` 分组，先还原一次完整调用列表，再按原序用 `call.id` 逐一配对反馈。同批不能依赖刚发现的目标、游标或刚产生的来源。
- [多选摘录](../examples/workspace/README.md)演示了从选择对象到按原版本引用的完整流程。更多接入细节见[批量决策协议](design-0.3.1.md#3-多工具调用协议)。

### 执行前审批

通过 `HarnessBuilder.toolPolicy(...)` 注册可重复的 [ToolExecutionPolicy](../src/main/java/online/putl/harness/runtime/tool/ToolExecutionPolicy.java)，适合校验当前权限或目标状态。它与工作区的 `context.guard(...)` 一起生效。运行时可能多次检查这些条件，把交互确认放到 `Approval.review` 中。

```java
var harness = Harness.builder()
        .model(client)
        .tool(edit, ExecutionMode.SERIAL, ReviewSpec.of(RiskLevel.HIGH)
                .callMaterial(invocation -> invocation.call().jsonArguments().get("version")))
        .toolPolicy(invocation -> access.permits(invocation))
        .workspace(workspace)
        .standardApprovals()
        .build();
```

上例假设 `edit` 需要版本参数，工作区已绑定 `Communication.deferTools`。启用审批模式后，每个业务工具都需要 `ReviewSpec`。`standardApprovals()` 默认采用人工确认模式，低风险工具直接通过，其余交给宿主确认。选择完全访问模式前由应用核验用户资格，原有的工具权限检查仍然生效。也可以用 `approvalMode(...)` 注册自定义策略并通过 `defaultApproval(id)` 指定默认模式。

本轮有工具时，运行时将已启用的审批规则作为必需指令 `@approval` 计入上下文预算。提示用于规划，实际决定由工具执行层取得。

1. 当前阶段先检查调用 ID、额度、独占工具与重复保护。通过后按原始项数预留一次额度。未配置审批和内置完全访问保留原派发路径。
2. 其余模式先对整批预检。只向 `Approval.review` 提供可执行项和显式投影的材料。`authorize` 只做一次业务准入，`guard`、目标及资源权限可重复检查。无效项保留原位置。
3. 自定义策略可用 `request.decide(item -> ...)` 返回 `ApprovalDecision.ALLOW / DENY / PENDING`。外部服务乱序返回时，用 `request.match(List<ApprovalResult.Answer>)` 按原下标匹配。重复、缺失、错批或回调异常返回 `RUNTIME_FAILED`，本批零派发。
4. 没有等待项时，允许项取得调度容量后复核权限，再进入处理器。任一项等待时，整批都不派发。`Communication.deferTools` 一次取得 `PendingBatch`，保存不可执行的草稿并返回引用。拒绝或无效位置只含状态。处理器没启动的等待项没有成功观察、来源或回执。
5. 拿到 `NEEDS_INPUT` 和私有引用后，宿主核对归属和具体命令，激活待办。本次 Call 结束并释放写入权。用户决定后，宿主按原版本和当前授权提交，核对业务回执。取消与输出失败时只用已有引用对账。

`ReviewSpec.of(risk)` 只声明风险。对 `Tool.bound`，可用 `.material(Edit::reviewMaterial)` 向审批策略提供必要的摘要。若需把不可变的原命令交给受信宿主保存待办，须单独启用 `.allowInputHandoff()`。仅提供摘要时，策略可以直接允许或拒绝，但不能把原命令交给宿主。普通工具没有私有命令，仍可申请人工确认。

无法交接的组合返回 `REJECTED`。没有通信渠道或未提供引用时返回 `DENIED`，空白引用或保存异常返回 `RUNTIME_FAILED`。同步确认也通过 `Approval.review` 处理。用 `ReviewSpec.callMaterial` 从已准入调用的参数和绑定目标提取审查材料，或用 `material` 投影宿主私有命令。同一动作只使用一条确认路径。

### 审批后的恢复

一次会话只允许一个未解决批次。运行[改稿示例](../examples/model/ResumeWriting.java)可以比较直接保存和继续推理两条路径。需要继续的任务从 `conversation(store)` 开始，`harness.run()` 使用临时会话。

```java
// 宿主已验证用户、待办归属和实际执行回执。下标对应 PendingBatch.Item.index()。
try (var chat = harness.conversation(store)) {
    chat.recordToolResults(reference, List.of(
            ToolOutcome.success(0, "稿件 A 已保存至版本 13"),
            ToolOutcome.denied(2, "用户未选中稿件 C")));
    if (continueAfterSave) {
        var result = chat.resume(reference).onText(System.out::print).result();
    }
}
```

上例假定下标 1 在预检时已经被拒绝。宿主只提交带有命令的项，包括随批次移交的 `ALLOW` 项。拒绝、取消、过期都应给出终态。明确发生版本冲突时可用 `new ToolOutcome(index, Observation.Status.CONFLICT, safeText)`。结果未知时先查业务回执。回填内容会作为工具数据进入后续模型请求，只传允许外发的内容。

| 操作 | 会话行为 |
| --- | --- |
| 等待确认 | 禁止新的 `prompt` 和 `resume`。普通澄清和工具内的 `Tool.Result.pause` 不创建执行前审批批次 |
| `recordToolResults` | 按原位置合并预检拒绝和真实结果，一次写入整批。相同回执重复提交无副作用，缺项、重复位置、虚假覆盖和冲突回执都拒绝 |
| `resume(reference).result()` | 复用原任务、阶段、技能、审批模式和剩余额度，重新检查当前环境。从下一次决策开始，只发布新增消息 |
| 回填后直接发起新 `prompt` | 保留已完成的交互，开始独立任务，原引用不能再继续 |

框架使用原始助手消息中的调用 ID 和名称生成 `ToolResultMessage`。只有新模型回复才会派发工具。宿主决策通过 `Observation` 取回结果，私有数据不转换成模型消息。工作流按原阶段序号、角色和任务恢复已提交的阶段产物，宿主仍负责还原自己的外部状态。使用 `resume` 时请勿覆盖技能和审批模式。

模型生成失败后，可从仍然有效的恢复点重试。后续工具全部获得明确结果时，恢复点随结果一起前移。新决策发出后，旧执行现场不会自动重放。实际提交状态未知时由宿主对账，框架无法代替业务事务。有关异常路径见[恢复测试](../src/test/java/online/putl/harness/ConversationResumeTest.java)。

### 实现会话存储

默认使用 `ConversationStore.memory()`。需要跨进程恢复时，可用 `ConversationStore.jsonl(privatePath)`，或注入应用实现的 [ConversationStore](../src/main/java/online/putl/harness/ConversationStore.java)。按已验证的用户、工作区和会话隔离存储。文件包含完整正文、工具参数、审批恢复状态与回执，路径由可信应用选择。恢复时沿用同一身份、工作区和会话配置。

`load()` 返回不可变快照，`acquire()` 取得单次提交的独占写入权。自定义实现可用 `snapshot.next(change)` 计算新状态，在同一事务内核对版本并保存条目、分支位置、恢复点和回执。不要依赖流式监听器重建历史。业务提交与会话回填分开完成，断线后先对账，再按同一私有引用补录结果。详见[会话存储](history.md)。

### 读取本轮剩余额度

需要在宿主决策中使用额度时，普通决策源可覆写 `decide(request, budget)`，流式决策源可覆写 `stream(request, budget, onText)`。两个接口都保留原抽象方法，供不传额度的调用方使用。

[TurnBudget](../src/main/java/online/putl/harness/client/TurnBudget.java) 的 `remainingTurns()` 包括当前轮，`remainingToolCalls()` 是跨阶段共享的剩余调用数，`maxCallsThisTurn()` 取总余额与单轮上限的较小值。工具余额为 0 时，循环停止提供业务工具声明，仍可保留完整交换供模型回答。工作区的终结声明单独处理，不派发业务操作。

渠道估算器需要这些数字时，在构建器上使用 `requestBudgetForTurn(window, reservedOutput, (request, budget) -> ...)`。外发授权通过后，估算器可通过 `request.modelInput()` 读取实际模型输入。它与 `requestBudget(...)` 共用一个窗口，最后一次设置生效。

### 工作区代号与来源

多行文本和结构化内容可用 `request.sourceText(callId)` 获取。它只返回本轮完整保留且有来源的工具反馈正文，保留换行和正文中的同名字段。普通输出、失败观察和被裁掉的来源返回空。不要靠拆行猜测来源或取最后一行。

`request.resources()` 是同一份预算结果的结构化视图。使用 `targets()` 获取可用目标的 `token()` 和 `descriptor()`。使用 `sources().get(callId)` 和 `cursors().get(callId)` 取得对应成功观察的来源和翻页代号。适配器按协议选用这些字段，避免把已包含在上下文中的数据重复发送。

资源工具的 `ref` 参数只接受本轮目标代号。引用时用 `new Decision.Finish(answer).citing(sourceToken)`。运行时按最终请求核验来源，阶段验收可读 `finish.citations()`。只有 `COMPLETED` 才能交付 `result.citations()`。宿主点击时再按 `citation.ref()` 解析。禁止把代号当作下一阶段或下一次请求的输入凭据。

### 工具执行后如何结束本轮

普通工具用 `Tool.of(spec, authorize, handler)` 创建。单参数处理器返回文本，双参数处理器接收调用与进度回调并返回 `Tool.Result`。已声明的 `Reader` 和 `StreamingHandler` 仍可直接传入。若业务方法本身也有同名重载，用显式 Lambda 选择所需的签名。需要额外传入私有命令时使用 `Tool.bound(...)`。

| 处理器的返回值 | 运行时行为 |
| --- | --- |
| `Tool.Result.next(output)` | 保存正文和证据，仍有轮次时组装下一轮请求 |
| `Tool.Result.conflict(safeMessage)` | 返回 `CONFLICT` 观察，仅用于可披露且确定没有写入的条件冲突 |
| `Tool.Result.failed(safeMessage)` | 将可安全保存和发送的错误交给模型。配置 `stopOnToolFailure()` 时停止本次运行 |
| `Tool.Result.denied()` | 返回通用 `DENIED` 观察，不产生来源 |
| `Tool.Result.complete(finish)` | 用本轮实际发送的请求执行阶段验收、权限检查和版本提交。验收通过后可进入下一阶段 |
| `Tool.Result.pause(reference)` | 结束本次运行，返回 `NEEDS_INPUT` 和仅供宿主读取的 `pauseReference()`。后续阶段不启动 |

后两种结果仅适用于 `SINGLE` 工具，不占用额外决策轮次，成功的工具观察只记录公开调用和状态，正文为空。直接完成时，工具刚产生的结果不属于模型已经看到的证据。调用底层 `ToolRegistry.invoke` 派发响应式工具时，需要显式传入一次性的 `Tool.Attempt`，用 `takeResult()` 或 `takeFailure()` 取得返回值或异常。通过 Harness 运行时由循环处理。

### 公开参数与私有输入

模型只能提供公开参数。需要在执行前生成不可变命令时，使用 `Tool.prepared(spec, authorize, factory, handler)`。权限通过后，`factory` 读取当前状态并返回 `Optional.of(command)`，返回空值会拒绝该项。准备阶段不得写入。审核器通过 `ReviewSpec.material(...)` 获得命令的预览，允许后处理器接收原命令并在提交时复核版本。交给外部审批前仍需显式启用 `allowInputHandoff()`。参见[文件修改工具](../examples/coding-assistant/src/main/java/online/putl/example/coding/CodingTools.java)。

[Tool.Spec](../src/main/java/online/putl/harness/runtime/tool/Tool.java) 接收不可变的 `JsonObject` 参数定义。模型和本地执行共用同一份定义。只需必填字符串时，可以用 `Map.of("path", "文件路径")` 简写。包含数字、布尔值、嵌套对象或数组时，用 `invocation.call().jsonArguments()` 读取原类型。纯文本便捷方法 `arguments()` 遇到非字符串会报错。

```java
var schema = JsonObject.of(Map.of(
        "type", "object",
        "properties", Map.of(
                "chapters", Map.of("type", "array", "items", Map.of("type", "integer")),
                "includeNotes", Map.of("type", "boolean")),
        "required", List.of("chapters"),
        "additionalProperties", false));
var spec = new Tool.Spec("outline", "获取章节大纲", schema);
var outline = Tool.of(spec, invocation -> canRead(invocation.role()), invocation -> {
    var args = invocation.call().jsonArguments();
    var chapters = (List<?>) args.get("chapters");
    return book.outline(chapters, Boolean.TRUE.equals(args.get("includeNotes")));
});
```

本地支持的 [Schema 子集](../src/main/java/online/putl/harness/runtime/tool/ToolSchema.java) 要求根为对象。对象声明 `properties`，数组声明 `items`，各节点可用 `enum`。对象支持 `required` 和布尔型 `additionalProperties`。未支持的约束在创建定义时报告。业务范围、所有权和版本仍由应用校验。

公开参数会出现在工具历史里。宿主决策源若需附加私有命令，可用 `Tool.bound` 和 `withInput` 传入不可变 DTO。下例的空字符串表示删除选区。

```java
record Edit(String original, String replacement) {}
var spec = new Tool.Spec("preview", "预览选区替换", Map.of());
var preview = Tool.bound(spec, Edit.class,
        edit -> edit.original() != null && edit.replacement() != null,
        (invocation, edit) -> selection.equals(edit.original()),
        (invocation, edit, progress) -> Tool.Result.complete(
                new Decision.Finish("预览已生成").withValue(edit)));
var decision = new Decision.Use(new Tool.Call("edit-1", spec.name(), Map.of()))
        .withInput(new Edit(selection, ""));
```

类型不匹配、缺失私有输入、校验器返回 `false` 或给普通工具传入私有输入时，运行时返回 `INVALID_ARGUMENTS` 观察，不调用授权策略或处理器。校验器应无副作用。需要回传摘要时，由工具显式构造 `Tool.Result.next(new Observation.Output(summary))`。身份、令牌和审批编号应保留在宿主。

`stopOnRepetition(2, Set.of("read"))` 可用于确定性读取。连续两次成功且工具、公开参数、私有输入、版本、证据及完整正文相同后，拦截下一次相同调用。私有输入使用 Java 值相等判断，宿主应提供不可变快照并实现合适的 `equals`。批量模式下按连续的整批比较，所有成员都要在确定性工具集合内。同阶段复用调用 ID 仍优先触发 `DUPLICATE_CALL`。

### 类型化结果和调用元数据

模型或工具通过 `finish.withValue(dto)` 提交候选。验收器用 `finish.value(Review.class)` 检查候选。仅最终阶段验收和提交成功时，宿主才能从 `result.value(Review.class)` 取回结果。类型不匹配时返回空值。后续角色只接收通过 `changes` 发布且获准读取的成果。

适配器可给每次决策附加 `withMetadata(usage)`。宿主从 `result.metadata(Usage.class)` 按顺序读取跨阶段的显式元数据，自行累计用量、保留末次窗口或表示未知计量。元数据在拒绝和取消后也可用，不能用它传递待验收的成功结果。只向外部协议写入明确允许的字段，避免序列化整个决策、异常或运行结果。

## 每轮模型能看到什么

默认问答只有用户的 `task` 和轮次 `@turn`。工作区和角色可以提供可信指令、位置、事实、工具声明、可选资料和获准发送的历史。只有允许发布成果的角色才会在轮次信息中看到可写的成果键。文件内容、工具反馈以及技能摘要按数据处理。

`contextBudget(...)` 限制一轮输入块的文本总长度，单位是 UTF-16 码元。必需材料优先，放不下时停止调用模型。可选数据按优先级选取，最近一次决策的全部工具结果必须保留。单项使用 `@observation/{turn}`，同一轮的多项按原始位置使用 `@observation/{turn}/{index}`。较早的批次只能整组保留或省略。`trace()` 记录实际尝试过的模型请求的成本与选材来源。真实渠道的 token 计量和输出预留需由接入方核对。

可同时设置 `requestBudget(window, reservedOutput, estimate)`。每轮选材并通过授权后，运行时调用宿主的 `estimate`，在模型调用前检查输入成本是否超过 `window - reservedOutput`。三个量需使用同一单位。估算应覆盖渠道模板、历史消息、完整工具协议和转义成本。超限返回 `CONTEXT_LIMIT`，不会重新裁剪证据。只有宿主能确定最终发送的请求与估算一致。

### 撤权后的历史

`view.disable("edit")` 控制后续工具可用性。工作区按当前来源与 `SEND` 权限选择可重放的历史。对于外部资料、工具正文或额外业务规则，注册 `context.authorizingRequests(...)` 复核 `turn.modelInput()` 中的完整请求，返回 `false` 会在发送前停止。写入时的权限与版本校验见[开关、授权与写入](workspace.md#开关授权与写入)。

### 按版本分段读取

[TextSnapshot](../src/main/java/online/putl/harness/runtime/workspace/TextSnapshot.java) 保存逻辑相对路径和内容。文本版本取自 UTF-8 内容的 SHA-256。目录和规则引用由宿主决定如何使用。文件系统中的可信规范可用 [ProjectEnvironment](../src/main/java/online/putl/harness/runtime/environment/ProjectEnvironment.java) 按角色和路径加载。

[SnapshotReader](../src/main/java/online/putl/harness/runtime/tool/SnapshotReader.java) 接收 `path`、`version` 和 `start` 三个字符串。首次读取使用空版本和 `"0"`，续读使用上一页返回的版本和 `next`，直到 `next=EOF`。区间是 UTF-16 半开区间，每页至少允许两个码元。遇到 `CHANGED` 或 `MISSING` 时停止拼接旧片段。负偏移、越界、切开代理对或未带版本续读会产生 `FAILED` 观察。

### 核对本轮可见的正文

[TextEvidence](../src/main/java/online/putl/harness/runtime/observation/TextEvidence.java) 标明资源、版本、表示形式和 `[start, end)` 范围，正文在工具输出中的起点为 `offset`。可信读取端负责提供这些字段。空页或缺少来源信息的输出没有正文证据。

| 要核对的事实 | 使用的数据 |
| --- | --- |
| 当前角色在会话里是否读过指定范围 | `context.reads(role).covers(...)` |
| 哪些原始工具结果已在本阶段返回 | `RunResult.observations()` |
| 哪些片段实际选入本轮请求 | `TurnRequest.observations()` 中的 `evidence()` |

可以将 `CompletionChecks.shows("read", "input", version, "text", 250, 255)` 作为阶段验收条件。最终请求中至少有一段同版、同表示的正文完整覆盖指定区间才会通过。这个检查只证明请求包含该片段。外部版本是否仍有效、回答是否正确需要单独验证。参见[正文证据测试](../src/test/java/online/putl/harness/workflow/EvidenceContractTest.java)。

## 进度与取消

[流式示例](../examples/streaming/Streaming.java) 实现 `ModelAdapter`。适配器用 `output.text(...)` 发送正文增量，正常结束后返回完整回复。工具用 `Tool.StreamingHandler` 报告进度，最终的 `Observation.Output` 才会进入历史。增量不消耗额外轮次，也不会成为下一阶段的输入。

`RunCall.onText` 只接收模型正文增量，`onProgress` 还能接收工具进度，`onEvent` 可观察消息追加和终态。首次 `result()` 启动后无法再注册。进度监听器失败会停止运行，并向取值者抛出带原始原因的 `IllegalStateException`。`call.cancel()` 会通知当前模型调用，工具可轮询取消信号。调用方收到 `CancellationException`，已完成的消息可从 `call.messages()` 核对。

工作区通过 `context.communication(...)` 绑定宿主渠道。`progress(role, delta)` 根据角色和运行 ID 路由进度。同批用 `delta.turn()` 与 `delta.index()` 区分，工具位置从 0 开始，模型位置为空。进度按到达顺序串行交付，`RunEvent.ToolFinished.index()` 按输入顺序报告结果。结束后的片段会被忽略。`cancelled()` 可接入宿主取消信号或 `Deadline`。协作式取消无法主动打断阻塞的网络请求，渠道应设置超时并清理连接。

在仓库根目录用 PowerShell 验证完整响应。删去结束标记可模拟断流。

```powershell
@("data: Hello", "", "data:  world", "", "data: [DONE]", "") | java -cp target/classes examples/streaming/Streaming.java
```

## 返回状态与重试

| `RunResult.status()` | 宿主处理 |
| --- | --- |
| `COMPLETED` | 使用 `message()`。`committedVersion()` 是本次任务的成果版本，外部文件和数据库有各自的版本 |
| `NEEDS_INPUT` | 有 `pauseReference()` 时由宿主处理待确认记录，普通提问则展示问题并补齐信息 |
| `REJECTED`、`DENIED` | 检查验收条件或请求权限。单次工具调用被拒绝时，模型可先收到 `DENIED` 观察并调整下一步 |
| `TOOL_LIMIT` | 整批超过本轮或剩余调用上限，未派发任何成员。额度用完仍可提问或完成 |
| `TURN_LIMIT`、`CONTEXT_LIMIT` | 检查轮次和必需材料成本。最后一轮可能已经执行工具 |
| `CONFLICT` | 核对成果版本、`checkedArtifact` 输入条件、引用的版本和选区，以及业务冲突重决策额度 |
| `TRUNCATED` | 模型输出达到上限，检查输出预算与部分回复 |
| `DUPLICATE_CALL` | 宿主决策源在同一阶段内复用了执行 ID，重复动作已被拦截 |
| `NO_PROGRESS` | 启用重复检测的执行循环发现连续相同的成功读取 |
| `CANCELLED` | 取消信号、线程中断或回调取消 |
| `MODEL_FAILED`、`RUNTIME_FAILED` | 检查模型网关、工作区配置和宿主回调 |

**失败不会撤销已经发生的外部操作。** 运行时不会自动重放请求。宿主应按业务回执核对结果，避免重复写入。若工具创建提案后才收到取消，状态为 `CANCELLED`，保留 `pauseReference()` 供核对。此时不能直接当作等待审批或成功处理。

默认情况下，模型可在下一轮处理脱敏的 `FAILED` 工具观察。开启 `stopOnToolFailure()` 后，授权或执行异常引起的 `FAILED` 会停止新派发，等待已启动工具退出后返回 `RUNTIME_FAILED`，即使已到最后一轮。普通拒绝、参数错误和显式业务冲突不触发快速失败。每个含显式冲突的批次消耗一次重决策机会，默认 1 次，设为 0 则汇总后直接返回 `CONFLICT`。冲突不会触发自动重放。

先检查 `status()`，再按需读取 `failure()`。默认允许工具失败后继续决策，因此成功运行也可能保留当前阶段的工具错误。宿主可按 `source()` 区分模型、工具授权、工具执行、输出交付和其他运行时异常，并通过 `cause()` 恢复业务错误码。输出交付失败优先于渠道包装异常，接收端异常细节不会返回。用 `observe(listener)` 记录 `RunEvent.ToolFinished`，区分工具未开始、已返回和已开始但结果未知。

`RunResult` 的轨迹与工具观察仅来自最后实际执行的阶段。阶段之间耗尽预算时，两者均为空。运行级调用元数据仍然保留。
