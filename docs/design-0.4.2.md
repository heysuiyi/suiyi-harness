# suiyi-harness 0.4.2 设计 · 按任务选择审批模式与批量确认工具调用

**[0.4.2 正式版与升级指南](release-0.4.2.md)**。基线为 [0.4.1 正式版](release-0.4.1.md)（本地提交 `7eedf9c`）。目标为 Java 17+，运行时只依赖 `java.base`。本文保留评审时的方案推演与产品交互示意。可运行的用法见[接入指南](../README.md#按任务选择审批模式)、[模型执行协议](loop.md#执行前审批)和[实现记录](progress-0.4.2.md)。[发布场景基线](#103-发布场景的基线验证)来自 0.4.1 JAR。

**用户选模式，产品管理偏好，Harness 执行本次选择。** 同一个工具既能直接提交，也能在本人确认或受托 Agent 审核后提交。模型负责提出具体操作，审批发生在工具执行前。

[最终用法与业务场景](#1-从一次改稿开始) · [发布失败后如何继续](#16-一次任务内两次尝试发布) · [职责与依赖](#2-职责与依赖方向) · [普通 Java 接入](#3-开发者如何接入) · [模式与生命周期](#4-模式目录与请求隔离) · [模型提示](#5-请求模型前的工具视图) · [执行流程](#6-从决策到派发) · [重试决策](#66-谁决定是否重试) · [批量确认](#7-跨请求确认与业务提交) · [自定义代审](#8-用独立的-agent-验证扩展能力) · [迁移](#9-兼容与迁移) · [实施与度量](#10-实施顺序与成本) · [验收](#11-验收标准)

## 1 从一次改稿开始

### 1.1 业务开发者如何发起一次任务

假设写作入口已经按[第三章](#3-开发者如何接入)装配好。作者发来「检查这三篇文章，替我修正错别字」。产品核验用户、选中文章和本条消息的审批模式。开发者只需把本次选择交给框架。

```java
RunResult edit(Harness writer, ChatInput verifiedInput, String text, String approvalModeId) {
    var task = new TaskRequest(text);
    try (var session = writer.open(verifiedInput)) {
        return session.newRun(task)
                .approvalMode(approvalModeId)
                .run();
    }
}
```

`ChatInput` 是应用定义的会话输入。`approvalModeId` 已经在应用侧核验。方法返回时会话可以关闭，若有待确认的修改，产品凭宿主保存的记录继续处理。

同一业务入口还有两种常用写法。以下片段各自代表一次独立请求。

```java
// 使用这个入口的默认配置，保留 0.4.1 的写法。
return session.run(task);
```

```java
// 只有这次请求需要同时激活已安装的校对技能。
return session.newRun(task)
        .skills("proofread")
        .approvalMode(approvalModeId)
        .run();
```

**本次评审已确认的决定**

| 使用者关心的问题 | 0.4.2 的决定 | 如何验证 |
| --- | --- | --- |
| 只选审批模式，还需要了解技能参数吗 | 保留 `session.run(task)`，可选项通过 `newRun(task)` 按需声明 | [调用示例](#32-列举与选择)中无需传空集合或占位值 |
| 下次发送时谁记住我的选择 | 产品决定范围、期限和撤销方式。框架只接收当前任务的有效选择 | [连续发送](#14-同一个用户连续发送消息)时，即使复用会话，也不能从上次运行继承审批模式 |
| 同一批里一篇已通过、一篇还要确认，取消会怎样 | **默认整批等待**。确认前本批工具均未启动，取消本批没有写入 | [混合批次](#72-混合批次的默认行为)中区分已批准、已执行和已保存 |
| 同一个执行对象能否隔一段时间再运行 | `newRun(task)` 返回的对象只能启动一次。Session 可串行执行多个任务 | [执行对象的生命周期](#321-执行对象的生命周期)区分再次启动和任务内继续决策 |
| 同一次任务里能否再次发布 | 可以重新提出调用。Harness 约束循环，业务服务判定是否能再次写入 | [发布场景](#16-一次任务内两次尝试发布)中调用两次发布工具，只有一次发布生效 |

以上决定约束最终体验。注册与交接接口已落地。多稿场景由[普通 Java 示例](../examples/agents/README.md#同一批改稿三种审批模式)和测试演示，界面文案仅供产品设计参考。Chat Book 写作入口的限制见[消费端迁移](#92-用-chat-book-验证实际边界)。

### 1.2 作者如何核对三篇改稿

作者在输入框选择「由我确认」，选中三篇稿件并发送。助手在第一轮读取三篇稿件，在第二轮一次提出三项独立修改。界面只显示一个写作助手和一份清单。

```text
写作助手    [默认模型 ▾]    [由我确认 ▾]    [发送]

本次修改涉及 3 篇文章                       已选择 2 项
  [✓] 春日来信 v12    「以经」改为「已经」    查看原文
  [✓] 夏日 v4         「在接再厉」改为「再接再厉」
  [ ] 秋日随笔 v7     「做为」改为「作为」
                     [取消全部]  [确认选中的 2 项]
```

框架返回 `NEEDS_INPUT` 和一个私有引用。交接时三篇文章均未写入。作者只勾选前两项并提交，宿主在确认请求中重新核验命令。假设第一篇保存成功，第二篇在等待期间被另一位作者修改，产品从业务回执还原最终结果。

```text
春日来信   已保存新版本
夏日       版本冲突，未覆盖他人修改
秋日随笔   未选中，未修改
```

用户取消全部时，三篇均不写入。重复提交同一份选择时，宿主核对原回执。确认后无需重新请求写作模型生成修改，也不用恢复原会话。

### 1.3 切换模式后同一组操作如何变化

| 用户在发送时选择 | 模型能预见什么 | 用户实际经历什么 |
| --- | --- | --- |
| 由我确认 `manual` | 普通读稿可以直接执行，改稿需要本人确认 | 收到一份含三项差异的清单。提交上面的选择后，只尝试修改前两篇 |
| 完全访问 `full-access` | 可用工具均无需逐次确认 | 直接尝试三项修改，逐项展示真实结果。没有「请确认」预览或审批卡片 |
| 智能审批 `agent-review`，示例扩展 | 符合委托的改稿可由独立审核者判断，其余可能需要本人确认 | 代审结果更新操作状态。需人工处理的项合并展示，聊天不增加第二个发言者 |

三种模式处理同一组已确定的操作。用户若明确要求「只预览」或「先给我看，等我确认再改」，此次任务只生成预览，即使选择了完全访问也没有提交动作。聊天正文、网页、技能或模型输出均不能从 `manual` 切换到 `full-access`。

**完全访问的承诺。** 开启前，产品向用户说明适用范围、典型后果、持续时间与撤销入口。开启后，已获准范围内的所有风险等级都直接执行，包括高风险操作。审批记录、代审调用、确认卡片和二次确认均为零。原有访问权、目标、版本和提交条件照常核验。若产品无法在某个范围兑现这一承诺，应在用户选择前说明范围或不提供该选项。

**混合批次的默认体验。** 另一次请求只处理前两篇稿件。作者选择智能审批，委托只覆盖「以经」改成「已经」。代审同意第一项，第二项需要本人决定。两项在同一轮提出，产品展示两项各自的审核状态和共同的执行状态。

```text
春日来信   代审已通过    尚未保存
夏日       等待本人确认  尚未保存
                    [取消全部]  [确认并提交两项]
```

点击「取消全部」时两项都不写入。点击确认后，宿主分别复核并尝试提交，按真实结果更新两行。等待仅约束当前批次的启动时点，先前批次已完成的操作不回滚。后续提交仍可能部分成功。

### 1.4 同一个用户连续发送消息

以下假设产品支持「仅本次」或「本对话」偏好，写作入口启用了标准模式。它们用于演示产品的选择空间。框架无需理解对话或项目的生命周期。

| 消息 | 用户和产品的操作 | 本次提交给框架的选择 | 可以观察到的结果 |
| --- | --- | --- | --- |
| 第一次 | 作者为本对话选择完全访问，要求改稿 | 产品核验后显式传 `full-access` | 无逐项确认，产品展示真实写入回执 |
| 第二次 | 作者要求整理文章结构，产品保留了对话偏好 | 即使重新打开 Session，产品也重新核验并显式传 `full-access` | 本次仍直接执行，原因是产品再次提交了选择 |
| 第三次 | 作者清除偏好，使用入口默认值 | 产品确认默认项可用，调用 `session.run(task)` | 即使复用上一次的 Session，本次改稿仍按 `manual` 等待本人确认 |
| 第四次 | 作者为另一项任务选择完全访问 | 仅新任务显式传 `full-access` | 第三次的待办仍等待原决定，不会被这次选择自动批准 |

再检查一个失败分支。若产品保存的 ID 已下线或用户已失去选择资格，原选择不能再使用。应用须在发出模型请求前拦截，不能把无效选择当作省略配置。

### 1.5 可以验收的收益

以三篇互不依赖的稿件为例，模型支持多工具协议，工具允许入批，首轮获得三份完整证据，第二轮生成三份修改。至少配置 `maxCallsPerTurn(3)`、`maxToolCalls(6)` 和两轮决策预算。并发度为 1 也可以批量提议。

| 指标 | 逐项提议、逐项确认 | 目标路径 |
| --- | --- | --- |
| 提出 3 次读取和 3 次修改所需的写作模型决策 | 每轮只允许一项时至少 6 次 | 2 次，分别提出一批读取和一批修改 |
| 六项调用计入工具额度 | 6 项 | 6 项，合并确认不减少工具额度消耗 |
| 三项独立修改都需要人工确认 | 3 次交互 | 1 次交互，3 个独立决定 |
| 交付待办后，用户确认并提交 | 宿主处理 | 0 次额外写作模型调用，允许关闭原会话 |
| 完全访问下审批开销 | 取决于接入实现 | 0 次审核调用、0 份待办、0 次确认 |

这些是确定性场景的验收目标。最后一轮若只返回普通工具观察，模型还需要一轮才能生成总结。独立代审、冲突重决策、额外检索也要各自计量。0.4.1 已有批量决策，0.4.2 新增的收益集中在**批量确认、执行前控制和模式切换**。

### 1.6 一次任务内两次尝试发布

作者说「发布这篇文章，如果缺少分类就选『技术』」。假设作者有权设置分类和发布，产品已核验本次完全访问选择。业务代码只启动一次任务。

```java
var task = new TaskRequest("发布这篇文章，如果缺少分类就选『技术』");
var execution = session.newRun(task).approvalMode(approvalModeId);
RunResult result = execution.run();
```

| 决策轮次 | 模型提出的动作 | 工具或业务服务返回的事实 | 发布生效次数 |
| --- | --- | --- | --- |
| 1 | 读取文章 | 取得当前稿件和版本 | 0 |
| 2 | 发布，`callId = p1` | 业务检查发现缺少分类，确认没有发布，返回带原因的 `CONFLICT` | 0 |
| 3 | 设置「技术」分类 | 该动作独立核验和提交，取得最新稿件版本 | 0 |
| 4 | 再次发布，`callId = p2` | 按新版本重新核验权限和前置条件，取得发布回执 | 1 |
| 5 | 告知作者已发布 | 依据真实回执结束任务 | 1 |

与第 3.1 节的三轮改稿示例分开配置。完整发布路径需要至少 5 轮模型决策、4 项工具额度和 1 次冲突重决策额度。分类修改是另一项业务写入，表中只统计发布。若用户没有指定分类且应用无法自行确定，模型可以先询问用户。

**改变条件后再推演。** 如果第二轮已发布但回执在传输中丢失，模型看到的失败不能证明文章未发布。业务服务先核对原操作记录。确认已提交就返回原回执，仍无法确定时保留待核对状态。即使隔了几轮或换了新的执行对象，也不能据此再次写入。

如果当前模式要求本人确认，运行可能在首次发布前就以 `NEEDS_INPUT` 结束。之后由宿主处理已确认的命令。若宿主提交时才发现缺少分类，这次冲突发生在原循环之外，原模型不会自行进入第三轮。

## 2 职责与依赖方向

### 2.1 保留已经清晰的边界

在 [0.4.1 的显式审批](design-0.4.1.md#7-显式审批)中，写作工具可以生成提案并暂停，应用再决定是否交给另一位 Agent 审核。这个示例验证了隔离与恢复，也暴露出一个约束。若工具唯一能做的事是生成提案，即使用户选择完全访问，框架也找不到直接提交的入口。0.4.2 优先把「提交已核验的命令」还给业务工具，再把「何时允许提交」放入执行过程。

| 组件 | 负责的决定 | 0.4.2 的变化 |
| --- | --- | --- |
| Agent | 身份、受信指令、业务入口 | 模型结合当前目标与真实工具反馈决定下一步。复用 [AgentDefinition](../src/main/java/online/putl/harness/agent/AgentDefinition.java)，增加工具或审核者无需修改写作 Agent |
| `ModelClient` 与基础设施 | 模型协议、传输与可安全重试的请求 | 适配器判断能否重发当前模型请求，不能因通信失败重放整个任务或已派发的业务操作 |
| Skill | 如何完成一类工作 | 继续按任务激活，依赖声明不授予权限 |
| Workspace | 资源、材料、工具、技能、目标与动态限制 | 按文章、搜索、项目、计划等业务能力组合。保留只读工作区、撤权和外发检查 |
| Tool | 定义一次业务动作及参数，调用真实服务 | 在工具注册处附加风险与必要的审批材料映射。处理器不选择审批人 |
| Approval | 根据已选模式说明执行条件，对具体调用给出判断 | 框架提供一个可替换接口，内置用户审批与完全访问 |
| Harness | 任务启动、循环、预算、执行前检查、等待、派发、观察和取消 | 每个执行对象只启动一次。任务内允许多轮决策，混合批次默认整批等待 |
| 宿主应用 | 认证、模式可选范围、偏好寿命、委托、交互、外部事务和回执 | 开发者装配可选方案，产品按用户选择保存或清除偏好，每次请求重新核验。接管确认后的业务提交 |
| 最终用户 | 本次要达成的目标、选用的模式、待办中的具体决定 | 看清谁审核、哪些操作尚未执行、哪些修改实际生效 |

例如，文章模块登记读稿、改稿、发布和删除。搜索模块登记网页检索。将发布改成人工审批，或将检索改成直接执行，都无需挪动模块。若「提交采购申请」本身有业务价值，可以保留独立的申请工具。仅为控制改稿而创建的审批单则由执行层与宿主协作处理。

### 2.2 核心依赖谁

```mermaid
flowchart LR
    App["应用装配"] --> Builder["Harness.Builder"]
    Builder --> Catalog["只读模式目录"]
    Catalog --> Contract["Approval 契约"]
    Builtin["用户确认与完全访问"] -.->|实现| Contract
    Custom["应用自定义代审"] -.->|实现| Contract
    User["用户选择"] --> Product["产品管理偏好并核验本次选择"]
    Product -->|显式模式| Request["session.newRun(task).approvalMode(id).run()"]
    Product -->|入口默认| Default["session.run(task)"]
    Request --> Session["Session 执行本次任务"]
    Default --> Session
    Session -->|按本次选择解析| Catalog
    Session --> Runner["HarnessRuntime.Runner"]
    Runner --> Loop["AgentLoop"]
    Loop --> Port["TurnRuntime"]
    Turn["WorkspaceTurn"] -.->|实现| Port
    Turn -->|描述和批量评估| Contract
    Turn --> Reg["ToolRegistry"]
    Loop --> Batch["ToolBatch 与 ToolScheduler"]
    Turn -->|待确认批次| Host["宿主通信渠道"]
```

**控制反转。** 应用在启动时提供普通 Java 对象，用户选择已注册模式，运行时在本轮视图生成和派发前回调它。`AgentLoop` 通过已有 [TurnRuntime](../src/main/java/online/putl/harness/core/port/TurnRuntime.java) 理解能否派发、是否等待，无需识别特定模式 ID、数据库或审批 Agent。

**深模块。** 发送消息的开发者只处理本次任务，不必为审批传入空技能列表。扩展作者实现一个 `review` 方法，运行时负责批次检查、调用与决定的关联、返回值核对、计量与等待。宿主通过一个批次交接点处理需要持久化的业务命令。工具作者无需复制这套流程。

**框架定位。** 核心保留轻量的决策和执行循环，提供各应用都需要的执行时点与结果约束。`Policy` 是一类职责。访问控制已有角色、资源权限与 `guard`，审批新增 `Approval`，幂等和事务留在实际提交服务。首版无需再公开一个统管它们的 `Policy` 接口。将来确有第二种控制机制需要同一批次和等待协议时，再提取共用契约。

### 2.3 取舍与范围

| 讨论过的方案 | 0.4.2 选择及原因 |
| --- | --- |
| 让开发者在每个工具上串联多个 `before`，自己调用 `proceed()` | 保留执行前拦截能力，用一次整批判断实现。首项就触发弹窗会丢失后续项，暴露 `proceed()` 还会让扩展掌握执行次数 |
| 新增 `BoundTool<T>` 或把所有工厂合并成 `of` | 保留一个 `Tool<T>` 类型。文本与结构化结果共用 `of`，私有命令仍用 `bound` 标明适配器需要传入额外对象 |
| 在审核配置中再次声明命令类型 | 由工具声明一次，注册时检查材料函数与命令类型。外部输入仍由工具在运行时校验 |
| 为审批模式继续增加位置参数，或把选择保存在 Session | 使用 `newRun(task)` 明确声明本次参数。旧调用方保留原签名，调用者无需掌握未使用的配置。会话复用与偏好持久化相互独立 |
| 按工具名、参数相同或调用间隔判定重复写入 | 保留阶段内调用 ID 检查、按需启用的重复保护及预算。由业务服务核对操作身份和生效状态，0.4.2 不新增通用业务去重接口 |
| 先执行已通过的项，随后再等待其余项 | 默认整批等待，使「取消全部」在当批派发前有效。代价是已获准项也要延后。此处只确定默认行为，不据此新增公开调度选项 |
| 全局权限、审批、执行、事务、审计共用一条链 | 可重复检查放在 `guard` 等既有边界，同一批待办只交接一次。事务交给数据拥有者，诊断复用 [RunEvent](../src/main/java/online/putl/harness/observability/RunEvent.java) |
| 在 Workspace 安装审批模块，或让模型调用 `requestApproval` | 复用普通 `Decision.Use/Batch`。模型只提交具体操作，应用替换审批方式不修改工作区和模型工具协议 |
| 给每种审批方式增加枚举分支 | 风险和逐项结果为枚举，模式使用开放的稳定 ID。一个实现可以装配成多个模式 |
| 额外引入 Provider、Resolver、Manager 或自动发现 | 首版由一张不可变表同时供列举与查找。按租户动态加载确有需求时，再考虑返回同一目录快照的工厂 |
| Spring、Spring Boot、自研容器、反射扫描或默认 Java SPI | 沿用构造器与 Builder 显式装配。外部插件可自行装配，核心与验收示例只用普通 Java |
| 自动代理 `@Agent`、`@Tool` 参数推断、通用规则语言和持久工作流 | 延后独立验证。沿用 [Tool](../src/main/java/online/putl/harness/runtime/tool/Tool.java) 的显式注册、参数绑定和原有模型循环 |

### 2.4 设计依据与适用范围

- **产品体验。** 评审时参考了 Codex 的「要开启完整访问权限吗？」确认界面。它把访问范围、操作后果与撤销提示放在选择发生时。这里借鉴的是让用户在选择前知情。具体覆盖哪些稿件、能否发布、偏好持续多久，取决于接入产品。第 1 章为场景推演，未声称实际产品已实现这些界面。
- **开源实现。** [LangChain 的人工审批中间件](https://github.com/langchain-ai/langchain/blob/master/libs/langchain_v1/langchain/agents/middleware/human_in_the_loop.py)在批量路径中收集待审位置，集中发出一次中断，并核对决定数。[其恢复流程](https://docs.langchain.com/oss/python/langchain/human-in-the-loop)依赖图状态持久化。可借鉴的是先收齐、后判断和按位置对应。这里的应用已经跨请求保存提案，确认后要核对真实业务版本，因此沿用宿主接手命令的方式，原 Java 会话可以关闭。
- **当前实现。** [AgentConfiguration](../examples/agents/src/main/java/online/putl/example/agents/AgentConfiguration.java) 已把初始技能按任务传入。[SessionSkillsTest](../src/test/java/online/putl/harness/SessionSkillsTest.java) 覆盖结束、等待、失败、取消后的清理。[BatchDecisionTest](../src/test/java/online/putl/harness/BatchDecisionTest.java) 覆盖批内私有参数与用量归属。它们为新增选择提供兼容性基线。

#### Codex 的生命周期与重试边界

以下源码链接固定在 `cfbdbdc`。仅比较相应行为，不引入 SDK 依赖。

- [普通 Thread](https://github.com/openai/codex/blob/cfbdbdcc4a6308425c91e70d30fca332f1bdd530/sdk/typescript/README.md#L19-L34) 可以连续发起多个任务。[隔离任务说明](https://github.com/openai/codex/blob/cfbdbdcc4a6308425c91e70d30fca332f1bdd530/sdk/typescript/README.md#L253-L282)和 [Thread 实现](https://github.com/openai/codex/blob/cfbdbdcc4a6308425c91e70d30fca332f1bdd530/sdk/typescript/src/thread.ts#L204-L218)限定实验性隔离任务只有一次启动机会，启动失败也消耗这次机会。这里把单次启动约束放在每次 `newRun(task)` 创建的执行对象上，保留 Session 的串行复用。
- [Codex 的决策循环](https://openai.com/index/unrolling-the-codex-agent-loop/)中，一个用户回合可以包含多次推理和工具执行。[工具事件处理](https://github.com/openai/codex/blob/cfbdbdcc4a6308425c91e70d30fca332f1bdd530/codex-rs/core/src/stream_events_utils.rs#L361-L492)区分可交还模型处理的结果和致命错误。对应到本框架，一次任务可以有多个决策轮次。`maxTurns` 约束的是模型决策轮次。
- [ToolOrchestrator](https://github.com/openai/codex/blob/cfbdbdcc4a6308425c91e70d30fca332f1bdd530/codex-rs/core/src/tools/orchestrator.rs#L355-L537)针对特定沙箱拒绝判断能否在审批后重试。[工具回调说明](https://github.com/openai/codex/blob/cfbdbdcc4a6308425c91e70d30fca332f1bdd530/sdk/typescript/README.md#L184-L187)和 [Python SDK 重试说明](https://github.com/openai/codex/blob/cfbdbdcc4a6308425c91e70d30fca332f1bdd530/sdk/python/docs/testing.md#L17-L37)也区分可安全重复的请求和可能重放外部写入的整轮操作。0.4.2 沿用自己的权限检查和业务回执机制，不增加通用业务重试器。

## 3 开发者如何接入

以下 API 按最终接入效果展示。`model`、业务模块、`proofread` 技能、`verifiedInput`、`inbox` 和 `reviewer` 由宿主提供。沿用 [0.4.0 模块](design-0.4.0.md#6-模块装配)和 [0.4.1 的身份与技能](design-0.4.1.md#3-声明与装配)即可在普通 Java 中装配。

### 3.1 启动时提供选项

现有纯问答和未启用审批的应用继续使用原入口。

```java
var assistant = Harness.builder().model(model).build();
var result = assistant.run("用一句话概括这段文字。");
```

启用审批的写作入口只构建一次。在实际会话中绑定当前用户的通信渠道与业务服务。`writingWorkspace` 仍按资源和业务能力组合。

```java
var writingWorkspace = Workspace.builder()
        .install(articleModule)
        .install(searchModule)
        .skill(proofread)
        .communication(ctx -> ctx.input(ChatInput.class).channel())
        .build();

var writer = Harness.builder()
        .model(model)
        .agent(AgentDefinition.from(WritingAgent.class))
        .workspace(writingWorkspace)
        .standardApprovals()
        .approvalMode("agent-review", "智能审批", "委托范围内由审核助手判断",
                new AgentApproval(reviewer))
        .maxTurns(3).maxCallsPerTurn(3).maxToolCalls(6)
        .build();
```

`proofread` 在这里代表应用安装的校对技能。未使用校对能力时可以省略 `.skill(proofread)`。示例预留三轮，用于批量读取、批量改稿和直通后的总结。需要本人确认时第二轮交接后即可结束。

`standardApprovals()` 是普通注册的简写。它登记 `manual` 和 `full-access`，缺省选择 `manual`。只希望提供本人确认时，可以只登记 `Approval.manual()`。自定义应用也可完全替换内置模式，显式声明自己的默认项。`Approval.fullAccess()` 表示提供该实现，注册本身不替用户启用它。

```java
// standardApprovals() 对应的显式装配
builder.approvalMode("manual", "由我确认", "写入前核对差异", Approval.manual())
       .approvalMode("full-access", "完全访问", "在已授予范围内直接执行", Approval.fullAccess())
       .defaultApproval("manual");
```

### 3.2 列举与选择

```java
// 页面打开时，只读取可展示的选项。应用使用已经认证的访问范围。
var options = access.availableTo(user, workspaceId, writer.approvalModes());

// 作者点击发送。产品从本条消息或仍然有效的偏好取得选择，并重新核验。
var selected = access.requireSelection(user, message, writer.approvalModes());
var task = new TaskRequest(message.text());
try (var session = writer.open(verifiedInput)) {
    return session.newRun(task)
            .approvalMode(selected.modeId())
            .run();
}
```

`writer.approvalModes()` 返回有序只读的 `List<ApprovalDescriptor>`，`writer.defaultApprovalId()` 返回 `Optional<String>`。未启用时两者为空。`access` 是应用的访问控制逻辑。前端可读到形如 `{"id":"manual","name":"由我确认","description":"写入前核对差异"}` 的选项，提交时只传稳定 ID。授权范围、凭据和可执行对象始终留在宿主。若目录的默认项对本用户不可用，应用要求用户显式选择可用项，不能取列表第一项代替。

示例通过 `verifiedInput` 绑定已核验的选中文章。若模块注册了资源提供者，使用 `openWorkspace(id, verifiedScope)` 和 `openSession(...)`，再提交 `new TaskRequest(message.text(), selectedRefs, WorkspaceFocus.EMPTY)`。普通 `writer.open(...)` 没有资源目录，不能直接传入非空的 `ResourceRef` 列表，见 [StageResources.inputs](../src/main/java/online/putl/harness/StageResources.java)。

**只声明本次需要的配置。** 下表的 `task` 均为 [TaskRequest](../src/main/java/online/putl/harness/TaskRequest.java)，每行独立调用，均返回 `RunResult`。

| 任务需要 | 业务开发者的调用 | 行为 |
| --- | --- | --- |
| 无额外参数 | `session.run(task)` | 沿用原调用。启用目录时取入口默认模式 |
| 只选审批模式 | `session.newRun(task).approvalMode(modeId).run()` | 不要求传技能列表 |
| 只激活技能 | `session.newRun(task).skills("proofread").run()` | 使用当前入口的默认行为，无需指定审批模式 |
| 同时配置两项 | `session.newRun(task).skills("proofread").approvalMode(modeId).run()` | 两项在本次任务内同时生效 |
| 已有的技能调用 | `session.run(task, initialSkills)` | 保持 0.4.1 的调用方式和技能检查 |

`newRun(task)` 创建本次任务的执行对象。选择技能与模式不会开始模型请求、扣减工具额度或改变 Session 的后续默认值。末尾的 `run()` 才进入 [Session](https://github.com/heysuiyi/suiyi-harness/blob/v0.4.2/src/main/java/online/putl/harness/Session.java) 已有的串行运行边界。会话忙碌或已关闭时沿用原来的拒绝规则。

原有 `run(String)`、`run(TaskRequest)`、`run(TaskRequest, List<String>)` 继续可用。任务正文、资源引用、焦点仍由 `TaskRequest` 表达，审批模式 ID 无需进入这个公开 record，也不写入技能列表、模型正文或全局 `HarnessOptions`。

#### 3.2.1 执行对象的生命周期

**已确认采用方案 A，每个执行对象只允许启动一次。**首次调用 `run()` 时原子地占用该机会，随后进入会话与任务检查。即使启动失败、运行抛错、被取消或返回 `NEEDS_INPUT`，该对象也不能再次启动。重复调用在请求模型、占用新预算或派发工具之前拒绝，不受两次调用的时间间隔影响。

```java
var execution = session.newRun(task).approvalMode(approvalModeId);
var first = execution.run();       // 一次任务，内部可以多轮决策
execution.run();                   // 同一个执行对象，拒绝再次启动
```

| 使用方式 | 运行语义 |
| --- | --- |
| 先后调用两次 `session.run(task)` | 两次独立提交。每次按入口默认规则运行 |
| 分别创建两个 `session.newRun(task)` 并串行运行 | 两个独立的执行对象，各自有一次启动机会。即使共用同一份 `TaskRequest` 也成立 |
| 两个调用者同时启动同一个执行对象 | 最多一个能进入运行流程。另一个不能重置或清理正在运行的任务 |
| 同一任务再次提出相同工具 | 原循环继续，按新的工具调用逐项检查，无需再次调用 Java 的 `run()` |
| 收到待办后用户确认 | 宿主按[原命令和业务回执](#73-确认请求如何继续)继续，原执行对象保持结束状态 |

程序若要重新发起任务，先核对上次任务可能已经生效的业务操作，再按当前权限与用户选择创建新的执行对象。单次启动只保护这个 Java 对象，无法替代跨请求的业务幂等。

### 3.3 注册工具时声明风险

[`Tool<T>`](../src/main/java/online/putl/harness/runtime/tool/Tool.java) 是不可变的工具定义。普通工具由 `Tool.of` 创建，模型适配器提供公开调用即可。需要额外业务命令的工具使用 `Tool.bound`，适配器必须同步提供 `withInput(command)`。选择文本或结构化结果只影响处理器，选用相应的 `of` 重载即可。这里保留 `bound` 这个独立名称，便于在读代码时识别适配器的额外责任。

| 使用方式 | 处理器 | 推断类型 |
| --- | --- | --- |
| `Tool.of(spec, authorize, handler)` | `invocation -> String` | `Tool<Void>` |
| `Tool.of(spec, authorize, responder)` | `(invocation, progress) -> Tool.Result` | `Tool<Void>` |
| `Tool.bound(spec, EditCommand.class, valid, authorize, handler)` | `(invocation, edit, progress) -> Tool.Result` | `Tool<EditCommand>` |

`T` 只表示额外的私有命令。普通工具仍可声明公开参数、产生结构化结果、需要人工确认。开发者使用 `var` 即可，无需传入 `Void.class`、空命令或 `null`。不同命令类型的工具可统一保存在 `List<Tool<?>>` 中。

`Harness.Builder`、`Workspace.Builder` 和 `WorkspaceContext` 共用 `tool(tool, executionMode, reviewSpec)` 形式。注册时编译器检查 `Tool<T>` 与 `ReviewSpec<? super T>` 的匹配关系。静态声明与会话打开时的动态声明共用重名校验。

```java
// 位于文章模块的会话初始化器内。editService、access 由本次会话绑定。
var edit = Tool.bound(
        new Tool.Spec("edit_draft", "替换指定稿件中的一处原文", Map.of()),
        EditCommand.class, EditCommand::valid,
        (call, command) -> access.canEdit(call, command),
        (call, command, progress) -> editService.execute(command));

ctx.tool(readDraft, ExecutionMode.PARALLEL, ReviewSpec.of(RiskLevel.LOW));
ctx.tool(edit, ExecutionMode.SERIAL,
        ReviewSpec.of(RiskLevel.NORMAL)
                .allowInputHandoff()
                .material(EditCommand::reviewMaterial));
```

工具风险、原命令交接和送审材料可以独立配置。只声明 `ReviewSpec.of(risk)` 时，策略可以读取公开工具信息。下表针对已经通过业务准入、携带私有命令的调用。

| 在风险声明上追加 | 审核者额外可见 | 出现等待项时，宿主能否接收原命令 |
| --- | --- | --- |
| 无 | 无 | 否 |
| `.material(...)` | 显式生成的审核材料 | 否 |
| `.allowInputHandoff()` | 无 | 可以 |
| 两者都启用 | 显式生成的审核材料 | 可以 |

两项配置可交换顺序。审核材料不会自动交给模型。若需要交接的命令未获交接许可，整批返回 `REJECTED`，任何处理器都不启动。完全访问跳过材料生成、审核和交接，仍由工具检查输入类型、业务条件与访问权。

`editService.execute` 在这里表示返回 `Tool.Result` 的应用适配方法。它与稍后的确认接口共用同一个提交服务。`EditCommand` 是宿主从已验证身份、稿件快照和模型给出的替换内容构造的不可变业务命令，经 `Decision.Use.withInput` 绑定。`reviewMaterial` 只投影可交付给受信审核者的变化，如版本、选区和前后差异。业务 ID、版本依据和允许修改的范围由宿主固定。

这里的 `Map.of()` 适用于应用已有结构化输出协议、由适配器提取改稿内容的场景。若使用模型的原生工具参数，需要在 `Tool.Spec` 中声明模型要填写的公开字段。不能指望模型从空参数表推断替换正文，也不能让它代填身份、授权或版本依据。

多篇改稿要保留每一项的私有输入。适配器可以沿用 [Decision.Batch](../src/main/java/online/putl/harness/client/Decision.java) 的现有构造器。下例限定为至少两项，单项继续返回 `Use`。`Decision.batch(Tool.Call...)` 只接收公开调用，无法携带这些命令。

```java
var calls = new ArrayList<Decision.Use>();
for (var edit : verifiedEdits) {
    var call = new Tool.Call(edit.callId(), "edit_draft", Map.of());
    calls.add(new Decision.Use(call).withInput(edit.command()));
}
return new Decision.Batch(calls).withMetadata(usage);
```

每项使用独立的调用 ID。一次模型请求的用量只绑定到整个批次。同名工具针对多篇稿件时，`view.target(name, key)` 只能固定这轮该工具的一个目标。可用 [ResourceTools.on](../src/main/java/online/putl/harness/resource/ResourceTools.java) 的 `ref` 为每次调用解析已授权对象，或在每个私有命令中固定经过核验的目标，再逐项比对本轮可用范围。禁止在同一视图中给同一工具反复写入不同的 `target`。

**接入约定。** 启用模式目录的入口显式为每个工具登记风险和材料要求。静态工具缺少声明在构建时报错，按会话添加的工具在初始化完成时统一核对。内置 `load_skill` 按只激活已安装知识的行为声明 `LOW`，仍独占本轮。新入口不自动猜测旧工具的权限回调是否会弹窗。旧实现迁移见[兼容与迁移](#9-兼容与迁移)。

### 3.4 一个审批行为接口

```java
@FunctionalInterface
public interface Approval {
    ApprovalResult review(ApprovalRequest request);

    default ApprovalHint describe(ApprovalTool tool) {
        return ApprovalHint.CONDITIONAL;
    }
}
```

这些公开类型位于 `online.putl.harness.approval`。`Approval.manual()` 与 `Approval.fullAccess()` 为接口上的标准工厂，示意中略去实现。扩展只需实现 `review`。同一个实现可以配置为「每项确认」和「仅写入确认」两种模式，名称和本地化文案不绑定 Java 类名。

| 契约 | 可见数据与约束 |
| --- | --- |
| `ApprovalDescriptor` | 面向宿主界面的稳定 ID、名称、说明。默认项另用 ID 标记。禁止把实现对象序列化给前端 |
| `ApprovalTool` | 工具公开名称、用途、风险和调度约束。只描述这一轮可见的工具 |
| `ApprovalRequest` | 本批次受信范围内的只读审核材料、原始位置和取消信号。单项也是长度为 1 的集合。无 `Handler`、`proceed()` 或写入能力 |
| `ApprovalItem` | 原始位置、工具描述和显式生成的审核材料。若需目标摘要，由业务方在材料中提供。材料与实际固定命令一一对应，默认不透传 `withInput`、原始请求或凭据 |
| `ApprovalResult` | 对请求中每项给出且只给出一个 `ALLOW`、`DENY` 或 `PENDING`。绑定本次请求和原位置，允许部分批准。等待项可附宿主认可的处理渠道，缺省交本人确认 |
| `PendingBatch` | 仅交给宿主的批次快照。包含有效命令、各项原位置与决定、已拒绝或无效位置的安全状态。宿主将它和可信的消息、用户、工作区关联 |

```java
// 内置规则的等价写法。request.decide 保留本次请求与各项的对应关系。
Approval manual = request -> request.decide(item ->
        item.risk() == RiskLevel.LOW ? ALLOW : PENDING);
Approval fullAccess = request -> request.decide(item -> ALLOW);
```

上例只展示 `review` 的结果。内置实现的 `describe` 与 `review` 共用同一份规则，完全访问有[直接执行路径](#65-保留无需审批的执行路径)。`PENDING` 表示需要宿主接手。先验证整份结果，再由宿主一次性取得私有引用，避免某项刚返回等待就提前保存或展示不完整的清单。

**优先让接口本身保证一项一答。** `ApprovalResult` 的构造器不对外开放。普通规则用 `request.decide(...)` 遍历有效项并保留原位置。外部审核服务可以一次返回多项意见，适配器将原始位置与决定成对交给 `request.match(...)` 严格核对后再生成结果。核对前不先转成覆盖重复键的 Map。运行时还需确认返回结果属于当前请求，不能复用上轮结果。

## 4 模式目录与请求隔离

### 4.1 三种不同的判断

| 判断 | 由谁提供 | 例子 |
| --- | --- | --- |
| 是否有权操作 | 已验证身份、角色、工作区、资源提供者、业务服务 | 无权读取他人稿件时直接拒绝，不进入审批 |
| 操作固有风险 | 工具注册者提供 `RiskLevel.LOW / NORMAL / HIGH` | 读取摘录、修改草稿、删除草稿 |
| 如何确认 | 用户从应用提供的模式中选择，框架查找对应 `Approval` | 默认本人确认、完全访问、开发者提供的代审 |

风险等级与逐项决定使用枚举。工具配置页可以用 `RiskLevel.values()` 列举风险等级，用户发送消息时只需从本次可用的审批模式中选择。模式 ID 集合保持开放。新增 `enterprise-review` 不需要给核心增加 `switch` 分支。`DIRECT / HUMAN / REVIEW / CONDITIONAL` 是规划提示，与批准结果分开。

| 风险 | `manual` 内置默认 | `full-access` 内置完全访问 | `agent-review` 应用示例 |
| --- | --- | --- | --- |
| LOW | 直接执行 | 直接执行 | 直接执行 |
| NORMAL | 由用户确认 | 直接执行 | 委托覆盖时审核，未覆盖时由用户确认 |
| HIGH | 由用户确认 | 直接执行 | 由用户确认 |

`full-access` 的行为固定，`agent-review` 的映射由示例实现决定。应用可以根据用户偏好装配其他映射，无需在 Builder 中为每个工具指定审批人。工具声明的是基准风险，`LOW` 也可在某个自定义模式下要求确认。动态风险依赖参数时，采用能判断实际材料的自定义策略，`describe` 返回 `CONDITIONAL`。内置 `manual` 只看基准等级，遇到读写混合工具应拆分操作或按最高风险登记。审批次数、审批人、额度和有效期不编码进风险枚举。

### 4.2 目录与默认值

1. **启动时登记。** 显式构造依赖，使用 `approvalMode(id, name, description, implementation)` 登记，`defaultApproval(id)` 指定缺省项。ID 采用稳定的短字符串，区分大小写。空值、空白名称、重复 ID、冲突的默认项或无效默认引用在 `build()` 失败。自定义目录须指定默认项。完全访问需要用户明确选择，不能作为缺省项。
2. **构建时固定。** 内部 `ApprovalMode` 将一个 `ApprovalDescriptor` 和一个 `Approval` 配成一项。`ApprovalRegistry` 只保留一份按 ID 索引的不可变映射和按登记顺序生成的公开描述列表。列表预先生成，查找不遍历策略或实例化审批 Agent。保留 ID `full-access` 仅能登记内置完全访问实现。不能通过展示文案、类名或模型参数查找。
3. **产品确定这次要用的模式。** 同一访问规则用于展示和提交。产品决定偏好是否保留、按用户还是对话或项目生效、何时过期。用户主动选择以及产品读取的有效偏好都须重新核验，并通过 `.approvalMode(modeId)` 显式传入。产品不必为了延续偏好而保持 Java 会话存活。
4. **框架只解析本次选择。** 在 `Session` 取得独占运行权后，根据显式 ID 或本入口的默认行为解析一次。向 `HarnessRuntime.Runner` 传递本次选择，多阶段共用，各轮按当前可见工具生成提示。运行结束、等待、异常或取消后释放本次状态。`Harness`、`Session`、工具和共享策略都不保存「上次选择」。
5. **区分切换与撤销。** 修改偏好影响后续消息，不改变已发出的任务或已交接的待办。撤销本次委托、移除资源权限或主动取消会影响尚未执行的操作，提交前须复核。切换到完全访问不会自动批准旧待办。已提交操作按回执呈现，撤销不自动回滚。

| 当前入口 | 本次请求 | 结果 |
| --- | --- | --- |
| 未安装模式目录 | 省略模式 | 沿用 0.4.1 的执行与授权路径 |
| 未安装模式目录 | 显式指定任意模式 | 模型请求前拒绝 |
| 标准模式目录 | 省略模式，产品已核验默认项可用 | 本次使用 `manual`，与上次选择无关 |
| 自定义目录 | 省略模式，产品已核验默认项可用 | 本次使用装配时的默认项 |
| 已安装目录 | 显式传入已登记且当前用户有权选择的 ID | 使用对应实现，完全访问同样需要本次显式传入 |
| 任何入口 | 显式空白、未知、已下线或当前无权选择 | 在首次模型请求前拒绝。无权选择由产品拦截，框架核对登记情况。不得静默改用其他模式 |

**省略模式**指产品已决定使用入口默认行为。保存的偏好已经失效时，应按产品规则处理失效并告知用户，不能把仍在界面上显示的选择悄悄换成默认项。

只有出现按租户动态加载、新增或移除实现的实际需要时，才引入提供目录快照的 `ApprovalProvider`。首版的可用选项与查找使用同一注册来源，避免两套解析规则。注册时实例需无状态或可并发复用。请求相关的主体和材料从已验证的本次绑定取得。

### 4.3 状态归属

| 生命周期 | 保存的数据 | 结束时 |
| --- | --- | --- |
| Harness 定义 | 模式目录、默认 ID、工具定义、静态风险、无用户状态的实现 | 应用替换定义，旧运行仍使用原定义 |
| 产品偏好 | 用户的选择及其生效范围、期限和撤销状态 | 产品决定何时清除。换用或关闭 Session 不改变产品偏好 |
| Session | 已验证的资源范围、通信渠道、动态工具绑定 | 按现有顺序释放资源。复用时不携带上次的审批选择、激活技能或待办处理器 |
| 执行对象 | `newRun(task)` 创建，持有显式填写的技能、模式 ID 和该对象的启动状态 | 首次 `run()` 消耗启动机会。运行结束释放临时资源，不能重新启用该对象 |
| 运行中的任务 | 已解析的审批实现、初始及后续激活的技能、预算和取消信号 | 任务返回或抛错时清理。等待确认也结束当前运行 |
| 一轮决策 | 工具视图、提示、别名、批次顺序、每项材料 | 交付观察或待办后丢弃临时绑定 |
| 业务操作 | 不可变命令、用户与委托、预期版本、状态和回执 | 按应用保留规则跨请求存活，脱离 Java 调用栈 |

## 5 请求模型前的工具视图

### 5.1 提前说明哪些操作需要等待

在 [WorkspaceTurn.prepare](../src/main/java/online/putl/harness/WorkspaceTurn.java) 已经得到可见工具后，按本次选定的 `Approval` 调用 `describe`。只列出 `Role.allowedTools` 与已注册工具的交集，并扣除 `WorkspaceView.disable` 关闭的工具。技能不能扩大工具范围。未注册、禁用和无权知晓的工具连名称也不能通过审批提示出现。

| `ApprovalHint` | 给模型的含义 | 何时使用 |
| --- | --- | --- |
| `DIRECT` | 可直接提出操作，无需逐次确认 | 完全访问、默认模式下直接读取 |
| `HUMAN` | 运行时会请求本人确认 | 已知需要用户核对的操作 |
| `REVIEW` | 由独立审核者判断，可能等待 | 已知交给外部审核服务 |
| `CONDITIONAL` | 要看到实际参数或委托范围才能确定 | 动态风险或自定义实现没有提供确定提示 |

例如同一工具可以读取不同敏感程度的文件。模型提出路径前无法确定风险，描述返回 `CONDITIONAL`。实际处理先校验路径和读取权，再依据受信材料判断是否待审。模型自报的风险、批准状态或审核人都不生效。已知的 `DIRECT` 也不能代替实际权限检查。

### 5.2 一次投影供两种模型协议使用

**框架按需生成 `@approval` 必需指令块。** 在 [TurnInputs](../src/main/java/online/putl/harness/TurnInputs.java) 中与现有规则一同进入 [ContextAssembler](../src/main/java/online/putl/harness/ContextAssembler.java)。由框架使用固定措辞和已校验的工具名生成，放在基础环境规则后、角色和任务前。只包含本轮规划所需的信息。

```text
直接执行：read_draft、search_web
由用户确认：edit_draft、publish_draft
按参数判断：update_plan
请直接提出具体工具调用。运行时处理确认。
在本轮额度内，参数已齐且相互独立的操作可以一并提出。
```

- 按本轮工具顺序分组，每种非空条件只输出一次。全部直接执行时只需一句「本轮可用工具均无需逐次确认」。无工具或未启用目录时不加块。剩余额度不足两项或工具必须独占时，不鼓励混批。复用现有 `maxCalls`、`singleOnly` 和 `TurnBudget`。
- [ModelRequest.messages()](https://github.com/heysuiyi/suiyi-harness/blob/v0.4.2/src/main/java/online/putl/harness/client/ModelRequest.java) 已剔除 `@tool/` 和 `@observation/`，仍会保留 `@approval`。原生协议发送 `messages()`、`tools()`、`observations()` 各一次。文本协议按原顺序发送选入块。只提取特定来源的自定义适配器须验证新块确实传给模型。
- 共享 `Tool.Spec`、公开参数及其相等性保持稳定。不要给每个工具追加同样的长说明，也不要在适配器外再拼一次。受信指令中禁止直接插入模式显示文案、用户内容、原始业务 ID、审批引用、私有参数或证据。
- `describe` 只读、可重复，不能写待办、扣费、弹窗或请求模型。内置静态映射可预计算，动态可见集合仍逐轮取得。无法预判返回 `CONDITIONAL`。回调异常按准备失败处理，不能推断为直接执行。
- 先计入 UTF-16 上下文预算，经资源 `SEND` 和完整请求外发检查，再以同一份请求及额度快照执行渠道估算和模型调用。必需块放不下返回 `CONTEXT_LIMIT`，不能跳过提示后照常请求。普通、流式适配器及估算器都要覆盖。

`describe` 帮助模型规划。模型即使忽略提示、一次只提一项，或者试图自行声明「用户已经批准」，也必须经过下面的执行判断。没有额外的 `approve` 工具，只有用户通过受信入口提交的选择才有效。

例如作者在同一会话先选择完全访问，下一条消息使用标准目录的默认项。第一轮可说明工具均无需逐次确认。新任务的首轮若仍可见 `edit_draft`，提示就应将它归到「由用户确认」。同一 `Tool.Spec` 和同一模型客户端都能复用，提示由本次任务重新生成。

## 6 从决策到派发

### 6.1 为什么需要在工具处理器之前判断整批

[AgentLoop.dispatch](../src/main/java/online/putl/harness/core/AgentLoop.java) 将 `Use` 转成单项列表，并在 `ToolBatch` 之前检查 ID、额度、`SINGLE` 和重复。0.4.1 获得容量后，逐项调用 `slot.bind`，随后就能运行该项。若在第 3 项的处理器中才发现需要人工批准，第 1 项可能已经写入。0.4.2 的 [ToolBatch.execute](../src/main/java/online/putl/harness/core/ToolBatch.java) 在首次派发前增加了整批预检。

直接把 [ToolRegistry.prepare](../src/main/java/online/putl/harness/runtime/tool/ToolRegistry.java) 提前循环调用也有问题。它会执行 `authorize`，旧应用可能在这里调用 `Communication.approve`。返回的 `Prepared.work` 还绑定了本次 `Tool.Attempt`。提前调用会提前询问，并把排队前核验过的状态带到排队之后。

**派发前分两次检查。** 先确定本批究竟要做什么，完成统一审批判断。等到实际取得执行容量后，再确认此刻能否对原对象动手。两步之间复用不可变的、已校验的输入，动态权限仍按当前事实复核。

### 6.2 整体流程

```mermaid
flowchart TD
    Start["产品核验用户选择或入口默认项"] --> Launch{"首次启动此执行对象？"}
    Launch -->|否| Used["拒绝重复启动，零新增调用"]
    Launch -->|是| Run["进入 Session 的串行运行检查"]
    Run --> Select{"本次选择有效？"}
    Select -->|否| NoModel["拒绝，零模型请求"]
    Select -->|是| View["按本次选择与本轮可见工具生成提示"]
    View --> Model["预算与外发检查后请求模型"]
    Model --> D{"完整决策"}
    D -->|Ask 或 Finish| Exit["沿用澄清或验收流程"]
    D -->|Use 或 Batch| Check["结构检查与一次额度预留"]
    Check --> Path{"需要审批判断？"}
    Path -->|未启用目录或内置完全访问| Dispatch["取得容量，逐项绑定、复核和派发"]
    Path -->|本人确认或自定义审批| Prepare["预检整批，固定候选操作"]
    Prepare -->|无有效项| Merge
    Prepare -->|有有效项| Review["对有效项调用一次 review"]
    Review --> Valid{"结果完整且匹配？"}
    Valid -->|否| Fail["停止，零派发"]
    Valid -->|是| Wait{"含 PENDING？"}
    Wait -->|否| Ready["保留拒绝位置，安排允许项"]
    Wait -->|是| Save["默认整批等待，核验并交接一个批次"]
    Save -->|成功| Pending["NEEDS_INPUT 与私有引用"]
    Save -->|失败| Fail
    Ready --> Dispatch
    Dispatch --> Merge["按原位置归并观察和回执"]
    Merge -->|允许继续，仍在本次任务内| View
    Merge -->|终止| Result["按现有规则交付运行结果"]
```

图中在 `newRun(task)` 路径检查执行对象的启动状态。原 `session.run(task)` 每次都是新的任务提交，直接进入会话检查。产品拒绝无权选择的模式时，无需进入 `run()`。框架路径还会核对模式是否已登记。未启用目录并省略模式属于有效的兼容路径。结构检查失败、无有效候选、调用已取消等情况都不会启动审核。完全访问仍使用正常的资源与业务授权检查。

### 6.3 控制线程上的顺序

1. **接收完整决策。** [Decision.Use / Batch](../src/main/java/online/putl/harness/client/Decision.java) 继续只表达操作。流式响应必须完整解析，预览片段不触发审核。`Ask` 与 `Finish` 分别走原提问和验收路径。
2. **先做整批检查。** 沿用 `DUPLICATE_CALL → TOOL_LIMIT → REJECTED → NO_PROGRESS` 的现有检查顺序。只有本轮可见工具参与 `SINGLE` 组合判断。检查过后由 [ToolRun](../src/main/java/online/putl/harness/core/ToolRun.java) 按原项数预留一次额度，包括拒绝、无效和等待的位置。审核、派发和确认不重复扣原任务的工具额度。
3. **筛选与绑定。** 按原始下标核对本轮可见性、公开参数名和私有输入类型。无效输入给 `INVALID_ARGUMENTS`，隐藏或未知工具统一给 `DENIED`，均不向审核者暴露。固定宿主目标，验证 `guard`、资源 `USE` 和工具的业务准入条件。有效项使用显式材料映射，不能从截断后的可见文本重新构造命令。
4. **完成一次批量判断。** 控制线程把所有有效项按原位置组成 `ApprovalRequest`，空集合直接归并预检结果。`review` 每个有效批次最多调用一次，检查前后响应取消信号。扩展可以自行使用审核服务，不能在此处分派原业务动作或展示尚未核验的卡片。
5. **核对结果。** 结果必须来自本次请求，位置集合与有效项精确一致。重复、漏项、越界、错批、未知状态及空结果使整批失败。外部审核返回顺序可以不同，按稳定位置核对，不按工具名或展示文本配对。失败不把任何项默认为允许。
6. **决定交付方式。** 只含 `ALLOW/DENY` 时，拒绝位置产生 `DENIED` 观察，允许位置进入原调度器。存在 `PENDING` 时默认[整批等待](#72-混合批次的默认行为)，先[交接待办](#71-用一个引用交接一批操作)。包括 `ALLOW` 在内的所有位置都尚未开始业务执行。
7. **实际派发。** 在取得并发容量后，以原始目标和当前权限重新检查，不能改投另一个对象。必要的资源解析和会话操作在控制线程完成。紧邻执行时检查版本和取消信号，`Tool.Attempt.markStarted()` 仅在即将进入处理器时发生。实际读写服务在自身一致性边界再次验证业务前提。
8. **归并与继续。** 按原位置合并观察、进度索引、诊断与最早失败。只有真正返回并通过核验的读取可形成来源证据。未启动的操作不能得到成功回执。若运行继续，历史里这一批须完整，每项一条观察。待办交接结束本次运行，不把半批反馈发给下一轮模型。

### 6.4 执行层的职责分配

| 入口 | 0.4.2 实现 | 保留的行为 |
| --- | --- | --- |
| [Harness](../src/main/java/online/putl/harness/Harness.java)、[Workspace](../src/main/java/online/putl/harness/Workspace.java)、[WorkspaceContext](../src/main/java/online/putl/harness/WorkspaceContext.java) | 构建时固定目录与注册信息，动态工具在所有初始化器执行后核对 | 跨 Builder 复用不泄露用户。同名工具失败，动态依赖检查仍生效 |
| [Session](https://github.com/heysuiyi/suiyi-harness/blob/v0.4.2/src/main/java/online/putl/harness/Session.java)、[HarnessRuntime.Runner](https://github.com/heysuiyi/suiyi-harness/blob/v0.4.2/src/main/java/online/putl/harness/HarnessRuntime.java) | 单次启动状态归执行对象。`run()` 和原入口共用 Session 运行检查，模式在阶段循环外解析 | 保留会话拒绝重入、初始技能检查、`finally` 清理和多阶段共享预算。任务结束释放会话运行权，执行对象仍已使用 |
| [TurnRuntime](../src/main/java/online/putl/harness/core/port/TurnRuntime.java)、[WorkspaceTurn](../src/main/java/online/putl/harness/WorkspaceTurn.java) | 默认的 `preflight` 不填写计划，沿用逐项绑定。启用审批时，工作区实现可填写逐项计划或终止整批 | 不给既有实现新增必需方法。`AgentLoop` 不依赖模式目录或具体审批类型 |
| [ToolRegistry](../src/main/java/online/putl/harness/runtime/tool/ToolRegistry.java)、[Tool.bound](../src/main/java/online/putl/harness/runtime/tool/Tool.java) | 抽出共用的输入验证和目标固定，受控路径暂存本批有效绑定。`authorize` 仅承担业务准入，每项最多一次 | 保留 `prepare/invoke` 的同步审批语义，工具适配器类型改用 `UnaryOperator<Tool<?>>`。预检不能调用旧的交互回调两次 |
| [ResourceAdapters](../src/main/java/online/putl/harness/ResourceAdapters.java)、[StageResources](../src/main/java/online/putl/harness/StageResources.java) | 预检核对当前别名和真实引用。实际派发再取 `USE`，用原指向重新绑定操作 | 不把预检算成读取，不提前发布页面或来源。不共享易变 `Binding`，只有控制线程归并 |
| [AgentLoop](../src/main/java/online/putl/harness/core/AgentLoop.java)、[ToolBatch](../src/main/java/online/putl/harness/core/ToolBatch.java) | 额度预留后、任何 `submit` 或 `slot.execute` 之前取得整批结论。等待直接走终止路径，计划就绪复用原调度 | 保持取消排空、快速失败、串行屏障、原始顺序和每项独立的 `Attempt` |
| [Communication](../src/main/java/online/putl/harness/Communication.java)、[RunResult](../src/main/java/online/putl/harness/core/RunResult.java) | 用可选的批次交接方法返回一个引用 | 不改旧 `approve` 的默认拒绝语义，不向公开观察或诊断添加私有材料 |

**预检和最终检查要有清晰分工。** 新接入路径中的 `authorize` 必须无交互，动态可撤销部分放入 `guard`、`ResourceAdapters.permits` 及实际提交服务。预检查复用已绑定的私有输入，不重复调用可能有成本的授权逻辑。`ToolRegistry` 不能把预检结果当成永久授权。`stopOnToolFailure()` 下发现明确失败马上停止后续预检，不能为前面的项补发审批。

### 6.5 保留无需审批的执行路径

未启用目录时，直接保留原有路径，包括旧的同步授权和业务提案。完全访问模式在装配时提供已知的全放行实现，内部可省去构造审批材料、调用 `review`、分配批次审批结果和保存待办的步骤。两条路径均保留原预算、参数、角色、资源、取消与真实提交检查。

只有框架内置的完全访问实现可选用这项优化，不根据自定义 ID 名称或 `describe()` 返回的 `DIRECT` 跳过自定义 `review`。完全访问下的业务审计和幂等回执可以继续存在，不能以「先创建审批再自动批准」模拟直通。

### 6.6 谁决定是否重试

**由能判断失败原因、已有副作用和再次执行风险的组件作决定。** 模型可以决定再提出一次发布请求，能否产生新的写入由业务服务根据当前状态判断。

| 决策者 | 可以决定什么 | 边界 |
| --- | --- | --- |
| Harness | 执行对象能否启动，能否进入下一轮，是否允许派发 | 检查取消、预算、调用 ID 和循环进展。不会因为遇到冲突就重放整批工具 |
| `ModelClient` 与基础设施 | 网络或协议异常后，是否能在当前模型请求内安全重试 | 由适配器核对重发条件并遵守取消与请求预算。普通异常传出时沿用 `MODEL_FAILED`。不得重新启动任务或重复交付已消费的工具决策 |
| Agent | 根据工具反馈补齐条件、再次调用、询问用户或结束 | 每次新的工具调用都使用新 `callId`，重新经过原有权限、审批与预算检查。模型不能自行宣布上次没有写入 |
| 业务工具与服务 | 判断上次操作是否生效、本次能否提交、是否返回已有回执 | 核验主体、目标、命令和版本，按业务操作记录处理并发与未知结果。即使完全访问也要执行这些检查 |

**给模型足够的纠错信息。** 在工具已获授权、业务服务确认尚未发布且前置条件可修复时，可以沿用 [Tool.Result.conflict](../src/main/java/online/putl/harness/runtime/tool/Tool.java) 返回安全的原因。

```java
return Tool.Result.conflict("文章尚未发布，请先设置文章分类。");
```

| 工具反馈 | 0.4.1 已有行为，0.4.2 延续 |
| --- | --- |
| 显式 `CONFLICT` | 即使设置 `stopOnToolFailure()`，在没有其他终止原因且额度允许时，模型仍能重新决策。每个含显式冲突的批次消耗一次 `maxConflictReplans` 机会，默认 1 次，设置为 0 时汇总后返回 `CONFLICT` |
| 工具抛出普通执行异常 | [ToolRegistry](../src/main/java/online/putl/harness/runtime/tool/ToolRegistry.java) 将异常脱敏为 `FAILED` 和 `Tool failed`。`STOP` 结束运行并返回 `RUNTIME_FAILED`。默认 `CONTINUE` 允许模型在下一轮看到这条观察，模型无法据此推断缺少分类 |
| 执行结果未知 | 先按[业务操作标识](#73-确认请求如何继续)查证。不能拿超时或脱敏错误当作确定未生效的证据，更不能据此返回可修复的 `conflict` |

工作区或必需输入的并发变更也可能直接结束运行并返回 `CONFLICT`。上表中的冲突重决策额度只适用于工具显式返回的业务冲突。详见[现有运行协议](loop.md#返回状态与重试)。

**循环保护继续独立工作。** [AgentLoop](../src/main/java/online/putl/harness/core/AgentLoop.java) 在同一阶段内拒绝复用的 `callId`，不要求两次请求相邻。更换 ID 后仍受阶段剩余轮次和 [ToolRun](../src/main/java/online/putl/harness/core/ToolRun.java) 的工具调用额度约束。配置 `stopOnRepetition` 时只选择确定性读取工具。[RepetitionGuard](../src/main/java/online/putl/harness/core/RepetitionGuard.java) 按连续的成功结果比较调用、私有输入、版本、文本及证据，触发 `NO_PROGRESS` 时停止派发。发布是否已经生效无法由这种比较判定。

## 7 跨请求确认与业务提交

### 7.1 用一个引用交接一批操作

旧的 `Tool.Result.pause(reference)` 发生在处理器已开始之后，内部带有成功的空观察。新审批在处理器启动前完成，不能借用这一成功观察。框架复用 `RunResult.Status.NEEDS_INPUT` 和现有 `pauseReference()` 交付一个不透明的批次引用，应用以可信记录判断它对应哪种待办。

在现有 `Communication` 增加可选默认方法，旧渠道无需实现。具体持久化、通知和确认界面由宿主负责。

```java
// Communication 上的默认方法
default Optional<String> deferTools(PendingBatch batch) {
    return Optional.empty();
}

// 已经绑定身份的应用通信渠道实现
@Override
public Optional<String> deferTools(PendingBatch batch) {
    return Optional.of(inbox.saveDraftBatch(verifiedScope, batch));
}
```

1. **核对能否完整交接。** 所有待确认项和本批已放行但尚未执行的项，都要能脱离当前会话复原为具体命令。仅有工具名、临时别名、游标、私有对象引用或一句自然语言摘要不够。仍待决定的项需要不同审批人、操作范围不一致、存在未解决依赖或宿主不能接管某项时，拒绝组合并提示拆分，零业务派发。已经代审通过的项无需另一个人再审，可以与同一用户尚待确认的项一起等待。
2. **一次保存。** `PendingBatch` 为宿主提供原位置、已核验的公开调用、固定目标与版本、各项决定及必要的类型化命令快照。只有通过工具校验且由 `allowInputHandoff()` 显式授权的私有命令可交给受信宿主。普通 `withInput` 不代表同意保存私有数据。资源工具先将本轮代号解析为稳定引用。应用逐项转换为可保存的业务记录，全部就绪后才发布批次。已拒绝或无效项只保留安全状态。不得序列化整个请求、`Invocation`、回调、`Attempt`、`Session` 或任意私有对象图。
3. **先保存再激活。** 建议宿主先按可信消息键幂等保存不可执行的批次草稿，返回非空引用。控制线程先记住引用，再检查取消、输出失败与版本。应用收到 `NEEDS_INPUT` 且核对归属成功，才激活和展示清单。晚到的取消可保留引用以便核对，不能激活、代审或写入。未激活记录由宿主回收。
4. **交还控制。** 一批至多交接一次。无支持渠道或返回 `Optional.empty()` 时拒绝等待，不能自动批准或逐项回退到旧的 `approve`。存储抛错、空白引用或回执不明时停止，由宿主凭消息键查证。运行结束后可以立即关闭会话。

**清单内容由真实命令生成。** 用户看到操作、目标、基准版本、影响范围和获准展示的差异。用户提交的内容限于批次引用和具体项的决定。宿主只接受属于该批次且仍可决定的项。不能通过更换请求参数修改已审命令。若某个业务确实需要在确认时补充材料，先绑定补充内容，变化影响操作范围时重新提交确认。

**二次确认留在同一份待办内。** 例如普通模式下删除文章，用户先核对目标，再确认不可恢复的后果。宿主记录每一步、确认人、原命令和过期时间，最后一步通过后才竞争执行权。刷新页面、重复提交第一步、后来切换模式都不能跳过剩余步骤。完全访问直接走业务提交入口，不进入这套交互。

### 7.2 混合批次的默认行为

假设模型一次提出五项独立调用，其中一项无权访问。下标沿用模型原始顺序。

| 原位置 | 预检及审核 | 等待期间 | 用户提交有效选择后 |
| --- | --- | --- | --- |
| 0 | `ALLOW` | 展示为无需另选，本批尚未执行 | 复核后执行一次 |
| 1 | `PENDING` | 显示第一份修改，用户勾选 | 复核原版本后提交 |
| 2 | 权限不足 | 不进入 `review`，不提供可操作选项 | 保持拒绝 |
| 3 | `PENDING` | 显示第二份修改，用户未勾选 | 明确拒绝，零写入 |
| 4 | `DENY` | 独立审核已拒绝 | 保持拒绝，不因人工确认其他项而放行 |

`review` 只收到位置 `0、1、3、4`。按已确认的默认行为，任一有效项等待时，本批 Handler 启动数为 0。位置 0 已经放行，位置 1 由用户勾选，所以此时按钮显示「确认并提交 2 项」。用户只需对尚待确认的项作决定。清单应明确另外一项会随提交执行。「取消全部」、超时或整批失效都不执行本批任何未开始的项。没有等待项时按各自决定调度，不创建清单。

**整批等待只约束派发时点。** 等待会延后本可直接执行的操作，换来清晰的取消行为和更少的恢复分支。其范围是当前 `Decision.Batch`，不扩展到其他轮次、任务或历史待办。纯读取可放上一轮，已知需要不同确认主体或无法冻结的动作单独提出。确认后仍逐项复核，允许部分成功，不承诺整批事务。默认行为与未来是否允许替换分别讨论。

### 7.3 确认请求如何继续

```mermaid
sequenceDiagram
    participant U as 用户
    participant H as Harness
    participant A as 应用服务
    participant S as 业务存储
    H->>A: 一次交接已核验的批次
    A->>S: 幂等保存命令与待确认项
    S-->>A: 批次引用
    A-->>H: 返回私有引用
    H-->>A: NEEDS_INPUT 和引用
    A-->>U: 核对并展示一份清单
    Note over H,A: 本次运行结束，可以关闭 Session
    U->>A: 提交本批选中的项
    A->>S: 核验归属、状态、时效和原命令
    loop 每个获准项
        A->>S: 取得执行权并按原版本条件提交
        S-->>A: 回执、冲突或待核对
    end
    A-->>U: 按原始顺序展示逐项结果
```

**两条路径共用一个业务入口。** 直通路径由工具适配器调用 `edits.apply(command)`。确认请求从宿主加载相同格式的不可变命令，重新核验后调用同一方法。两边都以实际提交结果为准。已结束的 `Tool.Handler`、工作线程、进度通道、阶段别名和临时授权均不能跨请求保存或重放。业务校验必须能在新请求中独立执行。

| 标识 | 作用范围 | 不可替代的职责 |
| --- | --- | --- |
| `callId`，即 `Tool.Call.id()` | 一次工具调用，由模型适配器提供，Harness 在同一阶段内查重 | 关联工具反馈。再次提出同一动作也用新 ID。不能单独作为授权凭据或业务去重键 |
| 批内下标 | 本轮原始顺序 | 对应审核决定、进度和观察。允许多项同名工具同时出现 |
| `operationId` | 由业务服务维护，标识一项确定的业务操作 | 同一操作的不同调用可以对应同一个键。直接写入和批准后写入采用相同的幂等规则 |
| 批次引用与 `approvalId` | 宿主的一份清单和可选审批记录 | 一个引用定位多项操作，一项也可关联多次确认。完全访问无需 `approvalId` |
| `attemptId` | 业务服务的一次执行尝试 | 隔离迟到回执与后续尝试，不能替代 `operationId` |

将主体、作用域、目标、版本和命令内容与业务操作绑定。沿用同一键时核对这些条件，防止将旧批准或回执用于另一份命令。普通即时读取无需创建持久化操作记录。

| 再次出现发布调用 | 业务服务的判断 |
| --- | --- |
| 确认第一次发布未生效，原命令仍有效 | 新 `callId` 可以对应原 `operationId`。仍有权限、确认条件有效且允许再次执行时，才取得新的执行机会 |
| 已经生效，或写入后响应丢失 | 按原 `operationId` 核对记录。已完成就返回回执，仍在执行或结果不明则继续核对，避免再次提交 |
| 补分类改变了稿件版本或实际发布内容 | 核验新版本并按新命令处理，不能复用旧版本的批准。第 1.6 节的 `p1` 与 `p2` 属于同一个用户目标，具体业务操作要依据命令是否变化来区分 |
| 用户撤回后明确要求重新发布 | 当前业务状态和用户意图已变化，按新的业务操作重新检查，不按时间间隔或工具名称永久拦截 |

审批通过只满足其中一道条件。写入方仍须原子核验当前身份、委托、目标、基准版本、选区、原文与必要依赖，竞争取得本项执行权，保留可查询的业务回执。并发确认只能有一个有效提交。已知没有写入的版本不符可报告冲突。发送后超时、进程中断或回执保存失败时先核对，不能按异常类型推断写入没有发生。代理审核、业务提交和最终保存状态要分别展示。

### 7.4 三种批量行为

| 行为 | 决定因素 | 例子 |
| --- | --- | --- |
| 批量决策 | 同轮已有全部参数，调用彼此独立，预算和协议支持 | 一次提出三篇稿件的修改 |
| 批量确认 | 同一授权主体、可逐项判断、可冻结与交接 | 一张卡片核对三份差异，允许只批准两项 |
| 批量执行 | 执行模式、容量、提交服务及事务条件 | 确认一次后逐项串行提交，或由服务并行处理独立目标 |

- **保留 `SINGLE`。** 旧工具返回 `pause/complete` 仍必须独占本轮。`load_skill`、需要独占决策的操作和旧同步弹窗都遵守原规则。新批量审批发生在处理器之前，注册为 `SERIAL` 或 `PARALLEL` 的工具可进入预检。它们的 Handler 自行返回终止结果仍视为违规。
- **同稿多处修改优先合成一个业务命令。** 若三处都依据 v12，分别提交可能在第一处保存后让其余两处失效。业务可提供 `editDraft(expectedVersion, changes)`，一次核验所有原文、范围及重叠条件，按一项命令提交并生成一个版本。若需要逐处勾选，先明确定义并核验用户可选的子集，无法保证子集语义时重新生成差异。
- **前后依赖分轮。** 修改再发布、先检索再改稿、创建资源再分享，后项都依赖前项的真实结果。先取得结果和版本，再提出下一项。`SERIAL` 只规定执行顺序，不能替模型补全未知参数。宿主对已知冲突目标和重叠改动提前拦截，框架无法仅凭工具名推断业务独立性。
- **一次批准只覆盖列出的具体操作。** 授予未来同类操作一段时间的使用权属于单独的用户委托，需单独表达对象、范围、期限和撤销机制。批量确认不会生成这样的长期权限。

### 7.5 运行结果与失败语义

| 情况 | 框架或应用应交付的结果 |
| --- | --- |
| 普通澄清 `Decision.Ask` | `NEEDS_INPUT` 和问题，无待办引用。不能展示审批卡片 |
| 结构检查未通过、预算不足 | 沿用原状态，审批次数、交接次数、业务派发次数均为 0 |
| 工具未知、禁用、参数无效或无权限 | 保留原位置的 `DENIED` 或 `INVALID_ARGUMENTS`。隐藏和未知不可区分 |
| 工具业务准入抛错 | 现有 `FAILED` 与 `TOOL_AUTHORIZATION` 分类。`STOP` 阻止继续，`CONTINUE` 允许其他合格位置继续 |
| 工具明确返回可修复的前置条件冲突 | 依据[冲突重决策额度](#66-谁决定是否重试)继续决策或返回 `CONFLICT`，不会自动重放工具 |
| 工具执行抛出普通异常 | `STOP` 走 `RUNTIME_FAILED`，`CONTINUE` 允许模型处理脱敏的 `FAILED` 观察。两者都不能证明外部写入没有发生 |
| 模式 ID 未登记或无权选择 | 首次模型请求前拒绝。宿主拒绝无权选择的请求时可能没有 `RunResult`。框架收到空白或未登记的 ID 返回 `DENIED`。两者都没有本次模型用量 |
| 审批结果错配、审核回调异常 | 整批 `RUNTIME_FAILED`，原动作零派发。异常仅宿主可见。显式业务拒绝保持逐项 `DENIED` |
| 批次无法跨请求复原 | `REJECTED`，提示拆分，不创建部分待办。没有可用交接渠道时 `DENIED` |
| 批次保存成功 | `NEEDS_INPUT` 和一个私有引用。当前批次不产生虚假 `SUCCESS` 或读取证据。后续阶段不启动 |
| 交接异常、返回空白引用 | `RUNTIME_FAILED`，未取得可靠回执时按消息键查证，禁止重发写入 |
| 取消或输出失败 | 保留既有 `CANCELLED` 与 `RUNTIME_FAILED / OUTPUT` 优先级，停止新派发并等待已启动项退出。已有引用只用于核对 |
| 用户确认后撤权、过期或版本变化 | 在应用侧返回逐项拒绝、过期或冲突，不覆盖当前版本。迟到的批准无效 |
| 执行中断、可能已生效 | 记录结果待核对，查询业务回执。不会自动重跑整批或借用其他项的批准 |

诊断沿用 `RunEvent.ToolFinished` 的原始位置和 `NOT_STARTED / RETURNED / UNCERTAIN`。新等待路径在 `TOOLS` 级别记录各位置未启动，等待项的观察状态为空，已知拒绝可带相应状态。`LIFECYCLE` 继续只报告阶段起止。旧工具成功返回 `pause` 仍表示处理器已经返回。`RunResult.committedVersion()` 属于阶段成果，文章版本由业务回执给出。

## 8 用独立的 Agent 验证扩展能力

[现有写作示例](../examples/agents/README.md) 已经演示独立审核会话、委托、撤权和迟到意见。0.4.2 在 `examples/agents` 用公开接口注册了 `agent-review`，核心不导入审核模型、不预置 `ASSISTED` 分支。应用也可使用相同接口实现企业审批。

```java
// 示例层的简化写法，reviewer 管理打开独立会话、审核与结果验收。
final class AgentApproval implements Approval {
    private final DelegatedReviewer reviewer;

    AgentApproval(DelegatedReviewer reviewer) {
        this.reviewer = reviewer;
    }

    @Override public ApprovalHint describe(ApprovalTool tool) {
        return switch (tool.risk()) {
            case LOW -> ApprovalHint.DIRECT;
            case NORMAL -> ApprovalHint.CONDITIONAL;
            case HIGH -> ApprovalHint.HUMAN;
        };
    }

    @Override public ApprovalResult review(ApprovalRequest request) {
        return reviewer.evaluate(request);
    }
}
```

示例中的 `DelegatedReviewer` 是应用适配器。它封装 [ApprovalAgent](../examples/agents/src/main/java/online/putl/example/agents/ApprovalAgent.java) 的 `review(material)` 受限审核入口，与独立文章审稿的 `ReviewAgent` 分开。`evaluate` 的实现应满足以下规则。

1. 直接项不调用模型。只筛选委托仍有效、内容与版本匹配、允许向审核渠道外发的项。示例沿用「以经」改为「已经」的精确委托。高风险或委托未覆盖但用户本人仍有权执行的项返回 `PENDING`。
2. 为代审创建独立会话、预算和取消信号。只给必要的用户要求、差异、版本和委托范围，按数据处理。无工具、无写作历史、无凭据、无审批号、无聊天消息输出能力。审核任务不能再次委派自身。
3. 多项材料可在协议、预算和隔离要求允许时合并审核。逐项核对返回的对应关系和结构化意见。只接受已完成且通过验收的明确结果。模型预览、自由文本、流片段和诊断均无批准效力。
4. 明确通过映射为 `ALLOW`，明确拒绝映射为 `DENY`。无法判断或审核服务不可用时，仅在用户本人仍能确认且允许转人工时返回 `PENDING`。取消、撤权、失效或明确拒绝不得转成通过。代审超时转人工后，迟到意见不能覆盖后续决定。
5. 同步代审占用当前运行的控制线程，应有时限并响应取消。长耗时或异步代审先交接待办，由策略明确标注处理渠道，宿主核验委托后再启动独立审核。不能只凭 `agent-review` 模式 ID 把所有等待项重新交给 Agent。沿用 [ProposalService](../examples/agents/src/main/java/online/putl/example/agents/ProposalService.java) 中的审核权竞争与回执核对，每项只选择一条代审路径，不能在 `review` 和待办服务各审一次。

写作 Agent 只看自己获准接收的结果，审核意见更新操作状态。审核模型和写作模型分别记录真实调用次数、用量与耗时。需要任务总限额时由宿主合并计量。无改稿请求时，即使选择智能审批也不会产生审核模型调用。

## 9 兼容与迁移

### 9.1 0.4.1 调用方

| 现有接入 | 升级行为与迁移方式 |
| --- | --- |
| 纯问答、旧工具、旧 `runtime(plan)`、`@Agent` 配合技能 | 无模式目录时，模型请求、默认预算、线程创建、工作区和会话语义均不变。旧应用不会自动获得完全访问 |
| `session.run(task)`、`session.run(task, initialSkills)` | 原代码继续使用。需要为某次调用指定模式才引入 `session.newRun(task).approvalMode(modeId).run()`。已有初始技能可使用 `.skills("proofread")` 一同声明，保留原有效性检查 |
| 保存用户偏好的客户端 | 产品按原有作用域读取偏好，发送前核验并显式传入最终模式。比较「同会话不再传」和「新会话再次传」两条路径，结果应由本次请求决定 |
| [同步授权](../examples/Approval.java) | 原路径继续在 `Tool.authorize` 内调用 `Communication.approve`，未绑定渠道默认拒绝。迁移时把本人确认移到选定策略，旧回调只做权限检查 |
| [跨请求提案](../examples/Proposal.java) | 原工具继续可用 `Tool.Result.pause`。改为执行前审批时，把生成命令、持久化待办、实际提交拆开。保留原业务工具名，移除同一动作的旧弹窗和提案处理器 |
| [资源与确认](../examples/inspection/src/main/java/online/putl/example/ConfirmedUpdate.java) | 保留权限核验、固定的 `ResourceRef`、取消后的对账和幂等提交，不能用会话临时代号恢复操作 |
| 自定义 `TurnRuntime` 和底层 `ToolRegistry.invoke` | 旧调用保留原签名和行为。独立直接调用注册表无法取得 Harness 的任务选择，不能把它当成带审批的宿主入口。所有通过启用目录的 Harness 派发的普通、私有、资源和流式工具共用整批判断 |
| `examples/agents` 中的 `MANUAL / ASSISTED / READ_ONLY` | 前两者映射到 `manual`、`agent-review`。`READ_ONLY` 仍由工作区禁用写入并在派发时复核。只读是能力范围，完全访问不能重新注册被移除的工具 |

**工具创建 API 有不兼容变更。** [0.4.1](progress-0.4.1.md#构建与兼容性) 中的公开构造器和 `Tool.responding` 统一迁移到 `Tool.of`。原四参数构造器改为 `Tool.of(...).withMode(mode)`。保留 `Tool.bound`，命令类型只声明一次。`Tool` 由 record 变为私有构造的不可变泛型类，防止普通处理器被随意标成 `Tool<EditCommand>`。值比较仍使用原四个组成部分。依赖旧构造器、旧工厂或 record 反射的调用方必须调整并重新编译。详见[迁移清单](release-0.4.2.md#从-041-升级)。

**迁移单位是一个可独立装配的业务入口。** 同一动作只允许一条交互路径。框架无法从任意 Java 谓词中识别它是否会弹窗，迁移时必须盘点工具授权、处理器、静态提示、业务服务和前端五处。先在新入口验证两种内置模式，再逐步替换旧装配。原有未完成待办按原协议收尾，不能被新模式批量放行。

### 9.2 用 Chat Book 验证实际边界

[历史接入反馈](integration-feedback/chat-book-cloud.md)记录了跨请求确认、私有输入和结果交付的需求。[0.4.1 的迁移分析](design-0.4.1.md#82-用-chat-book-验证迁移)引用的是更早的消费端版本。本次另核对了本地 `chat-book-cloud`，其 `chat-book-cloud-dependencies/pom.xml` 已指向 `0.4.1`。消费端 HEAD 为 `2b47c86f4b0fe02717e716f0ddba41d00f7ef9c2`。以下观察包含该工作树中尚未提交的 `ChatAgent`、`WritingWorkspace` 和新增 `WritingModules`，不能将这些文件的当前内容全部归于该提交。

| 消费端位置与现状 | 0.4.2 建议与验证重点 |
| --- | --- |
| `harness/HarnessRun.execute` 当前接收字符串并执行 `session.run(task)`，每次打开新会话 | 产品层读取并核验本次选择。沿用字符串任务含义，在需要传模式的路径使用 `session.newRun(new TaskRequest(task)).approvalMode(modeId).run()`。不能靠复用 Session 延续对话偏好 |
| `harness/WritingModules.PROPOSALS` 遍历 `WritingTool` 统一绑定 `session.requestApproval` | 把读计划、改稿、审稿、发布等放回各业务模块，保留按本轮资源状态控制可见性。为真实操作注册执行入口和风险，登记时不再要求提供 `actions.propose()` 才能使用操作 |
| `harness/WritingWorkspace.decide / requestApproval / proposal` 生成固定调用 ID、保存本次提案并核对引用 | 适配器负责把完整响应转为 `Use/Batch`，批内每项有独立调用 ID 与私有输入。交接和查证归通信渠道与业务服务。保留目标变化检查、同版摘录和检索后只能续答的约束 |
| `client/task/DiscussionChatTask.examples`、`WritingModules.READ_INSTRUCTIONS`、`WritingTool.description` 包含固定的确认提示 | 让写作模型稳定表达动作意图，依据本轮提示说明是否等待。检查 `HarnessRun.instructions` 的实际外发内容、预览流和前端卡片。完全访问无「请确认」和第二次弹窗 |
| `harness/ChatAgent.Exchange` 使用 2 轮、0 次冲突重决策、16,384 码元、`STOP`，等待结果只携带一份 `DraftProposal` | 现有单调用协议和默认每轮 1 项不会自动变成批量协议。接入时同时改响应解析、用量元数据、待办列表、单轮上限和工具总额。未升级的客户端保留单项 |
| `harness/ChatAgent.Exchange.run` 在检查运行状态前按 `result.metadata(Call.class)` 汇总用量，缺失时抛错 | 在迁移测试中覆盖模式无效时的 `DENIED`。该路径没有模型调用和用量记录，不能误报为「未取得模型调用记录」。真正调用过模型时仍需核对用量 |
| `tool/ToolExecutor.propose / decide`、`WorkspaceToolActions.bind / execute` | 复用已验证的命令准备与提交逻辑。即时执行和晚些时候确认都走同一个业务方法，不能把即时执行包装为虚构的审批记录 |
| `tool/DraftTools`、`PlanTools`、`ArticleTools` 有路径用 `approvalId` 关联业务操作或回执 | 为业务命令提供独立 `operationId`。旧记录保持原键的查询能力。迁移时逐个核验精确修改、计划保存、发布与删除的去重、恢复及版本语义 |
| `tool/ToolApprovalService` 管理等待、二次确认、执行竞争和回执 | 保留普通模式的真实确认与审计。梳理远程调用抛错后重新开放执行权的情形，区分明确未提交和结果未知。完全访问走无需审批记录的业务执行路径 |
| `api/http/ToolApprovalController` 的确认请求还能传项目文件 | 项目材料若影响改稿内容，必须固定用户实际选定的文件与版本后再决定，或把选材作为前一步。禁止把对原提案的通过迁移到变化后的材料 |

**核对实际轮次。** `ChatAgent` 读稿和改稿恰好占满两轮。若直通后的工具只返回 `next`，原循环没有第三轮生成总结，可能出现业务已写入而运行结果为 `TURN_LIMIT`。单项最终结果可按已有 `SINGLE + complete` 语义交付，或者预留后续决策轮次。多项工具不放宽 `complete` 约束，应提供足够的总结预算。应用始终以业务回执展示已生效的写入，不能因轮次耗尽重试。

**核对冲突发生在哪一步。** 当前 `ChatAgent.Exchange` 的 `maxConflictReplans(0)` 会让显式工具冲突在汇总后结束运行。实际的审批后发布还可能在原运行结束后才失败，这时应由业务服务核对回执。第 1.6 节是独立入口的五轮示例，不代表现有 Chat Book 已经能在同一任务内自动补分类和重新提交。

**核对消费端能力。** 当前写作入口按一篇稿件绑定目标。先用它核对同一命令的直接执行、等待和切换偏好。第一章的三篇稿件示例应在支持多目标的独立工作区验证，不能据此声称现有 Chat Book 已支持跨稿批量改写。

## 10 实施顺序与成本

### 10.1 建议分步交付

| 顺序 | 交付内容 | 进入下一步前的证据 |
| --- | --- | --- |
| 1 | 固定基线与兼容边界 | 记录旧请求选材、额度、回调次数和 JAR 接口。覆盖[目标切换](../src/test/java/online/putl/harness/ToolTargetTest.java)、[私有参数](../src/test/java/online/putl/harness/BoundToolTest.java)和[暂停](../src/test/java/online/putl/harness/ToolOutcomeTest.java) |
| 2 | 执行对象、目录和注册信息 | 普通 Java 验证原 `run` 入口、`newRun` 按需配置与单次启动、列举、多会话隔离。对照[技能清理与忙碌会话](../src/test/java/online/putl/harness/SessionSkillsTest.java)，确认未引入跨任务状态 |
| 3 | 提示与执行前判断 | 以单项和批量共用的有效项列表驱动判断。覆盖完全访问、拒绝、空集合、错误结果、预算和外发检查 |
| 4 | 等待、确认与调度 | 用内存宿主验证一份清单、部分批准、取消和重复请求。复跑[批次](../src/test/java/online/putl/harness/BatchDecisionTest.java)、[调度](../src/test/java/online/putl/harness/ToolSchedulingTest.java)和[取消](../src/test/java/online/putl/harness/BatchCancellationTest.java) |
| 5 | 独立扩展示例与消费端核对 | 用纯 Java 实现代审，比较同一操作的三条路径。独立验证 Chat Book 接入约束，外部仓库不成为核心编译或测试依赖 |
| 6 | 发布前复核 | 用旧 JAR 编译的示例加载候选 JAR，再重新编译运行。核对 `javap`、`jdeps`、测试计数和实测开销。完成后再写进度与发布文档 |

建议实现时先打通「同一工具、同一命令、同一提交服务」的直接执行和人工确认两条路径，然后加入混合批次与代审。若第一步必须伪造审批号才能写入，应先修复业务边界。不要为适配历史依赖让所有工具承担审批成本。

### 10.2 度量与优化

设模式数为 `m`、本轮可见工具数为 `v`、批次调用数为 `n`。目录构建与公开列表生成一次，时间和空间均为 `O(m)`。按 ID 查找平均 `O(1)`，一次任务只解析一次。提示按可见工具线性生成。有效项、决定和原始位置用索引对应，新增的控制数据为 `O(n)`，不重复复制长正文。此估计不包含外部模型、资源服务、自定义回调和业务命令的成本。

**复用当轮可见工具索引。** `AgentLoop.dispatch` 为组合检查建立的工具索引同时供整批预检只读查询。受控路径按原位置保存已校验输入，后续派发不再逐项扫描 `request.tools()`。本轮可见性查询平均总计 `O(v + n)`。最终动态目标和 `USE` 检查仍按项执行。该索引不跨轮复用。

| 对照组 | 需要记录的指标 | 判定方法 |
| --- | --- | --- |
| 0.4.1 与禁用新机制 | 模型请求、诊断、已选块、线程与工具回调数 | 无空提示、额外模型请求、审核回调或新后台线程 |
| 完全访问与普通直通 | 预检耗时、提示字符数、实际渠道 token、待办和审核调用数 | 审批记录和审核模型调用为 0。单独统计一次短提示的成本 |
| 1、3、8 项工具，分别设置并发度 1、2、4 | 提议轮次、审核次数、确认次数、吞吐、排队及派发延迟 | 分别比较批量决策和并发带来的收益，不把调用次数下降当成已测延迟下降 |
| 普通审批与自定义代审 | 写作和审核各自的用量、等待时间、确认后成功率、重复写入数 | 同一操作至多一次有效提交。独立记录外部等待和本地执行时间 |

用确定性模型和计数器核对逻辑，再对同一工作负载预热并重复采样，记录样本量、中位数和第 95 百分位。模型请求超过预算、长参数和拒绝路径也要纳入。只记录状态、位置、计数和耗时，不记录正文、令牌、原始参数或审批键。未测量前不承诺固定的性能提升。

### 10.3 发布场景的基线验证

用本地 `target/suiyi-harness-0.4.1.jar`、确定性 `ModelClient` 和内存中的模拟业务服务复跑。使用现有 `session.run(task)`，设置 `maxTurns(5)`、`maxToolCalls(4)`，只给读取工具配置 `stopOnRepetition(2, Set.of("read"))`。每行独立开始，表中次数由模型入口、发布处理器、模拟发布提交点分别计数。没有请求真实模型或发布真实文章。

| 模拟条件 | 冲突额度 | 失败策略 | 模型决策 | 发布调用 | 发布生效 | 最终状态 |
| --- | ---: | --- | ---: | ---: | ---: | --- |
| 缺少分类，补齐后用新调用 ID 发布 | 1 | `STOP` | 5 | 2 | 1 | `COMPLETED` |
| 缺少分类，没有冲突重决策额度 | 0 | `STOP` | 2 | 1 | 0 | `CONFLICT` |
| 补齐分类后复用第一次发布的调用 ID | 1 | `STOP` | 4 | 1 | 0 | `DUPLICATE_CALL` |
| 发布工具在写入前抛出异常 | 1 | `STOP` | 2 | 1 | 0 | `RUNTIME_FAILED` |
| 同样的异常，模拟模型得到脱敏反馈后选择提问 | 1 | `CONTINUE` | 3 | 1 | 0 | `NEEDS_INPUT` |
| 确认未写入且条件已允许重试，下一轮立即再次发布 | 1 | `STOP` | 4 | 2 | 1 | `COMPLETED` |
| 模拟写入后响应丢失，隔一次读取再调用，服务查得原回执 | 1 | `CONTINUE` | 5 | 2 | 1 | `COMPLETED` |

第三行中，分类设置已经执行，`DUPLICATE_CALL` 只拦住第二次发布。第五行的提问来自模拟模型的 `Decision.Ask`。最后一行只模拟单个业务操作，由模拟服务识别已有写入并返回原回执，未测试真实数据库并发或跨进程恢复。另在同一 Session 中连续发起两次独立任务，每次都在第三次决策时触发 `NO_PROGRESS`，读取工具各执行两次。

以上实测覆盖 0.4.1 已有循环及反馈语义。0.4.2 通过[发布重试测试](../src/test/java/online/putl/harness/PublicationRetryTest.java)在单次启动、完全访问下复跑上述七组场景。其他路径见[实现记录](progress-0.4.2.md)。

## 11 验收标准

以下为验收目标。框架测试使用确定性普通与流式模型，示例测试使用可控的审核者、时钟、屏障、内存命令存储和回执计数器。真实跨进程提交由应用单独验证。已验证范围和剩余边界见[实现记录](progress-0.4.2.md)。

优先用第一章的完整用例评审。按需调用对应 01、06、31、32，偏好与当前任务分离对应 04、05、33、34，混合批次的默认等待对应 15 至 18、23、35。用例 36 单独核对现有消费端在零模型调用时的表现。 任务启动与发布重试对应 37 至 43，[基线验证](#103-发布场景的基线验证)提供已有行为的对照。

| 编号 | 场景 | 必须观察到的结果 |
| --- | --- | --- |
| 01 | 原纯问答、旧 `runtime(plan)` 和 0.4.1 技能示例 | 无新配置时工具、指令、模型次数、预算、结果与旧版本一致 |
| 02 | 注册内置模式和两个自定义模式，复用一个实现 | 按登记顺序列出公开描述，名称可变，ID 唯一。前端拿不到实现或私有输入 |
| 03 | 重复 ID、无效默认项、漏登静态或动态风险 | 对应构建或打开阶段报错，模型、审核和实际派发次数均为 0 |
| 04 | 缺省、显式空白、未知、未获准或已下线模式 | 缺省使用有效默认项。其他情况拒绝，不能退到完全访问 |
| 05 | 两个用户并发选择不同模式，同一会话连续切换模式 | 选择、提示、审核材料和待办相互隔离。忙碌会话不能重入 |
| 06 | 多阶段任务、更换模型、激活技能、任务取消后重新运行 | 阶段间保持本次选择，技能不提升权限。新任务无残留 |
| 07 | 完全访问执行高风险删除或发布 | 真实业务入口调用一次，审批单、审核模型、确认卡片和二次确认均为 0 |
| 08 | 完全访问但资源无权、只读消息或目标已变化 | 拒绝或明确冲突，零越权写入。不能通过模型文字打开新能力 |
| 09 | 默认模式下只提问、读取、普通修改 | 提问不审核，低风险读取免确认，普通修改仅进入一次本人确认 |
| 10 | 目录中含隐藏、动态禁用和条件判断的工具 | 模型只看到可见项，条件不明显示 `CONDITIONAL`。多次生成提示无待办和审核调用 |
| 11 | 文本、原生及流式适配器，估算和发送分别抓取请求 | 提示只出现一次且与模式一致。超预算时零次该轮模型调用。流未完成不派发 |
| 12 | 重复 ID、额度不足、混入 `SINGLE`、触发重复保护 | 延续检查优先级，零次审核、零交接、零派发 |
| 13 | 批内混入未知、隐藏、非法私有参数或无权资源 | 排除相应位置。其余候选保留原下标。不能泄露隐藏名称或以无效参数申请待办 |
| 14 | 同名工具独立目标，返回乱序、缺项、重复或错批 | 合法乱序能精确对应，错配整批失败且不交接、不执行 |
| 15 | 三项独立修改均需本人确认 | 两轮可提出三读三改，预留六项额度。一张三项清单、一个引用、确认前零写入 |
| 16 | 部分批准、二次确认、全部取消、超时、跨用户伪造确认 | 最后一步通过才执行获准的原命令，其余零写入。禁止替换内容、用户、目标或版本 |
| 17 | 第 7.2 节混合批次按默认规则处理 | 交接时本批所有 Handler 的启动次数均为 0。提交选择后只尝试第 0、1 项，取消全部则本批都不执行 |
| 18 | 暂存命令不可复原、渠道缺失或保存返回空白引用 | 分别拒绝组合、拒绝等待或报告失败，零部分派发，无虚假成功 |
| 19 | `Ask`、旧工具 `pause`、新批次 `PENDING` | 三条路径能依状态、私有引用与宿主记录区分。只有旧 `pause` 已进入处理器 |
| 20 | 交接后取消、渠道断开、用户撤权 | 保留可用引用供核对，未激活草稿不能执行，无自动代审或盲目重试 |
| 21 | 审批时换稿、并发排队时撤权、`SEND` 被撤销 | 旧批准不能转移，排队项不启动，受限历史不再发给模型 |
| 22 | 已关闭原会话后并发确认同一项，业务已提交但响应丢失 | 使用相同业务键核对原回执，至多提交一次，不恢复旧循环 |
| 23 | 仅一项写入冲突，其他项部分成功 | 按原位置呈现成功、拒绝和冲突，不重跑整批，不误用成果版本 |
| 24 | 同稿多处修改、修改后发布、先搜索再写入 | 同版变更可由业务聚合，后项依赖未知结果时分轮，不预批未来参数 |
| 25 | 有效代审、未知意见、明确拒绝和超时后的迟到通过 | 仅允许委托内的明确通过。存疑按约定转人工，拒绝和迟到意见均不触发写入 |
| 26 | 审核渠道企图获取写作历史、开启工具或递归代审 | 只收到获准材料，工具为零，不进入递归，聊天仍只有写作助手 |
| 27 | 串并行混排、取消、输出失败、监听器异常和旧式终止结果 | 屏障、并发上限、排空、错误优先级与违规检测保持原语义。通知不能改变授权 |
| 28 | 长私有输入、审批号、业务 ID 与内部异常 | 不进入写作模型、公开观察、轨迹、普通诊断和默认字符串表示 |
| 29 | 真实适配器按两轮调用，分别测直接提交和等待 | 预览、交付状态和业务回执一致。没有伪造的审批 ID、隐式第三轮或工具成功假象 |
| 30 | 独立 Java 示例迁移工具工厂并重新编译，新增审核模式 | 只新增实现并注册，无需改核心、Agent、Workspace 和工具。核心保持 Java 17 与 `java.base`，无 Spring 依赖 |
| 31 | 同一装配下分别调用原 `run(task)`、只选模式、只配技能、同时选择二者 | 四条路径均可单独表达，无需无关占位参数。只改模式不激活技能，只选技能不改变入口默认模式 |
| 32 | 只创建并配置 `newRun(task)`，暂不执行。另一次普通任务使用相同 Session | 配置动作不请求模型、不扣额度、不占用运行权、不向普通任务泄露选择。真正执行时仍校验会话状态和技能依赖 |
| 33 | 第 1.4 节连续发送。第一次完全访问，第二次重开会话显式传入，第三次复用会话但省略模式 | 前两次均无需审批，第三次回到 `manual`。逐次核对模型提示、审批记录数与业务写入，确认三者一致 |
| 34 | 上一任务有待办，后来改成完全访问，或产品撤销原委托 | 单纯切换不批准旧待办。委托撤销后不得凭历史意见自动提交。新的任务独立核验 |
| 35 | 第 1.3 节两篇稿件，一篇获代审通过，一篇待本人确认 | 清单出现时均未保存。取消则两篇均无写入。若确认后只有一篇版本仍匹配，只保存该篇，另一篇报告冲突 |
| 36 | 宿主拦截无权选择的模式，另测框架收到未知 ID | 均无模型请求、审批和写入。框架拒绝时返回 `DENIED`。消费端不要求这一轮必须带模型用量，也不伪造零用量的模型记录 |
| 37 | 同一个执行对象先后调用两次 `run()`，分别覆盖首次完成、失败、取消、等待与启动异常 | 第二次均在请求模型之前被拒绝，不新增审批、工具调用或额度消耗。间隔时间不改变结果 |
| 38 | 两个线程同时启动同一个执行对象，随后在空闲 Session 中创建新的执行对象 | 旧对象最多启动一次，被拒绝的调用不能干扰正在执行的任务。新对象可独立运行，旧对象仍不可复用 |
| 39 | `STOP` 下发布明确未生效，分别允许一次或零次冲突重决策 | 有额度时按第 1.6 节完成，发布调用两次、生效一次。零额度时第二轮结束，发布未生效 |
| 40 | 相同工具连续重试、间隔补充信息后重试、复用旧 `callId` | 前两种使用新 ID 并重新经过授权和预算检查。旧 ID 即使不连续也触发 `DUPLICATE_CALL`，重复项未派发 |
| 41 | 同一工具抛错，分别使用 `STOP` 和 `CONTINUE` | 前者停止，后者允许下一轮决策。模型只看到脱敏结果。由模拟模型主动提问时才得到该场景的 `NEEDS_INPUT` |
| 42 | 发布响应丢失、同一业务操作换调用 ID、新版本发布、撤回后再发布 | 同一操作核对原回执，结果未知不盲写。新命令独立核验，旧批准不转移。由业务服务统计实际提交次数 |
| 43 | 模型适配器处理可安全重发的请求，另测异常直接传出 | 适配器不重放已派发的工具或整个任务。普通模型异常传出时返回 `MODEL_FAILED`，不会自动开始第二次运行 |
| 44 | 普通工具两种处理器、绑定工具、错误材料函数和错误的 `withInput` | 编译器拒绝错配的材料函数。运行时在授权和送审之前拦截错误命令 |
| 45 | 分别启用审核材料、原命令交接、同时开启和均不开启 | 仅授权的接收方可取得相应数据。等待中的命令没有交接许可时整批拒绝，完全访问下不生成审核材料 |
