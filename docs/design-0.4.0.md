# suiyi-harness 0.4.0 顶层设计 · 强类型配置与可组合模块

**设计提案，尚未发布。** 基线为 [0.3.1 正式版](release-0.3.1.md)（[`f845bfe`](https://github.com/heysuiyi/suiyi-harness/commit/f845bfe4f3c9588154214378fb42ed6d34fb604b)）。目标环境为 Java 17+，核心继续只依赖 `java.base`。`HarnessOptions`、`WorkspaceModule` 和 `install` 等新 API 用于讨论实现契约。[附录](#附录-在-031-上验证组合)可以直接用 0.3.1 运行。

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

以下为 **0.4.0 提案**。`binding` 负责从本次会话输入取得已核验的稿件访问能力，`read` 声明读取工具，`propose` 声明提案工具。三个模块均由应用提供。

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
| 同一份强类型配置可复用，默认值和覆盖顺序可推导 | `Harness.Builder` 的旧方法、`ToolRun.Limits` 和现有预算检查 |
| 工作区可以显式安装、嵌套组合模块 | `Workspace.Builder`、`Workspace.Resource`、`WorkspaceContext` |
| 明确每类扩展点的所有权、执行顺序、冲突和失败语义 | [工作区与会话](workspace.md)、[模型与执行循环](loop.md) |

这里借鉴 Spring 的三种做法。应用在一个入口显式组装依赖，相关参数绑定为一组有类型的配置，每个对象都有明确的作用域。一个逻辑模块只要能独立装配、替换和测试，就可以先留在同一个 JAR 中。有独立外部依赖或发布周期的适配器再单独拆包。

持久任务恢复、长期记忆、多 Agent 并行协作留给后续设计。0.4.0 不引入依赖注入容器或类路径扫描。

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
    B --> H["Harness"]
    H --> S["Session"]
    S --> R["HarnessRuntime · Plan / Stage / Role"]
    R --> L["AgentLoop"]
    L --> M["ModelClient"]
    L --> T["TurnRuntime"]
    T --> C["当前轮次的上下文、资源与工具"]
    L --> O["RunEvent"]
```

上图展示装配和调用关系。`ModelClient` 由宿主提供，`TurnRuntime` 由工作区侧实现。[AgentLoop](../src/main/java/online/putl/harness/core/AgentLoop.java) 只通过这两个接口请求决策和执行本轮操作。运行时无需知道模块的安装过程。

| 领域 | 稳定职责 | 入口或实现位置 |
| --- | --- | --- |
| 装配与配置 | 选择实现、合并配置、构建可复用定义 | `Harness`、`Workspace`。拟新增 `config` 和 `module` 包 |
| 模型 | 在一次请求中返回一个决策，适配渠道和流式协议 | [client](../src/main/java/online/putl/harness/client/) |
| 工作区与资源 | 绑定访问范围，定位对象、版本和选区 | `WorkspaceContext`、[resource](../src/main/java/online/putl/harness/resource/) |
| 上下文 | 按角色选择材料，区分可信指令与外部数据 | [ContextAssembler](../src/main/java/online/putl/harness/ContextAssembler.java)、`WorkspaceView` |
| 工具 | 描述可执行动作，检查参数、授权并执行 | [runtime.tool](../src/main/java/online/putl/harness/runtime/tool/)、`ToolScheduler` |
| 执行 | 组织阶段、推进决策、管理共享额度、交付成果 | [HarnessRuntime](../src/main/java/online/putl/harness/HarnessRuntime.java)、[core](../src/main/java/online/putl/harness/core/) |
| 策略 | 在发送、调用、验收等具体位置作出业务判断 | `authorizingRequests`、`guard`、`Stage.acceptance` |
| 诊断 | 向宿主报告耗时、派发结果和输入选择 | [observability](../src/main/java/online/putl/harness/observability/) |

**依赖方向。** 业务模块依赖公开声明接口。配置对象只存放值。运行时接受解析后的值和已选定的行为。Spring、模型 SDK、数据库驱动和业务 DTO 留在接入方或可选适配层。保留现有公开类型的包路径，避免为了统一目录破坏消费端的导入和二进制链接。

## 3 定义与运行状态

借鉴 Spring 对定义和实例的区分，先确定一个对象由谁创建、被谁共享、何时释放。`Run` 和 `Turn` 在本文表示执行范围，`TaskRequest` 描述一次提交。这里不要求新增同名持久化实体。

| 范围 | 可以保存什么 | 何时失效 |
| --- | --- | --- |
| `Harness` 与 `Workspace` 定义 | 已解析配置、工厂、工具声明、计划、可复用的适配器 | 应用替换定义时。实例能否共享还取决于传入对象是否线程安全 |
| `WorkspaceHandle` | 一个已验证的访问范围及该范围内共享的提供者 | 会话和资源访问全部结束后由宿主关闭 |
| `Session` | 本次输入、能力绑定、通信、订阅、按角色隔离的读取历史 | 会话关闭时。一次只运行一个任务 |
| 一次 `run` | 轮次、工具和冲突额度，阶段间显式发布的成果 | 本次运行结束时。下一次运行重新分配 |
| `Stage` | 当前角色、验收条件、工具观察、调用 ID 和来源代号 | 阶段结束时。下一阶段只能读取获准交接的成果 |
| `Turn` | 本轮可见的指令、材料、操作目标和工具集合 | 下一次决策重新组装 |
| `Invocation` | 本次调用的参数、执行许可、进度和私有回执 | 调用结束后只交付协议允许的结果 |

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

0.4.0 提议增加一个工具失败策略枚举，保留现有运行状态。`Observation.Status` 描述一次工具反馈，`RunResult.Status` 描述运行结果。一次工具失败后，模型仍可能在剩余额度内完成任务。

```java
public enum ToolFailurePolicy {
    CONTINUE,
    STOP
}
```

- `CONTINUE` 维持默认行为。工具授权或处理器抛出可处理的异常时，下一轮可以收到脱敏后的 `FAILED` 观察。
- `STOP` 对应 `stopOnToolFailure()`。发现上述失败后停止新派发，等待已启动的调用退出，按现有失败规则交付结果。
- 正常拒绝、参数无效、显式冲突、取消和输出失败各自保留原语义。两种策略都不会直接重放写入。外部操作结果未知时由宿主查业务回执。

保留 `NEEDS_INPUT` 的两种用法。普通澄清由 `Decision.Ask` 发起，跨请求确认由 `Tool.Result.pause(reference)` 交还宿主引用。用户补充信息不构成批准。新增枚举成员或密封分支时，需检查消费端的穷举 `switch`、序列化和降级行为。

## 5 强类型配置

### 5.1 分组与默认值

提案将 `HarnessOptions` 和分组配置放入 `online.putl.harness.config`。`HarnessOptions` 是可复用的不可变配置，应用可以只指定关心的字段。`Harness.Builder.build()` 负责将各层显式值解析成一份完整配置，运行时只读取这份快照。已有方法继续可用，并与新入口共用校验和默认值。

| 配置组 | 字段 | 默认值 | 与 0.3.1 的对应关系 |
| --- | --- | --- | --- |
| `RuntimeOptions` | `maxTurns` | 16 | 同名方法。所有阶段共享，批量调用只耗一轮决策 |
| `RuntimeOptions` | `maxConflictReplans` | 1 | 同名方法。每个含显式冲突的批次消耗一次机会，允许设为 0 |
| `ToolOptions` | `maxCallsPerTurn` | 1 | 同名方法。单轮最多提出的调用数 |
| `ToolOptions` | `maxToolCalls` | 跟随最终的 `maxTurns` | 同名方法。所有阶段按调用项共享总额度 |
| `ToolOptions` | `maxConcurrency` | 1 | 同名方法。只约束本次运行中声明为 `PARALLEL` 的工具 |
| `ToolOptions` | `failurePolicy` | `CONTINUE` | `stopOnToolFailure()` 等价于显式选择 `STOP` |
| `ContextOptions` | `maxContextUnits` | 65,536 | `contextBudget(int)`。按 UTF-16 码元计算选入材料的长度 |
| `ObservationOptions` | `traceLevel` | `TOOLS` | 拟增加诊断事件过滤。未安装监听器时仍不发送事件 |

`traceLevel` 使用拟新增的 `TraceLevel` 枚举，只影响诊断订阅。`LIFECYCLE` 发送 `Started`、`Finished`，`TOOLS` 还发送 `ToolFinished`，与当前注册 `observe(...)` 时的事件范围一致。事件仍按阶段内的循环分别产生。级别不改变 `RunResult.trace()`、模型用量、工具观察或阶段剩余额度。任何级别都不能向诊断事件加入正文、私有参数或审批引用。

模型适配器、监听器和授权函数由代码装配。以下两个现有入口也需要应用提供额外的业务判断。

- `requestBudget(window, reservedOutput, estimate)` 由渠道提供估算器。窗口必须为正，输出预留在 0 与窗口大小之间，三者使用同一单位。工作区的 [ContextAssembler](../src/main/java/online/putl/harness/ContextAssembler.java) 按码元选材，渠道在外发前检查包含模板、历史、工具说明与协议编码的完整请求。
- `stopOnRepetition(sameResults, names)` 需要宿主明确指定结果可重复比较的确定性读取工具，阈值至少为 2。安装读取模块时不自动为其启用重复检测。

### 5.2 覆盖顺序与校验

1. **保留未设置状态。** 分组配置保留每个字段是否显式给出。实现可以使用 `OptionalInt` 等类型。构造应用配置时不提前填入推导值。
2. **按字段合并。** 框架默认值、`options(...)` 传入的应用配置、`Harness.Builder` 直接指定的实例值依次生效。高层只覆盖给出的字段。同一层重复设置同一字段时，最后一次显式赋值生效。
3. **推导依赖项。** 先确定 `maxTurns`。仅当所有层都没有指定 `maxToolCalls` 时，才用最终轮次补齐总调用数。
4. **验证并固定。** 非法单值在接收时拒绝，组合约束在构建时检查。错误指出字段路径和约束。构建完成后改动原构建器不影响已建实例。

以下提案片段说明了为什么要推迟默认值计算。两种调用顺序得到相同结果。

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
| 默认配置 | `maxConflictReplans(0)` | 首次明确冲突后返回 `CONFLICT`，不追加模型决策 |
| 默认配置 | `maxToolCalls(0)` | 拒绝显式零值。轮次、调用次数、并发度、上下文长度均须为正 |

外部配置只能调节应用允许的运行参数。租户硬性限额由宿主校验或收紧，用户身份、凭据、资源授权和审批结果不能经由配置覆盖。工具仍按自身的 `SINGLE`、`SERIAL` 或 `PARALLEL` 声明调度。提高并发度不会让审批工具并行执行。

## 6 模块装配

### 6.1 最小模块接口

提案增加 `online.putl.harness.module.WorkspaceModule` 和 `Workspace.Builder.install(WorkspaceModule)`。模块只接收工作区构建器，模型、执行计划、全局预算和诊断监听器由应用装配入口选择。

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

`install(writing(read, propose))` 与 `install(read).install(propose)` 应有相同效果。每次安装都会展开声明，框架不按 Java 类名去重。同一模块实例在自身展开期间再次安装，视为循环安装，立即报告错误。装配失败后调用方丢弃该构建器，避免使用部分注册的定义。

### 6.2 模块之间通过能力协作

已有的 `resource(Class<T>, factory)` 为会话绑定一种能力。`resource(name, initializer, requiredTypes...)` 注册依赖这些能力的初始化器。以下提案示例展示读取模块如何使用一个由应用实现的接口。

```java
interface DocumentReader {
    boolean canRead();
    String readAuthorizedTitle();
}

WorkspaceModule binding = w -> w.resource(
        DocumentReader.class, ctx -> ctx.input(DocumentReader.class));

WorkspaceModule read = w -> w.resource("title-reader", ctx -> {
    var documents = ctx.get(DocumentReader.class);
    var spec = new Tool.Spec("read_title", "读取已选文档的标题", Map.of());
    ctx.tool(new Tool(spec, call -> documents.canRead(),
            call -> documents.readAuthorizedTitle()));
}, DocumentReader.class);
```

`read` 只依赖 `DocumentReader`。应用可以绑定文章服务，也可以在测试中绑定内存实现。读取方法仍需在实际访问时复核身份和目标。`Workspace.Resource` 表示会话初始化声明，`resource.Resource` 表示业务资源，两者的生命周期和标识不同。

**顺序保证有明确范围。** 先注册能力，再统一检查所有初始化器的 `requires`，最后按声明顺序初始化。因此 `read` 和 `binding` 互换顺序也能工作。能力工厂本身在注册时执行，若直接调用 `ctx.get(...)` 查找后注册的类型，仍会依赖顺序。工厂应使用会话输入或构造器传入的服务，把跨能力读取放到初始化器中。本版不自动推断任意工厂间的依赖图。

### 6.3 每个阶段可以做什么

| 时点 | 允许的操作 | 最早可发现的问题 |
| --- | --- | --- |
| `install` 与静态声明 | 注册提供者工厂、通用工具、能力工厂、初始化器 | 同一构建器内提供者或静态工具重名，循环安装 |
| `Harness.Builder.build()` | 合并静态工具，解析配置，选择模型和计划 | 缺少模型、通用工具与工作区工具重名、组合配置无效 |
| `openWorkspace` | 用已验证的范围创建各个提供者 | 无效范围、提供者工厂失败 |
| 会话注册 | 绑定输入与能力，收集会话初始化器 | 输入类型错误、相同能力重复绑定 |
| 依赖检查与初始化 | 校验所有必需类型，注册动态工具、规则和监听器 | 依赖缺失、动态工具重名、通信通道冲突 |
| 就绪与运行 | 读取当前状态、生成本轮视图、授权与执行 | 目标变化、撤权、预算不足、验收失败 |
| 关闭或打开失败 | 按所有权清理已登记资源 | 释放失败保留原始异常和清理异常 |

复用 [WorkspaceContext](../src/main/java/online/putl/harness/WorkspaceContext.java) 的注册与就绪状态。缺少 `DocumentReader` 时，错误至少指出 `title-reader` 和所缺类型，所有会话初始化器均未执行。此前已运行的能力工厂可能已经分配资源，因此需要在创建时调用 `ctx.own(...)`。提供者自有资源使用 `WorkspaceBinding.own(...)`。关闭时按各自登记的逆序释放，宿主共享的服务仍由宿主关闭。

### 6.4 不同声明采用不同的合并规则

| 声明 | 合并规则 |
| --- | --- |
| 顶层 `model`、`runtime`、`workspace`、`observe` | 各保留一个有效值。保留原构建器重复设置时的替换行为。多个诊断接收方可由宿主组成一个监听器 |
| 工具与提供者 | 各自在自己的命名空间内按名称唯一。重复注册报错，禁止静默替换 |
| 能力、通信通道 | 每个会话按类型绑定一份能力，最多绑定一个通信通道 |
| 上下文贡献者、业务事件订阅 | 按注册顺序收集。数据按角色和预算选入，同类业务事件按订阅顺序通知 |
| 权限与外发检查 | `guard`、`authorizingRequests` 各自按逻辑与组合。后注册的允许条件无法撤销之前的拒绝 |
| 工具可见性和目标 | 角色给出可用范围，视图可继续禁用。对同一工具声明不同目标时拒绝该视图 |

**安装模块只声明能力。** 宿主按身份决定当前能做什么。模块在 `configure` 阶段不得读取当前用户、访问模型或执行写入。上述约束适用于受信任的应用代码，模块接口本身不提供第三方代码沙箱。

## 7 一次请求经过的扩展点

以「读稿后提交改稿提案」为例。应用给出判断的依据，框架保证在正确的时点执行判断。

| 时点 | 已有扩展点 | 契约与失败处理 |
| --- | --- | --- |
| 打开会话 | `Workspace.prepare`、`Workspace.Resource` | 完成绑定和依赖校验。打开失败时清理自有资源，不请求模型 |
| 进入阶段 | `HarnessRuntime.Plan`、`Stage`、`Role` | 指定当前角色的工具和成果读写范围。阶段之间只交接显式发布的成果 |
| 组装本轮上下文 | `contribute`、`data`、`ContextAssembler.Contributor` | 重新采样环境和工具开关。只有可信来源可写指令，外部正文作为数据处理 |
| 请求模型前 | `authorizingRequests`、`requestBudget` | 对已选入的历史和新材料复核外发权限，再检查完整输入预算。拒绝或超限时本轮没有模型调用 |
| 请求决策 | `ModelClient`、`StreamingModelClient` | 返回一项完整的 `Decision`。预览增量不作为完成结果或下一阶段输入 |
| 派发工具 | `guard`、`Tool.authorize`、`Tool.Handler` | 检查当前角色、可见性、目标和参数。授权前后重新判断守卫，交互审批只发起一次 |
| 暂停或交付 | `Tool.Result.pause`、`Stage.acceptance` | 暂停时结束本次运行。完成时先核验引用，再验收和提交成果。只有最终成功才交付类型化结果和引用 |

**执行策略、业务通知和诊断需要分别处理。** 策略可以拒绝操作。`ctx.on(...)` 订阅的业务事件可能更新后续规则，监听器抛出运行时异常会使会话失效。`observe(...)` 接收的 [RunEvent](../src/main/java/online/putl/harness/observability/RunEvent.java) 只用于诊断，监听器抛出的运行时异常不能否决已经完成的操作。`Communication.progress` 承担实际输出，交付失败沿用[现有输出与取消语义](loop.md#进度与取消)。

同步审批可通过 `Communication.approve` 在授权期间请求。跨请求确认由宿主创建待办记录，工具用 `pause` 返回不透明引用。两者保留 `SINGLE` 模式。确认时宿主按业务回执核对用户、操作、参数、目标及依赖版本，并在真实写入处原子检查。只有确定未生效的版本冲突才能报告 `conflict`。详见[0.3.1 的职责划分](design-0.3.1.md#2-框架与业务方的职责)。

## 8 接入与迁移

### 8.1 普通 Java 与 Spring 共用同一组定义

普通 Java 应用在一个工厂方法里选择模块和配置。Spring 应用可将这个工厂方法放入 `@Configuration`，通过 `@Bean` 参数接收已有服务。条件装配由应用明确决定。以下为适配示意，`DraftModules` 由应用提供。

```java
@Bean
Workspace writingWorkspace(DraftModules modules) {
    var builder = Workspace.builder()
            .install(modules.binding())
            .install(modules.read());
    if (modules.searchEnabled()) builder.install(modules.search());
    return builder.install(modules.proposals())
            .install(modules.accessRules())
            .build();
}

@Bean
Harness editor(ModelClient model, Workspace writingWorkspace, HarnessOptions options) {
    return Harness.builder().model(model).workspace(writingWorkspace).options(options).build();
}
```

上述单例示例要求模型适配器和工作区声明可安全共享。应用可用 `@ConfigurationProperties` 绑定外部值，再构造 `HarnessOptions`。下面展示项目取证的配置输入，属性前缀和 YAML 解析属于适配层。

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
| [WritingWorkspace](https://github.com/heysuiyi/chat-book-cloud/blob/053207c6bb8fabd5563660c0be80f699b1a0cb8d/chat-book-cloud-agent/src/main/java/com/putl/agentservice/harness/WritingWorkspace.java) | 提取读稿、可选检索和审批提案模块，共用本次消息的状态 | 读稿后禁用检索，检索后只允许续答，禁止再读稿或申请审批。未安装检索时也能独立运行 |
| [ProjectReadLoop](https://github.com/heysuiyi/chat-book-cloud/blob/053207c6bb8fabd5563660c0be80f699b1a0cb8d/chat-book-cloud-agent/src/main/java/com/putl/agentservice/harness/ProjectReadLoop.java) | 复用上一节的预算配置，读取工具仍显式声明 `PARALLEL` | 最多 4 轮、每轮 3 项、总计 4 项、并发度 2。结果按请求顺序交付，仍核对证据版本与区间 |
| [DraftReviewStages](https://github.com/heysuiyi/chat-book-cloud/blob/053207c6bb8fabd5563660c0be80f699b1a0cb8d/chat-book-cloud-agent/src/main/java/com/putl/agentservice/harness/DraftReviewStages.java) | 作者与评审继续使用 `Plan` 和 `Stage`，通过配置声明共享预算 | 评审只能读获准交接的字段，验收失败不交付成功结果 |

拆分共创模块时，跨工具规则由应用统一维护。可选工具未注册时，规则也要跳过对该工具的 `disable` 和 `target` 调用。工具隐藏仅影响调用，先前读到的材料能否继续外发仍由 `authorizingRequests` 检查。

### 8.3 实施顺序和兼容性

1. **用旧入口固定基线。** 记录纯问答、读稿后暂停、并行取证、两阶段评审的状态、调用次数、可见工具和交付结果。
2. **合并配置解析。** 先让已有 Builder 方法走统一解析路径，再接入分组配置。保留 `Harness.Builder` 的公开方法、嵌套类型和直接构造入口。
3. **引入模块安装。** 新增配置与模块类型，不移动现有类，不改变 `Workspace` 的函数式接口。复用已有注册、依赖检查与清理逻辑。
4. **迁移独立消费端。** 用 [Inspection](../examples/inspection/) 和 [工作区示例](../examples/workspace/) 验证非写作场景。先用 0.3.1 编译的消费端加载新 JAR，再用新版本重新编译并比较行为。最后按上表核对 Chat Book。

## 9 验收标准

这些是 0.4.0 的目标，实施后另行记录结果。优先使用可控的模型替身、可切换授权、调用计数和并发屏障。附录只覆盖现有接口能表达的部分。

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
| 10 | 先拒绝后允许，再颠倒顺序，分别测试工具和外发权限 | 拒绝始终生效。禁止外发的历史不进入下一次模型调用 |
| 11 | 对相同处理器异常切换 `CONTINUE` 和 `STOP`，再测试普通拒绝 | 前者可续答，后者终止新派发。正常拒绝仍产生 `DENIED` 观察 |
| 12 | 切换诊断级别，再令诊断监听器和业务事件监听器分别抛出异常 | 诊断级别只改变事件范围，诊断失败不改结果，业务事件失败使会话失效 |
| 13 | 先读稿再申请审批，等待期间更新稿件或撤权 | 两次模型调用后暂停。确认时拒绝失效提案，旧版本写入次数为 0 |
| 14 | 用取证配置读取三个区间，控制完成顺序，再提交一个超额批次 | 并发峰值不超过 2，观察保持请求顺序，超额批次整体不派发 |
| 15 | 作者发布候选，评审尝试读取未授权字段或拒绝候选 | 私有字段不可见，拒绝时无成功结果，模型轮次跨阶段共享 |
| 16 | 运行旧二进制、重新编译独立示例，检查核心 JAR 的模块依赖 | 旧路径行为和公开签名兼容，核心只依赖 `java.base`，无 Spring 或业务 SDK 依赖 |

回归测试可从 [HarnessTest](../src/test/java/online/putl/harness/HarnessTest.java)、[WorkspaceHandleTest](../src/test/java/online/putl/harness/WorkspaceHandleTest.java)、[WorkspaceCoordinationTest](../src/test/java/online/putl/harness/WorkspaceCoordinationTest.java) 和 [ToolSchedulingTest](../src/test/java/online/putl/harness/ToolSchedulingTest.java) 扩展。

## 附录 在 0.3.1 上验证组合

这个示例用本地模型替身和两份不同的稿件输入验证组合规则。`WorkspaceModule`、`RunOptions` 和 `ToolFailurePolicy` 均在示例内定义，`assemble` 用循环代替拟新增的 `install`。模拟审批只返回固定引用，不保存待办，也不写入稿件。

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
