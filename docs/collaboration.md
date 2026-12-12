# 角色交接与阶段验收

[设计首页](README.md) · [单轮接口](runtime.md) · [多轮运行](loop.md)

宿主决定阶段顺序、每个角色的权限和验收条件。多个角色可以通过同一个 `Workspace` 交换已提交的成果。每个阶段独立构建模型输入，上一阶段的答复、工具历史和权限不会自动传递。

## 按顺序执行阶段

下例假设宿主已经创建两个绑定到同一工作区的 `AgentLoop`。其中 `producer` 可以写入 `result`，`consumer` 只读该键，并通过 `ContextAssembler.artifact("result", 0, true)` 将它选入上下文。

```java
var workflow = new Workflow(List.of(
        new Workflow.Stage("publish", producer.requiring(CompletionChecks.publishes("result")), "发布结果", 4),
        new Workflow.Stage("consume", consumer, "读取已发布的结果", 3)));
var result = workflow.run(6);
```

[Workflow](../src/main/java/online/putl/harness/orchestration/Workflow.java) 给每个阶段分配自身上限和剩余总轮数中的较小值。若第一阶段使用了 4 轮，第二阶段最多还能使用 2 轮。

- [CompletionChecks.publishes](../src/main/java/online/putl/harness/core/CompletionChecks.java) 要求本次提案包含每个指定键，值均非空白。即使工作区已有 `result`，本次遗漏该键也会返回 `REJECTED`，工作区不变，第二阶段不会启动。
- 提交与旧值相同的非空文本可以通过该检查。若还需校验内容差异，可叠加 `requiring`。只读阶段无需声明必交键。
- 只有当前阶段返回 `COMPLETED` 才继续。总轮数耗尽、取消或等待补充输入都会停止交接。`nextStage` 标明首个未完成的阶段，全部完成时为空字符串。
- 宿主可从 `outcomes` 查看已执行阶段的结果。后续阶段失败时，先前的提交仍然保留。再次调用 `run` 会从第一阶段开始。

对应测试见 [WorkflowTest](../src/test/java/online/putl/harness/orchestration/WorkflowTest.java) 和 [StageContractTest](../src/test/java/online/putl/harness/workflow/StageContractTest.java)。

使用 [Workflow.runStreaming](streaming.md#按阶段接收) 时，宿主可在每个阶段结束前收到带阶段名的模型文本和工具进度。预览不会自动转交给其他角色。

## 在多个阶段共享截止时间

[Deadline](../src/main/java/online/putl/harness/core/Deadline.java) 从创建时开始按单调时钟计时，直接用作现有取消信号。每次运行创建一个实例，所有阶段共用它。以下示例把宿主取消与超时合并。

```java
var deadline = Deadline.after(Duration.ofSeconds(30));
var result = workflow.run(6, () -> cancelled.get() || deadline.getAsBoolean());
```

仅限制时间时可直接调用 `workflow.run(6, deadline)` 或 `agent.run(task, 4, deadline)`。时间耗尽后按取消处理，保留已提交的成果和已经返回的观察。运行库不会强行中断阻塞中的回调。模型和工具应检查自己的 `cancelled()`，也可按 `deadline.remaining()` 设置 I/O 超时。剩余时间为零时直接停止，避免传给将零解释为无限等待的接口。

## 同一个角色如何按阶段选取输入

[AgentRuntimeTest](../src/test/java/online/putl/harness/AgentRuntimeTest.java) 中的 `handoffAcrossRolesAndRestore` 使用四次单轮调用验证角色权限、输入选择与快照恢复。下表只列出本轮选入的成果，省略固定的指令和任务块。

| 轮次 | 角色 | 选入的成果 | 本轮提交 | 工作区版本 |
| --- | --- | --- | --- | --- |
| 1 | source | 无 | input = value | 0 → 1 |
| 2 | processor | input | result = v1 | 1 → 2 |
| 3 | validator | result | feedback = retry | 2 → 3 |
| 4 | processor | feedback、result | result = v2 | 3 → 4 |

第二轮结束后，宿主用快照创建新的工作区实例。后两轮在新实例上执行，原实例中的 `result` 仍为 `v1`。各角色都没有 `private` 的读取权限，即使组装器尝试选取该键，也无法得到它的值。

第二轮和第四轮复用同一个 `Role`。第二轮只需要原始输入，第四轮要求反馈和上一次结果同时存在。宿主可以为第四轮配置独立的组装器，并在调用模型前预览输入。

```java
var processor = new Role("processor", "更新结果",
        Set.of("input", "result", "feedback"), Set.of("result"));
var retry = new ContextAssembler(4000, b -> b.text().length(), List.of(
        ContextAssembler.artifact("result", 1, true),
        ContextAssembler.artifact("feedback", 2, true)));
var context = new AgentRuntime(restored, retry).prepare(processor, "根据反馈更新结果");
```

## 判断反馈是否仍然有效

提交 `feedback` 会增加工作区版本，即使 `result` 没有变化。反过来，若 `result` 在本轮读取前已被替换，工作区的并发检查也无法判断已有反馈对应哪个结果。

若需要限定反馈的适用版本，可用 [ContextAssembler.checkedArtifact](../src/main/java/online/putl/harness/ContextAssembler.java) 代替上面的两个 `artifact`。假设宿主从同一条可信校验记录取得原始结果 `checkedResult` 和对应的反馈 `expectedFeedback`。

```java
var checked = new ContextAssembler(4000, b -> b.text().length(), List.of(
        ContextAssembler.checkedArtifact("result", checkedResult::equals),
        ContextAssembler.checkedArtifact("feedback", expectedFeedback::equals)));
```

每轮准备输入时，只有可读且存在的值才会传给谓词。匹配后，完整原文作为必需的 `DATA` 块参与预算检查。若条件不匹配，单轮准备抛出 `ConcurrentModificationException`，多轮返回 `CONFLICT`，该轮不会调用模型。缺失或不可见时沿用必需成果的失败行为，多轮返回 `RUNTIME_FAILED`。

按原文比较无法区分内容相同的两个修订号。需要识别这种变化时，宿主可校验值中携带的修订号，并在外部存储写入时再次检查版本。并行处理同一版本时，宿主可以先收集多份提案，再核对目标版本并统一提交，避免多个运行直接提交产生版本冲突。

若需要在发布前反复生成、预检和评审候选，可独立使用 [ReviewLoop](typed-runtime.md)。它只返回通过检查的候选，发布时机由宿主决定。
