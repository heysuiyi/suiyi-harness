# 多角色写作与项目接入

[返回设计目录](README.md) · [Runtime 单轮执行](runtime.md)

## 第一版的串行工作流

[Workflow](../src/main/java/online/putl/harness/orchestration/Workflow.java) 将多个已绑定身份的 AgentLoop 组成阶段。以下示例假设 author 与 reviewer 已由宿主绑定到同一个 Workspace，各自的 Contributor 只读取职责所需的成果。

```java
var workflow = new Workflow(List.of(
        new Workflow.Stage("write", author.requiring((request, completion) ->
                !completion.changes().getOrDefault("draft", "").isBlank()), "写入初稿", 4),
        new Workflow.Stage("review", reviewer, "审阅已发布初稿", 3)));
var result = workflow.run(6);
```

每个阶段最多使用自身限制和剩余总轮数中的较小值。上例作者若用了 4 轮，审稿人只剩 2 轮。工作流只在前一阶段 COMPLETED 后继续。nextStage 标明第一个未完成的阶段，成功时为空字符串。outcomes 只供宿主查看，阶段之间不会自动传递答复、工具记录或权限。

整个流程没有跨阶段事务，前面已提交的成果会保留。重新调用 run 会从头开始。需要人工跟进时，宿主可以检查已完成的阶段，再组织剩余工作。可运行示例见 [WorkflowTest](../src/test/java/online/putl/harness/orchestration/WorkflowTest.java)。

## 一份稿件如何经过三个角色

[AgentRuntimeTest](../src/test/java/online/putl/harness/AgentRuntimeTest.java) 中的 handoffAcrossRolesAndRestore 使用固定回调模拟四轮协作。测试验证数据交接和权限，不评价模型的写作质量。

| 轮次 | 角色 | 本轮选入的成果 | 提交内容 | 版本 |
| --- | --- | --- | --- | --- |
| 1 | 编者 | 无 | outline 为“缓存失效” | 0 → 1 |
| 2 | 作者 | outline | draft 为“设置过期时间” | 1 → 2 |
| 3 | 审稿人 | draft | review 为“补充随机抖动” | 2 → 3 |
| 4 | 作者 | review、draft | draft 更新为“设置过期时间并引入随机抖动” | 3 → 4 |

第二轮结束后，测试用快照创建了新的工作区实例。审稿人可以直接读取初稿。作者修订时同时获得正文和意见，前一轮的对话记录无需传递。初始工作区还包含 private，角色无权读取，所以即使组装器尝试选取它，也不会出现在模型输入中。

在项目根目录运行单个场景：

```powershell
mvn "-Dtest=AgentRuntimeTest#handoffAcrossRolesAndRestore" test
```

## 为什么同一位作者要用两套上下文

初稿需要大纲，此时正文还不存在。修订需要正文和反馈，此时大纲可以按任务选填。同一个 Role 可以复用，宿主按阶段选择不同的 ContextAssembler。下面的片段沿用[首页示例](../README.md)中的导入，并假设 space 已有 draft 和 review。

```java
var writer = new Role("writer", "按审稿意见修订",
        Set.of("outline", "draft", "review"), Set.of("draft"));
var revision = new ContextAssembler(4000, b -> b.text().length(), List.of(
        ContextAssembler.artifact("draft", 10, true),
        ContextAssembler.artifact("review", 9, true),
        ContextAssembler.artifact("outline", 1, false)));
var context = new AgentRuntime(space, revision).prepare(writer, "修订第二节");
```

### 评审意见何时失效

如果人工先修改了正文，旧意见可能已经失效。工作区提交版本只能发现本轮读取之后发生的并发更新，无法判断此前保存的 review 是否仍适用于当前 draft。

建议宿主保存稿件内容摘要或业务修订号，并让审稿意见引用对应标识。修订前由 Contributor 比对标识。如果不一致，应暂停修订并重新审稿。不要直接把当前工作区版本当成稿件修订号，写入评审意见本身也会增加工作区版本。

## 从串行交接走向团队协作

以下是后续方案，当前版本没有内置团队调度器。

1. **先验证任务交接。** 由宿主指定当前角色、预期成果和验收条件。接入 Chat Book 时可先在同一份稿件上预览上下文，对比原流程，暂不写回正式数据。
2. **再验证并行评审。** 事实核查和文字校对可以读取同一版稿件，各自返回独立意见。由于当前版本是工作区级别，建议由宿主收集两份提案，校验稿件未变化后统一提交。直接并行调用两次 run 可能产生版本冲突。
3. **最后引入负责人。** 让负责人根据验收结果提出下一项任务，宿主校验允许调用的角色、剩余轮次和成本。把最终验收、失败退出和人工接管作为明确的结束条件。

PPT 可以沿用相同的交接过程。以 slide/2 为当前成果，设计师读取版式约束和页面文案，审阅人读取对应版本的渲染检查结果。当前成果值为字符串，图片和大型文件可由宿主管理，仅把可授权解析的资源标识及摘要写入工作区。
