# suiyi-harness 0.4.0 顶层设计 · 强类型配置与可组合模块

**[0.4.0 正式版与升级指南](release-0.4.0.md)**。基线为 [0.3.1 正式版](release-0.3.1.md)（[`f845bfe`](https://github.com/heysuiyi/suiyi-harness/commit/f845bfe4f3c9588154214378fb42ed6d34fb604b)）。目标环境为 Java 17+，核心继续只依赖 `java.base`。新增接口及逐项验证见[实现与验收](progress-0.4.0.md)。[附录](#附录-在-031-上验证组合)可以直接用 0.3.1 运行。

**一个读稿模块应当能同时用于只读助手和共创助手。** 应用通过装配决定启用哪些能力，通过配置决定每次运行能消耗多少资源。用户能操作的对象与允许外发的内容，仍须在每次访问时核验。

[使用方式](#1-从应用如何使用开始) · [领域与依赖](#2-领域与依赖方向) · [生命周期](#3-定义与运行状态) · [类型与枚举](#4-类型与枚举) · [配置](#5-强类型配置) · [模块](#6-模块装配) · [扩展点](#7-一次请求经过的扩展点) · [接入与迁移](#8-接入与迁移) · [验收](#9-验收标准)

## 1 从应用如何使用开始

一家内容平台已经有文章服务、审批服务和模型渠道。阅读页只需要读稿，创作页允许申请改稿，独立评审则需要作者和评审分阶段工作。这三个入口应共用模型接入、工具调度和权限检查机制。新增一个业务工具时，应用可以独立发布，核心执行循环保持不变。

### 1.1 保留最小入口

仅接入模型时，继续使用 0.3.1 的写法。应用无需声明模块、配置文件或容器。

```java
var assistant = Harness.builder().model(model).build();
var answer = assistant.run("把这句话改写成简短的操作提示");
```

### 1.2 复用一组声明，构建不同的助手

应用提供三个模块。`binding` 从本次会话输入取得已核验的稿件访问能力，`read` 同时声明读取工具、可见条件与历史外发检查，`propose` 声明提案工具及其审批条件。两个助手复用[同一个读取模块](#62-模块之间通过能力协作)。

```java
var reading = Workspace.builder()
        .install(binding)
        .install(read)
        .build();

var writing = Workspace.builder()
        .install(binding)
        .install(read)
        .install(propose)
        .build();

var options = HarnessOptions.builder()
        .runtime(r -> r.maxTurns(2).maxConflictReplans(0))
        .tools(t -> t.failurePolicy(ToolFailurePolicy.STOP))
        .context(c -> c.maxContextUnits(16_384))
        .build();

var reader = Harness.builder().model(model).options(options).workspace(reading).build();
var editor = Harness.builder().model(model).options(options).workspace(writing).build();

try (var session = editor.open(verifiedInput)) {
    var result = session.run("读一下标题，修改前先让我确认");
    // 宿主根据 status() 和 pauseReference() 决定下一步。
}
```

即使同一位作者拥有改稿权限，`reader` 也没有提案工具。换成 `editor` 后，工具是否可见还取决于当前稿件状态和授权。读稿和申请确认最多用两轮，等待确认不额外调用模型。用户确认时，业务服务凭回执重新校验并提交。

### 1.3 本版要解决的问题

[0.3.1 的构建器](../src/main/java/online/putl/harness/Harness.java)已能设置预算、工作区、计划和监听器。连续两次调用 `workspace(...)` 会替换前一次定义。接入方想复用多组声明时，需要自行合并。[工作区](../src/main/java/online/putl/harness/Workspace.java)已经支持按类型绑定能力和声明依赖，适合直接承担组合工作。

| 本版交付目标 | 沿用的基础 |
| --- | --- |
| 同一份配置可复用，宿主能核对最终上限，模型适配器能取得与调度器一致的本轮额度 | `Harness.Builder` 的旧方法、`ToolRun.Limits` 和现有预算检查 |
| 工作区可以显式安装、嵌套组合模块 | `Workspace.Builder`、`Workspace.Resource`、`WorkspaceContext` |
| 明确每类扩展点的所有权、执行顺序、冲突和失败语义 | [工作区与会话](workspace.md)、[模型与执行循环](loop.md) |

这里借鉴 Spring 的三种做法。应用在一个入口显式组装依赖，相关参数绑定为一组有类型的配置，每个对象都有明确的作用域。一个逻辑模块只要能独立装配、替换和测试，就可以先留在同一个 JAR 中。有独立外部依赖或发布周期的适配器再单独拆包。

持久任务恢复、长期记忆、多 Agent 并行协作留给后续设计。0.4.0 不引入依赖注入容器、类路径扫描或模块依赖图。已有工作区可[逐步提取声明](#83-迁移已有工作区)。

## 2 领域与依赖方向

从应用的装配入口向下看，`Harness` 接收模型、工作区、执行计划、配置和诊断监听器。模块只在装配阶段贡献工作区声明。运行时通过既有接口使用这些声明生成的能力。

```mermaid
flowchart TB
    App["应用装配入口"] --> B["Harness.Builder"]
    App --> Mod["WorkspaceModule"]
    Mod --> WB["Workspace.Builder"]
    WB --> W["Workspace"]
    W --> B
    Opt["HarnessOptions"] --> B
    B --> H["Harness · 已解析配置"]
    H --> S["Session"]
    S --> R["HarnessRuntime · Plan / Stage / Role"]
    R --> L["AgentLoop"]
    L -->|ModelRequest 与本轮额度| M["ModelClient"]
    L --> T["TurnRuntime"]
    T --> C["当前轮次的上下文、资源与工具"]
    L --> O["RunEvent"]
```

上图展示装配和调用关系。`ModelClient` 由宿主提供，`TurnRuntime` 由工作区侧实现。[AgentLoop](../src/main/java/online/putl/harness/core/AgentLoop.java) 只通过这两个接口请求决策和执行本轮操作。运行时无需知道模块的安装过程。

| 领域 | 稳定职责 | 入口或实现位置 |
| --- | --- | --- |
| 装配与配置 | 选择实现、合并配置、构建可复用定义 | `Harness`、`Workspace`、[配置](../src/main/java/online/putl/harness/config/)和[模块](../src/main/java/online/putl/harness/module/) |
| 模型 | 在一次请求中返回一个决策，适配渠道和流式协议 | [client](../src/main/java/online/putl/harness/client/) |
| 工作区与资源 | 绑定访问范围，定位对象、版本和选区 | `WorkspaceContext`、[resource](../src/main/java/online/putl/harness/resource/) |
| 上下文 | 按角色选择材料，区分可信指令与外部数据 | [ContextAssembler](../src/main/java/online/putl/harness/ContextAssembler.java)、`WorkspaceView` |
| 工具 | 描述可执行动作，检查参数、授权并执行 | [runtime.tool](../src/main/java/online/putl/harness/runtime/tool/)、`ToolScheduler` |
| 执行 | 组织阶段、推进决策、管理共享额度、交付成果 | [HarnessRuntime](https://github.com/heysuiyi/suiyi-harness/blob/v0.4.0/src/main/java/online/putl/harness/HarnessRuntime.java)、[core](../src/main/java/online/putl/harness/core/) |
| 策略 | 在发送、调用、验收等具体位置作出业务判断 | `authorizingRequests`、`guard`、`Stage.acceptance` |
| 诊断 | 向宿主报告耗时、派发结果和输入选择 | [observability](../src/main/java/online/putl/harness/observability/) |

**依赖方向。** 业务模块依赖公开声明接口。配置对象只存放值。运行时接受解析后的值和已选定的行为。Spring、模型 SDK、数据库驱动和业务 DTO 留在接入方或可选适配层。保留现有公开类型的包路径，避免为了统一目录破坏消费端的导入和二进制链接。

## 3 定义与运行状态

借鉴 Spring 对定义和实例的区分，先确定一个对象由谁创建、被谁共享、何时释放。`Run` 和 `Turn` 在本文表示执行范围，`TaskRequest` 描述一次提交。这里不要求新增同名持久化实体。

| 范围 | 可以保存什么 | 何时失效 |
| --- | --- | --- |
| `Harness` 与 `Workspace` 定义 | `Harness` 持有已解析配置、模型和计划。`Workspace` 保存工厂和工具声明 | 应用替换定义时。实例能否共享还取决于传入对象是否线程安全 |
| `WorkspaceHandle` | 一个已验证的访问范围及该范围内共享的提供者 | 会话和资源访问全部结束后由宿主关闭 |
| `Session` | 本次输入、能力绑定、通信、订阅、按角色隔离的读取历史 | 会话关闭时。一次只运行一个任务 |
| 一次 `run` | 轮次、工具和冲突额度，阶段间显式发布的成果 | 本次运行结束时。下一次运行重新分配 |
| `Stage` | 当前角色、验收条件、工具观察、调用 ID 和来源代号 | 阶段结束时。下一阶段重新建立观察历史和代号映射 |
| `Turn` | 本轮额度快照、可见的指令、材料、操作目标和工具集合 | 下一次决策重新组装 |
| `Invocation` | 本次调用的参数、执行许可、进度和私有回执 | 调用结束后只交付协议允许的结果 |

**跨阶段交接。** [ArtifactStore](../src/main/java/online/putl/harness/ArtifactStore.java) 按 `Role.writable` 检查提交，按 `Role.readable` 过滤提供给贡献者的成果快照。下一阶段只从这份快照取得获准交接的成果。前一阶段的私有观察不会自动传给下一阶段。显式调用元数据可由宿主跨阶段汇总。

**模块的会话状态。** `ctx.reads(role)` 以完整的 `Role` 为键，同一角色在同一会话中可以跨任务使用读取记录。`data`、`fact`、指令和监听器缓存中的业务值由模块按角色及当前权限筛选。例如作者把私有批注放在会话缓存中，即使未通过 `changes` 发布，向所有角色返回该缓存的贡献者仍会把批注送入评审请求。贡献者应先检查当前角色，再选取允许的字段。每条消息独有的检索标记、候选稿和审批回执应随消息创建和释放。

打开入口按声明选择。无提供者时可用 `harness.run(text)` 创建临时会话，或用 `harness.open(inputs...)` 绑定会话输入。注册提供者后，宿主先验证身份与工作区成员资格，再打开句柄。

```java
try (var space = harness.openWorkspace(workspaceId, verifiedScope);
     var session = space.openSession(verifiedInput)) {
    var result = session.run(new TaskRequest(text, references, focus));
}
```

句柄允许多个独立会话并发访问。切换身份时重新打开句柄，访问时复核最新权限。同一工作区中的任务不共享私有参数、审批号或阶段代号。详见[共享工作区设计](design-0.3.0.md#2-核心抽象与所有权)。

## 4 类型与枚举

**判断一个概念是否适合核心枚举，可以看增加一个成员时谁需要跟着修改。** 新增调度方式需要调度器理解它。新增一个业务工具只需要接入方定义处理器和权限。

| 概念 | 建模方式 | 示例 |
| --- | --- | --- |
| 框架能够穷举的行为、用途和状态 | 枚举随所属领域维护 | `ExecutionMode`、`ResourceAccess.Purpose`、`RunResult.Status`、`Observation.Status` |
| 分支有限且每个分支携带不同数据 | 密封接口与记录类型 | `Decision.Use`、`Batch`、`Ask`、`Finish` |
| 具有身份或值相等语义的对象 | 不可变值对象 | `ResourceId`、`ResourceRef`、`TaskRequest` |
| 随部署或实例变化的参数 | 分组的不可变配置 | 轮次、并发上限、上下文预算 |
| 接入方可自行增加的实现或名称 | 接口、工厂、稳定标识 | `ModelClient`、`ResourceProvider`、工具名、角色 ID |
| 只有应用能穷举的业务操作 | 宿主自己的枚举 | Chat Book 的 [WritingTool](https://github.com/heysuiyi/chat-book-cloud/blob/053207c6bb8fabd5563660c0be80f699b1a0cb8d/chat-book-cloud-agent/src/main/java/com/putl/agentservice/workspace/WritingTool.java) |

0.4.0 增加 [ToolFailurePolicy](../src/main/java/online/putl/harness/config/ToolFailurePolicy.java) 枚举，保留现有运行状态。`Observation.Status` 描述一次工具反馈，`RunResult.Status` 描述运行结果。一次工具失败后，模型仍可能在剩余额度内完成任务。

```java
public enum ToolFailurePolicy {
    CONTINUE,
    STOP
}
```

**策略只处理转换为 `Observation.Status.FAILED` 的工具失败。** [ToolRegistry](../src/main/java/online/putl/harness/runtime/tool/ToolRegistry.java) 在工具授权和执行处捕获可处理的异常。会话守卫、外发检查和验收回调由运行时处理。下表按单项调用说明，假设没有并发取消或输出失败。

| 触发条件 | `CONTINUE`（默认） | `STOP` |
| --- | --- | --- |
| `Tool.authorize` 或处理器抛出普通异常，如 `IllegalStateException` | 生成脱敏的 `FAILED` 观察，有剩余轮次时可续答。最后一轮无后续决策时返回 `TURN_LIMIT` | 停止新派发，等待已启动的调用退出，保留实际观察并返回 `RUNTIME_FAILED`，最后一轮也适用 |
| `guard` 或 `Tool.authorize` 返回 `false` | 生成 `DENIED` 观察，处理器不执行 | 同左 |
| 参数不匹配或私有输入校验返回 `false` | 生成 `INVALID_ARGUMENTS` 观察，跳过授权和处理器 | 同左 |
| `guard` 抛出 `IllegalStateException` | 返回 `RUNTIME_FAILED`，该项没有 `FAILED` 观察 | 同左 |
| `authorizingRequests` 返回 `false` | 返回 `DENIED`，本轮模型调用数为 0 | 同左 |

宿主先检查 `RunResult.status()`，再查看 `failure()`。续答成功也可能保留本阶段的工具异常。显式冲突、取消和输出失败沿用[现有优先级与回执语义](loop.md#返回状态与重试)。两种策略都不会自动重放写入。外部操作结果未知时由宿主查业务回执。

保留 `NEEDS_INPUT` 的两种用法。普通澄清由 `Decision.Ask` 发起，跨请求确认由 `Tool.Result.pause(reference)` 交还宿主引用。用户补充信息不构成批准。新增枚举成员或密封分支时，需检查消费端的穷举 `switch`、序列化和降级行为。

## 5 强类型配置

### 5.1 分组与默认值

[HarnessOptions](../src/main/java/online/putl/harness/config/HarnessOptions.java)、分组配置和 [ResolvedHarnessOptions](../src/main/java/online/putl/harness/config/ResolvedHarnessOptions.java) 位于 `online.putl.harness.config`。应用可以只指定关心的字段。已有方法继续可用，并与新入口共用校验和默认值。

| 对象 | 何时生成 | 谁使用 |
| --- | --- | --- |
| `HarnessOptions` | 应用构建配置时，保留每个字段是否显式设置 | 多个构建器可以共用同一份不可变输入 |
| `ResolvedHarnessOptions` | `Harness.Builder.build()` 合并、推导并校验后固定，所有字段都有值 | `Harness` 按此分配每次运行的预算，宿主通过 `harness.resolvedOptions()` 只读核对最终值 |
| `TurnBudget` | 每次准备模型决策时，从本次运行的实际余额生成 | [模型适配器和请求估算器](#53-模型适配器如何获知剩余额度)读取同一份不可变快照 |

解析结果只包含下表中的数值和枚举，不包含模型、监听器、用户信息或可变计数器。应用可用 `harness.resolvedOptions().tools().maxToolCalls()` 核对总上限。执行中的扣减由 [HarnessRuntime](https://github.com/heysuiyi/suiyi-harness/blob/v0.4.0/src/main/java/online/putl/harness/HarnessRuntime.java) 和 [ToolRun](../src/main/java/online/putl/harness/core/ToolRun.java) 管理。

| 配置组 | 字段 | 默认值 | 与 0.3.1 的对应关系 |
| --- | --- | --- | --- |
| `RuntimeOptions` | `maxTurns` | 16 | 同名方法。所有阶段共享，批量调用只耗一轮决策 |
| `RuntimeOptions` | `maxConflictReplans` | 1 | 同名方法。每个含显式冲突的批次消耗一次机会，允许设为 0 |
| `ToolOptions` | `maxCallsPerTurn` | 1 | 同名方法。单轮最多提出的调用数 |
| `ToolOptions` | `maxToolCalls` | 跟随最终的 `maxTurns` | 同名方法。所有阶段按调用项共享总额度 |
| `ToolOptions` | `maxConcurrency` | 1 | 同名方法。只约束本次运行中声明为 `PARALLEL` 的工具 |
| `ToolOptions` | `failurePolicy` | `CONTINUE` | 新增实例方法 `failurePolicy(policy)`。旧方法 `stopOnToolFailure()` 等价于 `failurePolicy(STOP)` |
| `ContextOptions` | `maxContextUnits` | 65,536 | `contextBudget(int)`。按 UTF-16 码元计算选入材料的长度 |
| `ObservationOptions` | `traceLevel` | `TOOLS` | 新增实例方法 `traceLevel(level)`。未安装监听器时仍不发送事件 |

`TraceLevel.LIFECYCLE` 向诊断监听器发送 `Started`、`Finished`。`TOOLS` 还发送 `ToolFinished`，与 0.3.1 注册 `observe(...)` 时一致。事件按阶段内的循环分别产生。依赖逐项 `NOT_STARTED`、`RETURNED`、`UNCERTAIN` 信号的宿主应保留 `TOOLS`。切换到 `LIFECYCLE` 后，仅凭工具观察无法还原所有未返回的派发结果。外部写入是否生效仍以业务回执为准。

过滤只发生在诊断事件交付处。`HarnessRuntime` 按阶段的 `trace().size()` 扣减共享轮次，任何级别都要保留输入轨迹、模型用量、工具观察和阶段剩余额度。诊断事件不得包含正文、私有参数或审批引用。

模型适配器、监听器和授权函数由代码装配。以下两个现有入口也需要应用提供额外的业务判断。

- `requestBudget(window, reservedOutput, estimate)` 由渠道提供估算器。窗口必须为正，输出预留在 0 与窗口大小之间，三者使用同一单位。工作区的 [ContextAssembler](../src/main/java/online/putl/harness/ContextAssembler.java) 按码元选材，渠道在外发前检查包含模板、历史、工具说明与协议编码的完整请求。
- `stopOnRepetition(sameResults, names)` 需要宿主明确指定结果可重复比较的确定性读取工具，阈值至少为 2。安装读取模块时不自动为其启用重复检测。

### 5.2 覆盖顺序与校验

1. **保留未设置状态。** 分组配置保留每个字段是否显式给出。实现可以使用 `OptionalInt` 等类型。构造应用配置时不提前填入推导值。
2. **按字段合并。** 优先级从低到高依次为框架默认值、`options(...)` 传入的应用配置、`Harness.Builder` 直接指定的实例值。重复调用 `options(...)` 或同一个分组方法时只合并显式字段。同层同字段取最后一次显式值。空配置不清除前值。
3. **推导依赖项。** 先确定 `maxTurns`。仅当所有层都没有指定 `maxToolCalls` 时，才用最终轮次补齐总调用数。
4. **验证并固定。** 非法单值在接收时拒绝，组合约束在构建时检查。错误指出字段路径和约束。构建完成后改动原构建器不影响已建实例。

可以用 `base.withOverrides(overrides)` 合并两份不可变配置，再调用 `resolve()` 查看这一层的默认值和推导值。交给 `Harness.Builder.options(...)` 时传入保留缺省状态的 `HarnessOptions`。下例的两种调用顺序得到相同结果。

```java
var app = HarnessOptions.builder()
        .runtime(r -> r.maxTurns(8))
        .tools(t -> t.maxCallsPerTurn(3).maxConcurrency(2))
        .build();

var first = Harness.builder().model(model).options(app).maxTurns(4).build();
var second = Harness.builder().model(model).maxTurns(4).options(app).build();
```

| 应用配置 | 实例设置 | 最终结果 |
| --- | --- | --- |
| `maxTurns=8`，未填总数 | `maxTurns(4)` | 4 轮、总计 4 次工具调用 |
| `maxTurns=8`，`maxToolCalls=12` | `maxTurns(4)` | 4 轮、总计 12 次工具调用 |
| `maxCallsPerTurn=3` | `maxToolCalls(2)` | 允许构建。模型一次提出 3 项时整批返回 `TOOL_LIMIT`，派发 0 项 |
| 先传 `failurePolicy=STOP`，再传只含 `maxConcurrency=2` 的配置 | 无 | 保留 `STOP`，并发上限为 2 |
| `failurePolicy=STOP` | `failurePolicy(CONTINUE)` | 允许该实例续答，交换应用与实例方法的调用顺序结果相同 |
| `failurePolicy=CONTINUE` | `stopOnToolFailure()` | 该实例采用 `STOP`。同一构建器随后显式设置 `failurePolicy(CONTINUE)` 可切回 |
| `traceLevel=TOOLS` | `traceLevel(LIFECYCLE)` | 仅过滤该实例的工具诊断事件 |
| 默认配置 | `maxConflictReplans(0)` | 首次明确冲突后返回 `CONFLICT`，不追加模型决策 |
| 默认配置 | `maxToolCalls(0)` | 拒绝显式零值。轮次、调用次数、并发度、上下文长度均须为正 |

外部配置只能调节应用允许的运行参数。租户硬性限额由宿主根据**最终值**校验或收紧，用户身份、凭据、资源授权和审批结果不能经由配置覆盖。工具仍按自身的 `SINGLE`、`SERIAL` 或 `PARALLEL` 声明调度。需要审批的工具由应用声明为 `SINGLE`。

### 5.3 模型适配器如何获知剩余额度

项目取证需要提示模型「还可决策几轮、总共还能读几次、本轮最多读几次」。[ModelRequest.turn()](https://github.com/heysuiyi/suiyi-harness/blob/v0.4.0/src/main/java/online/putl/harness/client/ModelRequest.java) 从每个阶段的第 1 轮重新计数，`observations()` 只保留本阶段本轮选中的历史。跨阶段、裁剪旧历史或收紧实例配置后，适配器根据常量和观察条数计算的余额可能失真。

[TurnBudget](../src/main/java/online/putl/harness/client/TurnBudget.java) 是只读快照。在本轮调用项预留之前，使用调度器相同的计数器计算以下三个值。快照只供宿主适配器读取，框架继续在派发前检查实际额度。

| 字段 | 定义 |
| --- | --- |
| `remainingTurns` | 含当前决策的剩余模型轮次，等于进入阶段时的可用轮次减去本阶段已消耗的轮次 |
| `remainingToolCalls` | 本次 `run` 的总调用上限减去此前各轮已预留的调用项数，包含本阶段已用的额度。余额可为 0 |
| `maxCallsThisTurn` | `min(maxCallsPerTurn, remainingToolCalls)`。仍受工具模式和权限约束，并发度只限制同时执行的数量 |

例如，总预算为 4 轮、3 次调用，每轮最多 3 项。作者第一轮读两项，第二轮发布候选。评审第一轮没有作者的工具观察，仍只剩一次工具调用。

| 阶段与决策 | `remainingTurns` | `remainingToolCalls` | `maxCallsThisTurn` |
| --- | ---: | ---: | ---: |
| 作者第 1 轮，申请两项读取 | 4 | 3 | 3 |
| 作者第 2 轮，发布候选 | 3 | 1 | 1 |
| 评审第 1 轮，申请一项读取 | 2 | 1 | 1 |
| 评审第 2 轮，提交结论 | 1 | 0 | 0 |

批次通过整批检查后按项预留，普通拒绝、参数错误或工具失败不返还额度。超额批次返回 `TOOL_LIMIT`，整批不预留、不派发。工具余额为 0 时仍可提问或完成。下一次 `run` 重新分配预算。

**接入与兼容。** 保留 `ModelRequest` 的记录组件、构造入口和 `@turn` 原有文本格式。适配器可以直接读取额度，无需解析提示文本。

- 在 [ModelClient](https://github.com/heysuiyi/suiyi-harness/blob/v0.4.0/src/main/java/online/putl/harness/client/ModelClient.java) 增加默认方法 `decide(request, budget)`，在 [StreamingModelClient](https://github.com/heysuiyi/suiyi-harness/blob/v0.4.0/src/main/java/online/putl/harness/client/StreamingModelClient.java) 增加默认方法 `stream(request, budget, onText)`。执行循环向对应入口传递快照。默认实现委托给原来的抽象方法，旧实现与 lambda 继续工作。需要额度的适配器覆写对应新方法。流式客户端通过带额度的 `decide` 调用时，也将快照传给带额度的 `stream`。
- 若渠道提示包含额度，用 `Harness.Builder.requestBudgetForTurn(window, reservedOutput, estimate)` 接收 `ToLongBiFunction<ModelRequest, TurnBudget>` 估算器。它与 `requestBudget(...)` 共用一个窗口检查，最后一次设置生效。复核外发权限后，估算与发送使用同一份请求和额度快照。
- 旧适配器无需发送新字段。框架保留单调用模式下原有的 `@turn` 长度，多调用模式中的 `maxCalls` 与 `maxCallsThisTurn` 一致。宿主自行增加的提示文本计入渠道完整请求预算。

## 6 模块装配

### 6.1 最小模块接口

0.4.0 增加 [WorkspaceModule](../src/main/java/online/putl/harness/module/WorkspaceModule.java) 和 `Workspace.Builder.install(WorkspaceModule)`。模块只接收工作区构建器，模型、执行计划、全局预算和诊断监听器由应用装配入口选择。

```java
@FunctionalInterface
public interface WorkspaceModule {
    void configure(Workspace.Builder workspace);
}
```

`install` 在调用位置同步执行 `configure`，返回同一构建器。组合模块可以继续安装子模块，声明按展开顺序进入同一份工作区定义。下面的 `writing` 由业务方提供。

```java
static WorkspaceModule writing(WorkspaceModule read, WorkspaceModule propose) {
    return workspace -> workspace.install(read).install(propose);
}
```

`install(writing(read, propose))` 与 `install(read).install(propose)` 应有相同效果。每次安装都会展开声明，框架不按 Java 类名去重。只检查当前构建器正在展开的模块实例，按对象身份判断，直接或间接回到同一实例时立即报错。一次展开结束后再次安装仍会执行，适用[各类声明的合并规则](#64-不同声明采用不同的合并规则)。装配失败后调用方丢弃该构建器，避免使用部分注册的定义。

### 6.2 模块之间通过能力协作

已有的 `resource(Class<T>, factory)` 为会话绑定一种能力。`resource(name, initializer, requiredTypes...)` 注册依赖这些能力的初始化器。`Workspace.Resource` 表示会话初始化声明，`resource.Resource` 表示业务资源。

以下示例中，一次会话只读一份已经核验的稿件版本。应用提供 `DocumentReader`，打开会话时绑定用户与稿件。`boundTarget()` 返回标识这份稿件和版本的不透明键。用户改选稿件后，应用为新目标重新打开会话。读取模块随工具一起注册外发检查，两个助手都能得到相同的保护。

```java
interface DocumentReader {
    String boundTarget();
    boolean canRead(Role role, String target);
    Optional<String> readAuthorizedTitle(Role role, String target);
    boolean canSendTitle(ModelRequest request, String target);
}

WorkspaceModule binding = w -> w.resource(
        DocumentReader.class, ctx -> ctx.input(DocumentReader.class));

WorkspaceModule read = w -> w.resource("title-reader", ctx -> {
    var documents = ctx.get(DocumentReader.class);
    var target = documents.boundTarget();
    var spec = new Tool.Spec("read_title", "读取已选文档的标题", Map.of());

    ctx.contribute(view -> {
        if (documents.canRead(view.role(), target)) view.target(spec.name(), target);
        else view.disable(spec.name());
    });

    ctx.tool(Tool.responding(spec,
            call -> call.target().filter(target::equals).isPresent()
                    && documents.canRead(call.role(), target),
            (call, progress) -> documents.readAuthorizedTitle(call.role(), target)
                    .map(title -> Tool.Result.next(new Observation.Output(title)))
                    .orElseGet(Tool.Result::denied)));

    ctx.authorizingRequests(request -> request.observations().stream()
            .noneMatch(o -> o.call().name().equals(spec.name())
                    && o.status() == Observation.Status.SUCCESS)
            || documents.canSendTitle(request, target));
}, DocumentReader.class);
```

三个检查分别回答不同的问题。

| 检查 | 由谁执行 | 拒绝时的结果 |
| --- | --- | --- |
| 本轮是否展示读取工具 | 角色给出许可范围，`contribute` 按当前身份、选中目标、版本和读取权收窄范围 | 工具从本轮列表消失。模型仍请求该工具时，处理器不执行 |
| 本次是否允许读取 | 授权函数检查本轮固定的目标。`readAuthorizedTitle` 在实际访问时复核身份、角色、原目标、版本和读取权，拒绝时返回空值 | 产生 `DENIED` 观察，模型看不到标题 |
| 选入的标题能否发往本次渠道 | `canSendTitle` 核对当前主体、原稿件及版本、当前选择和该渠道的外发权。示例要求读取权仍有效 | `authorizingRequests` 拒绝整个请求，本轮不调用模型，运行返回 `DENIED` |

隐藏工具不会清除以前的观察。以读稿后撤权为例，第二轮即使已经隐藏 `read_title`，第一轮的成功结果仍会作为最近一批观察选入。此时必须再次判断能否发送。读取权仍有效、外发权单独被撤回时也应拒绝。

本例中所有成功的 `read_title` 观察都来自同一绑定，才能共用一个 `target`。支持多目标时，应用须为每条选中结果保留可靠的原目标及版本关联，无法核实时拒绝发送。使用资源工具时可以复用 [StageResources 的 SEND 检查](../src/main/java/online/putl/harness/StageResources.java)。普通字符串工具默认没有这层关联。若标题还会从缓存、事实或渠道模板进入请求，相应贡献者和适配器也要覆盖这些路径。

**顺序保证有明确范围。** 先完成会话注册，再统一检查所有初始化器的 `requires`，最后按声明顺序初始化。因此 `read` 和 `binding` 互换顺序也能工作。能力工厂和通信工厂都在注册时按声明顺序执行，若直接调用 `ctx.get(...)` 查找后注册的类型，仍会依赖顺序。工厂应使用会话输入或构造器传入的服务，把跨能力读取放到初始化器中。

### 6.3 每个阶段可以做什么

| 时点 | 允许的操作 | 最早可发现的问题 |
| --- | --- | --- |
| `install` 与静态声明 | 注册提供者工厂、静态工具、能力工厂、通信工厂和初始化器 | 同一构建器内提供者或静态工具重名，循环安装 |
| `Harness.Builder.build()` | 合并静态工具，解析配置，选择模型和计划 | 缺少模型、通用工具与工作区工具重名、组合配置无效 |
| `openWorkspace` | 用已验证的范围创建各个提供者 | 无效范围、提供者工厂失败 |
| 会话注册 | `prepare` 处理输入，执行能力及通信工厂，收集初始化器。自定义 `prepare` 也可直接注册工具与渠道 | 输入类型错误、相同能力重复绑定、此时注册的工具重名或渠道重复 |
| 依赖检查与初始化 | 一次检查完所有必需类型，再依次执行初始化器，登记工具、规则和监听器 | 依赖缺失。初始化器注册的工具或通道与已有声明冲突 |
| 就绪与运行 | 读取当前状态、生成本轮视图、授权与执行 | 未知工具、目标或数据源冲突、撤权、预算不足、验收失败 |
| 关闭或打开失败 | 按所有权清理已登记资源 | 释放失败保留原始异常和清理异常 |

复用 [WorkspaceContext](../src/main/java/online/putl/harness/WorkspaceContext.java) 的注册与就绪状态。缺少 `DocumentReader` 时，错误至少指出 `title-reader` 和所缺类型，所有会话初始化器均未执行。此前已运行的能力工厂可能已经分配资源，因此需要在创建时调用 `ctx.own(...)`。提供者自有资源使用 `WorkspaceBinding.own(...)`。关闭时按各自登记的逆序释放，宿主共享的服务仍由宿主关闭。

**审批通道由应用绑定。** 建议在装配入口调用 `Workspace.Builder.communication(factory)`，由工具初始化器取得 `ctx.communication()::approve`。该工厂在所有初始化器之前执行，即使声明写在工具模块之后也能生效。若改由靠后的初始化器绑定，先前取得的方法引用会一直指向 `Communication.NONE`，审批默认拒绝。第二次绑定在实际登记时立即报错。

### 6.4 不同声明采用不同的合并规则

| 声明 | 合并规则 |
| --- | --- |
| 顶层 `model`、`runtime`、`workspace`、`observe` | 各保留一个有效值，重复设置时替换。多个诊断接收方可由宿主组成一个监听器。`options` 按[字段优先级](#52-覆盖顺序与校验)合并 |
| 工具与提供者 | 各自在自己的命名空间内按名称唯一。重复注册报错，禁止静默替换 |
| 能力、通信通道 | 每个会话按声明的 `Class` 精确绑定一份能力，最多绑定一个通信通道 |
| `Workspace.Resource`、`ctx.on` | 初始化器名称用于诊断，同名仍逐个执行。订阅按事件实际类型匹配，按登记顺序通知，重复登记会重复通知 |
| `contribute`、`location` | 每次生成视图按登记顺序调用，采样须无副作用。多次给出位置时最后一次生效，建议由一个模块负责 |
| `fact`、`instruction`、`target` | 各自按键合并，同键同值可重复，异值使本次视图组装失败。指令只接受可信来源 |
| `data` | 只允许 `DATA` 块。源名称在本轮候选块中必须唯一，同名同文也会失败。禁止 `@` 前缀，避开内置的 `task` 和 `role`，建议使用 `draft/summary` 这类带业务前缀的名称 |
| `guard`、`authorizingRequests` | 各自按登记顺序做短路逻辑与。后注册的允许条件无法撤销之前的拒绝。未注册外发检查时，普通工具的历史默认可发送 |
| `disable`、`target` | 禁用集合取并集。两者只接受本次会话已注册的工具名，未知名称使本次视图组装失败 |

[视图](../src/main/java/online/putl/harness/WorkspaceView.java)和[上下文](../src/main/java/online/putl/harness/ContextAssembler.java)中的动态冲突在采样或选材时才能发现。首次组装遇到上述冲突时返回 `RUNTIME_FAILED`，模型调用数为 0。可选材料即使因预算被省略，也要遵守源名称唯一性。

**安装模块只声明能力。** 宿主按身份决定当前能做什么。模块在 `configure` 阶段不得读取当前用户、访问模型或执行写入。上述约束适用于受信任的应用代码，模块接口本身不提供第三方代码沙箱。

## 7 一次请求经过的扩展点

以「读稿后提交改稿提案」为例。应用给出判断的依据，框架保证在正确的时点执行判断。

| 时点 | 已有扩展点 | 契约与失败处理 |
| --- | --- | --- |
| 打开会话 | `Workspace.prepare`、`Workspace.Resource` | 完成绑定和依赖校验。打开失败时清理自有资源，不请求模型 |
| 进入阶段 | `HarnessRuntime.Plan`、`Stage`、`Role` | 指定当前角色的工具和成果读写范围，重新建立阶段私有历史，沿用本次运行余额 |
| 组装本轮上下文 | `contribute`、`data`、`ContextAssembler.Contributor` | 重新采样环境和工具开关。贡献者按角色过滤自有材料。只有可信来源可写指令，外部正文作为数据处理 |
| 请求模型前 | `authorizingRequests`、请求预算估算器 | 对已选入的历史和新材料复核外发权限，再检查完整输入预算。拒绝或超限时本轮没有模型调用 |
| 请求决策 | `ModelClient`、`StreamingModelClient` | 适配器可读取[本轮额度](#53-模型适配器如何获知剩余额度)，返回一项完整的 `Decision`。预览增量不作为完成结果或下一阶段输入 |
| 派发工具 | `guard`、`Tool.authorize`、`Tool.Handler` | 整批通过结构与预算检查后逐项核对角色、可见性、参数和目标。授权前检查守卫，授权通过后再次检查。每项最多发起一次交互审批 |
| 合并工具结果 | `TurnRuntime.observed`、`ctx.on` | 已启动的处理器全部退出后，按请求顺序合并观察，再更新读取历史并通知订阅者 |
| 暂停或交付 | `Tool.Result.pause`、`Stage.acceptance` | 暂停时结束本次运行。完成时先核验引用，再验收和提交成果。只有最终成功才交付类型化结果和来源引用 |

### 7.1 哪些变化能影响同一批的后续调用

[ToolBatch](../src/main/java/online/putl/harness/core/ToolBatch.java) 先执行各组调用，[AgentLoop](../src/main/java/online/putl/harness/core/AgentLoop.java) 再合并整批结果。假设同一批含两项 `SERIAL` 调用 A、B，A 返回正文证据。即使并发度为 1，执行顺序仍然如下。

```text
授权并执行 A → 授权并执行 B → 合并 A、B 的观察 → 记录 A 的证据并通知订阅者 → 准备下一轮
```

- 若 A 的处理器已更新业务状态，B 派发前重新采样的视图或 `guard` 可以据此拒绝 B。已派发的并行调用仍须在实际访问时检查条件。
- 若规则依赖框架自动产生的 `TextEvidence` 或 `ResourceEvent`，订阅者要等到整批合并时才能收到通知。必须先看 A 的结果才能决定是否允许 B 时，将 A 声明为 `SINGLE`，让模型在下一轮决定是否调用 B。通过额度检查的批次若把可见的 `SINGLE` 工具与其他项放在一起，框架返回 `REJECTED`，不会自动拆批。
- 宿主显式调用 `ctx.publish(role, event)` 时同步通知。并行处理器只返回本项结果，不直接读写共享的 `WorkspaceContext`、读取历史或订阅者状态。参见[线程与合并顺序](design-0.3.1.md#43-哪些状态可以跨线程)。

### 7.2 通知失败与审批回执

**执行策略、业务通知和诊断需要分别处理。** 策略可以拒绝操作。`ctx.on(...)` 订阅的业务事件可能更新后续规则，监听器抛出运行时异常会使会话失效。`observe(...)` 接收的 [RunEvent](../src/main/java/online/putl/harness/observability/RunEvent.java) 只用于诊断，监听器抛出的运行时异常不能否决已经完成的操作。`Communication.progress` 承担实际输出，交付失败沿用[现有输出与取消语义](loop.md#进度与取消)。

同步审批可通过 `Communication.approve` 在授权期间请求。跨请求确认由宿主创建待办记录，工具用 `pause` 返回不透明引用。两者保留 `SINGLE` 模式。先检查 `status()`，仅在 `NEEDS_INPUT` 且存在 `pauseReference()` 时进入待确认流程。取消晚于创建提案时仍可能保留回执，用于核对已发生的操作。

确认时宿主按业务回执核对用户、操作、参数、目标及依赖版本，并在真实写入处原子检查。只有确定未生效的版本冲突才能报告 `conflict`。详见[0.3.1 的职责划分](design-0.3.1.md#2-框架与业务方的职责)。

## 8 接入与迁移

### 8.1 普通 Java 与 Spring 共用同一组定义

普通 Java 应用在一个工厂方法里选择模块和配置。Spring 应用可将这个工厂方法放入 `@Configuration`，通过 `@Bean` 参数接收已有服务。条件装配由应用明确决定。以下为适配示意，`DraftModules` 由应用提供。

```java
@Bean
Workspace writingWorkspace(DraftModules modules) {
    var builder = Workspace.builder()
            .install(modules.binding())
            .install(modules.policy())
            .install(modules.read());
    if (modules.searchEnabled()) builder.install(modules.search());
    return builder.install(modules.proposals()).build();
}

@Bean
Harness editor(ModelClient model, Workspace writingWorkspace, HarnessOptions options) {
    return Harness.builder().model(model).workspace(writingWorkspace).options(options).build();
}
```

**可选工具由注册它的模块管理开关。** `modules.policy()` 通过能力工厂为每个会话提供一份业务策略，读取、检索和提案模块在初始化器中声明对它的依赖。工厂从会话输入取得所需状态。应用集中维护跨工具的判断，各模块只操作自己实际注册的工具。

第 6.2 节假设每个会话都绑定稿件。允许无稿件对话时，`modules.binding()` 可以始终绑定应用的 `WritingSession`，由它通过 `Optional<DocumentReader>` 表示当前是否关联稿件。读取模块声明依赖 `WritingSession.class`，初始化时仅在取得读取能力后登记第 6.2 节的工具和检查。直接将可能缺失的 `DocumentReader.class` 列入 `requires` 会在初始化前使会话打开失败。

| 何时决定 | 示例 | 模块的行为 |
| --- | --- | --- |
| 装配定义时 | 部署关闭检索 | 不安装检索模块，其余模块不引用检索工具名 |
| 打开会话时 | 当前消息没有关联稿件，或没有提案服务 | 对应初始化器跳过工具及其专属视图规则。其余工具独立注册 |
| 每轮采样时 | 已读取稿件，或已经检索 | 已注册的工具按共享策略调用 `disable` 或 `target`，派发和外发分别复核 |

自定义 `Role.allowedTools` 可以包含未安装的工具。判断是否注册应以本次会话的实际声明为准。本版保留未知工具名报错的行为，无需新增工具查询接口。只有确认某个模块的敏感数据来源也随工具一起消失时，才可以一并跳过该来源的外发检查。

上述单例示例要求模型适配器和工作区声明可安全共享。应用可用 `@ConfigurationProperties` 绑定外部值，再构造 `HarnessOptions`。绑定时保留缺省字段，尤其要区分未设置和显式的 `maxConflictReplans=0`。下面展示项目取证的配置输入，属性前缀和 YAML 解析属于适配层。

```yaml
suiyi:
  harness:
    runtime:
      max-turns: 4
    tools:
      max-calls-per-turn: 3
      max-tool-calls: 4
      max-concurrency: 2
      failure-policy: STOP
```

可选的 Spring Boot Starter 留待独立验证。核心不会根据类路径中是否存在某个服务自动启用写入、网络访问或审批工具。

### 8.2 用 Chat Book 检验模块边界

下表基于 [Chat Book 的接入反馈](integration-feedback/chat-book-cloud.md) 和应用提交 [`053207c`](https://github.com/heysuiyi/chat-book-cloud/commit/053207c6bb8fabd5563660c0be80f699b1a0cb8d)。表中的迁移是消费端验证方案。

| 现有入口 | 迁移方式 | 必须保持的行为 |
| --- | --- | --- |
| [ChatAgent](https://github.com/heysuiyi/chat-book-cloud/blob/053207c6bb8fabd5563660c0be80f699b1a0cb8d/chat-book-cloud-agent/src/main/java/com/putl/agentservice/harness/ChatAgent.java) | 将两轮、零次冲突重决策、16,384 码元和 `STOP` 提取为配置 | `Exchange` 持有消息、渠道和进度状态，仍按消息创建。渠道窗口按实际选择复核 |
| [WritingWorkspace](https://github.com/heysuiyi/chat-book-cloud/blob/053207c6bb8fabd5563660c0be80f699b1a0cb8d/chat-book-cloud-agent/src/main/java/com/putl/agentservice/harness/WritingWorkspace.java) | 提取读稿、可选检索和审批提案模块，均保留 `SINGLE`。处理器直接更新本条消息的共享状态 | 读稿后禁用检索，检索后只允许续答，禁止再读稿或申请审批。未安装检索时也能独立运行 |
| [ProjectReadLoop](https://github.com/heysuiyi/chat-book-cloud/blob/053207c6bb8fabd5563660c0be80f699b1a0cb8d/chat-book-cloud-agent/src/main/java/com/putl/agentservice/harness/ProjectReadLoop.java) | 复用上一节的预算配置，用 `TurnBudget` 填写模型提示，读取工具仍显式声明 `PARALLEL` | 示例配置最多 4 轮、每轮 3 项、总计 4 项、并发度 2。结果按请求顺序交付，仍核对证据版本与区间 |
| [DraftReviewStages](https://github.com/heysuiyi/chat-book-cloud/blob/053207c6bb8fabd5563660c0be80f699b1a0cb8d/chat-book-cloud-agent/src/main/java/com/putl/agentservice/harness/DraftReviewStages.java) | 作者与评审继续使用 `Plan` 和 `Stage`，共享 2 轮预算。保留长稿交接的 `maxContextUnits=Integer.MAX_VALUE`，渠道另查窗口 | 贡献者只向评审提供获准的标题、摘要和正文。私有批注和缓存不进入评审请求，验收失败不交付成功结果 |

以取证为例，配置总计 4 项，实例调用 `maxToolCalls(2)` 收紧上限。首轮提示应同时显示「总共还可调用 2 次、本轮最多 2 次」。模型若仍提交 3 项，框架整批拒绝。迁移时删除适配器中根据固定常量和反馈条数计算余额的逻辑，保留对选中证据完整性的独立检查。

### 8.3 迁移已有工作区

现有 `Harness.Builder.workspace(existing)` 仍可直接使用，连续设置继续替换前值。需要复用其中一部分声明时，按 [Workspace](../src/main/java/online/putl/harness/Workspace.java) 的三个入口提取模块。

| 原有入口 | 提取方式 | 保留的时点 |
| --- | --- | --- |
| `tools()` | 将可复用的静态工具交给 `builder.tool(...)` | 构建 `Harness` 时与通用工具合并 |
| `providers()` | 将名称和工厂交给 `builder.provider(...)` | 每次打开句柄时按验证过的范围创建提供者 |
| `prepare(ctx)` | 用能力和通信工厂绑定会话输入，把依赖能力的工具、规则及订阅放入具名初始化器 | 注册时绑定，依赖全部满足后初始化 |

不要把整个旧工作区包装为 `resource("legacy", existing::prepare)`。这样会遗漏静态工具与提供者，且初始化阶段已不能调用 `ctx.resource(...)` 注册能力或追加初始化器。本版采用显式提取，暂不增加 `include(Workspace)`。无法拆分的工作区可以继续使用原入口。

### 8.4 实施顺序和兼容性

1. **用旧入口固定基线。** 记录纯问答、读稿后暂停、并行取证、两阶段评审的状态、调用次数、可见工具和交付结果。
2. **合并配置解析。** 先让已有 Builder 方法走统一解析路径，再接入分组配置和只读额度。保留 `Harness.Builder` 的公开方法、嵌套类型和直接构造入口，验证普通与流式模型接口仍可用原有 lambda 实现。
3. **引入模块安装。** 新增配置与模块类型，不移动现有类，不改变 `Workspace` 的函数式接口。复用已有注册、依赖检查与清理逻辑。
4. **迁移独立消费端。** 用 [Inspection](../examples/inspection/) 和 [工作区示例](../examples/workspace/) 验证非写作场景。先用 0.3.1 编译的消费端加载新 JAR，再用新版本重新编译并比较行为。最后按上表核对 Chat Book。

## 9 验收标准

各项对应的测试和验证范围见[实现与验收](progress-0.4.0.md)。优先使用可控的模型替身、可切换授权、调用计数和并发屏障。附录只覆盖现有接口能表达的部分。

| 编号 | 验证操作 | 预期结果 |
| --- | --- | --- |
| 01 | 仅提供模型，分别用旧入口和空配置运行 | 纯问答一次决策完成，未产生额外工具、模型调用或工作线程 |
| 02 | 交换 `options(app)` 和 `maxTurns(4)` 的顺序，分别省略和显式填写总调用数 | 两种顺序等价，结果符合第 5 节的推导表 |
| 03 | 设置零次冲突重决策、零并发、负轮次和无效模型窗口 | 第一项合法，其余逐一报错，均在派发前发现 |
| 04 | 从同一个构建器创建两个不同预算的实例，并发执行多次 | 第一个实例的配置不变，运行之间不共享剩余额度 |
| 05 | 比较直接安装、嵌套安装和互换能力声明顺序 | 可见工具和结果相同。初始化器仍按展开顺序执行 |
| 06 | 静态工具重名、跨模块动态工具重名、提供者重名、递归安装同一实例 | 在第 6 节对应时点报告冲突，模型和工具执行数均为 0 |
| 07 | 缺少依赖或重复绑定同一能力类型 | 会话打开失败，未执行初始化器，已托管资源逆序释放 |
| 08 | 第二个初始化器失败，同时有一个自有资源关闭失败 | 保留首个失败及清理异常，其他自有资源继续释放，宿主共享服务不关闭 |
| 09 | 同一定义打开两个会话，一个允许提案，一个只读 | 只有授权会话取得审批引用，消息、目标、历史和进度不串用 |
| 10 | 对 `guard` 和 `authorizingRequests` 分别注册拒绝和允许条件，再颠倒顺序 | 拒绝始终生效。守卫拒绝使处理器执行数为 0，外发拒绝使本轮模型调用数为 0 |
| 11 | 让 `guard` 和 `Tool.authorize` 分别返回 `false`，再让守卫、授权、处理器分别抛出 `IllegalStateException`，切换两种失败策略 | 返回 `false` 均产生 `DENIED` 观察。守卫异常使运行失败且该项无观察。授权或处理器异常产生 `FAILED`，`CONTINUE` 有额度可续答，`STOP` 停止新派发并等待已启动项退出 |
| 12 | 用 `TOOLS` 和 `LIFECYCLE` 分别运行同一个两阶段任务，再分别让诊断和业务监听器抛出运行时异常 | 只有 `TOOLS` 交付逐项结果。两级别下阶段余额、模型调用数、轨迹、用量及结果相同。诊断失败不改结果，业务通知失败使会话失效 |
| 13 | 先读稿再申请审批，等待期间更新稿件或撤权。另测创建提案后立即取消 | 两次模型调用后暂停。确认时拒绝失效提案，旧版本写入次数为 0。取消时即使有回执也不进入待确认流程 |
| 14 | 用取证配置读取三个区间，控制完成顺序，再提交一个超额批次 | 并发峰值不超过 2，观察保持请求顺序，超额批次整体不派发 |
| 15 | 作者发布候选，另在模块缓存中保存私有批注。评审拒绝候选 | 检查完整评审请求，成果快照、贡献数据和事实均不含私有批注。拒绝时无成功结果，模型轮次跨阶段共享 |
| 16 | 运行旧二进制、重新编译独立示例，包含普通与流式 lambda 及直接构造 `ModelRequest`，检查核心 JAR 依赖 | 旧入口、请求格式和公开签名兼容，核心只依赖 `java.base`，无 Spring 或业务 SDK 依赖 |
| 17 | 多次调用 `options` 和同一个分组方法，分别传入空配置、显式 `CONTINUE` 和实例层 `STOP`，对调层间调用顺序 | 未提及的字段保留，同层取最后显式值，实例优先。`resolvedOptions()` 与实际派发和失败处理一致 |
| 18 | 分别用只读和共创组合运行第 6.2 节示例。测试初始无权、读后撤销读取权、仅撤销外发权、改选稿件和原版本失效 | 初始无权时读取工具不可见，强行调用也不执行。其余场景中首次读取成功，第二轮发送前返回 `DENIED`，模型累计仅调用一次 |
| 19 | 自定义角色允许检索，分别关闭检索、打开未关联稿件的会话、缺少提案服务，再故意拼错工具名 | 缺少可选能力时其余工具仍可用，已检索时只能续答。拼错名称的 `disable` 或 `target` 使首次视图组装失败，模型不执行 |
| 20 | 在工具模块前后分别声明通信工厂，再改为在工具取得审批方法引用后才绑定渠道。另测两个通信工厂 | 工厂前后两种顺序均只审批一次。晚绑定时已捕获的默认通道拒绝，实际审批数为 0。两个工厂在会话注册时即冲突 |
| 21 | 重复安装只含同名初始化器和相同事件订阅的模块，再分别测试位置、事实、指令、目标和数据源重名 | 重复安装会重复初始化和通知。位置以后者为准，事实、指令、目标允许同键同值，异值失败。数据源即便同文也拒绝重名 |
| 22 | 同批两项 `SERIAL`，A 返回证据，订阅者收到证据后禁用 B。再将 A 改为 `SINGLE`，分别同批和分轮请求 | 串行同批先执行 A、B，再收到读取事件。独占工具混入额度内批次时整批 `REJECTED`。分轮时第二轮 B 不可见，强行请求也不执行 |
| 23 | 取证配置每轮 3 项、总计 4 项，实例收紧总计至 2。普通和流式适配器分别尝试一次提交 3 项 | 估算器和模型适配器取得相同快照，首轮提示总计和本轮均剩 2 项，超额返回 `TOOL_LIMIT`，工具授权和执行次数均为 0 |
| 24 | 按第 5.3 节的两阶段示例记录每轮额度，另测历史因预算省略及同会话再次运行 | 各轮额度符合表格。评审初始历史为空且只剩 1 次调用，历史省略不恢复额度，余额为 0 仍可完成。下一次运行额度重置 |
| 25 | 提取一个同时包含静态工具、提供者和会话能力的旧工作区，比较迁移前后两次打开会话的行为 | 静态工具与提供者均保留，同一句柄共享提供者，各会话绑定独立，依赖检查、清理顺序和原入口一致 |

装配与会话用例可从 [HarnessTest](../src/test/java/online/putl/harness/HarnessTest.java)、[WorkspaceHandleTest](../src/test/java/online/putl/harness/WorkspaceHandleTest.java) 和 [WorkspaceCoordinationTest](../src/test/java/online/putl/harness/WorkspaceCoordinationTest.java) 扩展。额度、失败与事件顺序可从 [HarnessRequestBudgetTest](../src/test/java/online/putl/harness/HarnessRequestBudgetTest.java)、[BatchDecisionTest](../src/test/java/online/putl/harness/BatchDecisionTest.java)、[BatchCancellationTest](../src/test/java/online/putl/harness/BatchCancellationTest.java) 和 [ToolSchedulingTest](../src/test/java/online/putl/harness/ToolSchedulingTest.java) 扩展。

## 附录 在 0.3.1 上验证组合

这个示例用本地模型替身和两份不同的稿件输入验证组合规则。`WorkspaceModule`、`RunOptions` 和 `ToolFailurePolicy` 均在示例内定义，`assemble` 用循环代替 0.4.0 的 `install`。模拟审批只返回固定引用，不保存待办，也不写入稿件。

**验证范围。** 两份内存快照都允许读取和发送标题，权限在运行期间固定。此例只验证组合与基础失败行为。接入真实稿件时，请采用[第 6.2 节的三项检查](#62-模块之间通过能力协作)。动态撤权、额度快照和模块安装冲突需按第 9 节单独验收。

在 0.3.1 仓库根目录将下方代码保存为 `WorkspaceComposition.java`，使用 JDK 17 或更高版本执行以下命令。预期输出 8 行 `PASS`。

```sh
mvn package
java --class-path target/suiyi-harness-0.3.1.jar WorkspaceComposition.java
```

<details>
<summary>展开完整的 WorkspaceComposition.java</summary>

```java
import java.util.Map;
import java.util.Objects;
import online.putl.harness.Harness;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.client.ModelClient;
import online.putl.harness.core.RunResult;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

public class WorkspaceComposition {
    // 这些类型都在示例中定义，底层只调用 0.3.1 公共 API。
    @FunctionalInterface
    interface WorkspaceModule {
        void configure(Workspace.Builder workspace);
    }

    enum ToolFailurePolicy { CONTINUE, STOP }

    record RunOptions(int maxTurns, ToolFailurePolicy onFailure) {
        RunOptions {
            if (maxTurns < 1) throw new IllegalArgumentException("maxTurns");
            Objects.requireNonNull(onFailure);
        }
    }

    // 组合入口。安装模块时不接触用户、稿件和审批状态。
    static Harness assemble(ModelClient model, RunOptions options, WorkspaceModule... modules) {
        var workspace = Workspace.builder();
        for (var module : modules) module.configure(workspace);
        var harness = Harness.builder().model(model).workspace(workspace.build())
                .maxTurns(options.maxTurns());
        if (options.onFailure() == ToolFailurePolicy.STOP) harness.stopOnToolFailure();
        return harness.build();
    }

    // 下方为应用层。用内存快照模拟已核验的会话输入。
    record Draft(String title, boolean canPropose) {}

    static final WorkspaceModule DRAFT = w -> w.resource(Draft.class, ctx -> ctx.input(Draft.class));

    static final WorkspaceModule READ = w -> w.resource("read", ctx -> {
        var draft = ctx.get(Draft.class);
        ctx.tool(new Tool(new Tool.Spec("read_title", "读取标题", Map.of()),
                call -> true, call -> draft.title()));
    }, Draft.class);

    static final WorkspaceModule PROPOSE = w -> w.resource("propose", ctx -> {
        var draft = ctx.get(Draft.class);
        if (!draft.canPropose()) return;
        ctx.tool(Tool.responding(new Tool.Spec("propose_edit", "提交改稿提议", Map.of()),
                call -> draft.canPropose(),
                (call, progress) -> Tool.Result.pause("demo-reference")));
    }, Draft.class);

    // 本地模型替身。第一轮读取标题，第二轮根据可见工具决定是否申请审批。
    static final ModelClient MODEL = request -> {
        if (request.turn() == 1)
            return new Decision.Use(new Tool.Call("1", "read_title", Map.of()));
        var observation = request.observations().get(0);
        if (observation.status() != Observation.Status.SUCCESS)
            return new Decision.Finish(observation.status().name());
        if (request.tools().stream().anyMatch(t -> t.name().equals("propose_edit")))
            return new Decision.Use(new Tool.Call("2", "propose_edit", Map.of()));
        return new Decision.Finish(observation.text());
    };

    static RunResult run(Harness harness, Draft draft) {
        try (var session = harness.open(draft)) {
            return session.run("读标题，有权限且工具可用时提议改稿");
        }
    }

    static void check(String label, boolean ok) {
        if (!ok) throw new AssertionError(label);
        System.out.println("PASS  " + label);
    }

    static void expectFailure(String label, String reason, Runnable opening) {
        try {
            opening.run();
            throw new AssertionError(label);
        } catch (IllegalStateException ex) {
            check(label, ex.getMessage().contains(reason));
        }
    }

    public static void main(String[] args) {
        var options = new RunOptions(2, ToolFailurePolicy.STOP);
        var first = new Draft("甲", true);
        var second = new Draft("乙", false);
        var reader = assemble(MODEL, options, DRAFT, READ);
        var editor = assemble(MODEL, options, READ, PROPOSE, DRAFT);
        var answer = run(reader, first);
        check("只读组合不提供审批", answer.status() == RunResult.Status.COMPLETED
                && answer.message().equals("甲"));
        var pending = run(editor, first);
        check("调换声明顺序并增加审批模块", pending.status() == RunResult.Status.NEEDS_INPUT
                && pending.pauseReference().orElseThrow().equals("demo-reference"));
        var other = run(editor, second);
        check("复用定义时会话相互隔离", other.status() == RunResult.Status.COMPLETED
                && other.message().equals("乙"));

        expectFailure("缺少会话能力", "requires", () -> run(assemble(MODEL, options, READ), first));
        expectFailure("动态工具重名", "Duplicate tool", () ->
                run(assemble(MODEL, options, DRAFT, READ, READ), first));

        WorkspaceModule deny = w -> w.resource("deny", ctx -> ctx.guard(call -> false));
        WorkspaceModule allow = w -> w.resource("allow", ctx -> ctx.guard(call -> true));
        check("后加的允许规则不能覆盖拒绝", run(assemble(MODEL, options,
                DRAFT, READ, deny, allow), first).message().equals("DENIED"));

        WorkspaceModule failingRead = w -> w.tool(new Tool(
                new Tool.Spec("read_title", "模拟读取失败", Map.of()),
                call -> true, call -> { throw new IllegalStateException("test"); }));
        check("STOP 终止运行", run(assemble(MODEL, options, failingRead), first).status()
                == RunResult.Status.RUNTIME_FAILED);
        var tolerant = new RunOptions(2, ToolFailurePolicy.CONTINUE);
        check("CONTINUE 将失败交给下一轮", run(assemble(MODEL, tolerant, failingRead), first)
                .message().equals("FAILED"));
    }
}
```

</details>
