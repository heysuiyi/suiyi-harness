# suiyi-harness 开发指南

[0.5.0 发布说明与升级指南](release-0.5.0.md) · [安装与快速开始](../README.md) · [模型接入](model.md) · [执行循环](loop.md) · [会话历史](history.md) · [工作区](workspace.md)

## 按任务查找

| 需求 | 开发入口 | 示例 |
| --- | --- | --- |
| 发送一次模型请求，处理增量和最终消息 | [ModelClient、模型目录和适配器](model.md) | [两轮模型协议](../examples/model/Generate.java) |
| 让模型调用业务工具，按任务选模型 | [运行入口与拦截器](loop.md#选择运行入口)、[结构化参数](loop.md#公开参数与私有输入) | [终端编程助手](../examples/coding-assistant/README.md) |
| 持续会话、分支、摘要和跨进程恢复 | [Conversation 与 JSONL](history.md) | [继续写作](../examples/model/ContinueWriting.java) |
| 复用 Agent、技能和工作区模块 | [按任务激活技能](workspace.md#按任务激活技能) | [写作与审稿](../examples/agents/README.md) |
| 选择资源、追问、校验历史权限 | [追问与资源范围](workspace.md#追问与资源范围) | [多选摘录](../examples/workspace/README.md) |
| 执行前确认，提交后按需继续 | [审批与恢复](loop.md#执行前审批) | [恢复改稿任务](../examples/model/ResumeWriting.java) |

## 从打开工作区到任务完成

```java
var harness = Harness.builder()
        .model(client)
        .workspace(workspace)
        .build();

try (var space = harness.openWorkspace(workspaceId, verifiedScope);
     var chat = space.conversation(store)) {
    var task = new TaskRequest("总结当前选中的章节", List.of(selected), WorkspaceFocus.EMPTY);
    var result = chat.prompt(task)
            .onText(System.out::print)
            .result();
}
```

应用先验证访问范围，选择该用户在这个工作区中的私有会话存储。上例的 `selected` 是用户指定的资源引用，见 [TaskRequest](workspace.md#如何选择入口)。无需资源提供者时可以直接使用 `harness.conversation(store)`。一次性任务使用 `harness.run(task).result()`。

1. `HarnessBuilder` 组合模型、Agent、工具策略和工作区定义。每个会话单独绑定资源、技能和通信渠道。
2. `Conversation` 取得写入权，选择当前分支与允许发送的上下文。每次提交共用一份轮次、工具和冲突重决策额度。
3. `AgentLoop` 按阶段生成请求，执行授权与预算检查，再使用 `ModelClient` 或宿主 `DecisionSource` 决策。工具结果按原调用顺序交回循环。
4. 审批等待会结束本次 Call 并释放写入权。完成任务时检查验收条件，按角色权限提交阶段成果。显式的 `AgentPlan` 通过这些成果交接。
5. 关闭会话释放会话资源，已提交的历史留在存储中。所有会话和资源访问结束后关闭工作区句柄。

## Pi、Java 和 Spring 的分工

以「把 greeting.txt 中的 hello 改成 hi，提交前让我确认」为例。应用只调用 `chat.prompt(text).onText(out::print).result()`。模型读取当前内容后发起编辑。运行时校验工具可见性、参数和权限，准备不可变修改命令。审批策略得到预览，用户同意后处理器用原命令比对文件并提交。审批过程中若有人改过文件，模型收到冲突结果，随后可以重新读取。拒绝的调用也有一条配对的工具结果。

| 参考实现 | Java 中负责该行为的模块 | 关键约束 |
| --- | --- | --- |
| Pi [模型协议](https://github.com/earendil-works/pi/blob/v1.12.0/packages/ai/src/types.ts) 与 [事件流](https://github.com/earendil-works/pi/blob/v1.12.0/packages/ai/src/utils/event-stream.ts) | [ModelClient](../src/main/java/online/putl/harness/model/ModelClient.java)、[Call](../src/main/java/online/putl/harness/call/Call.java) | 模型适配器只处理一次请求。监听增量和读取最终结果共享一次执行 |
| Pi [Agent 循环](https://github.com/earendil-works/pi/blob/v1.12.0/packages/agent/src/agent-loop.ts) | [AgentLoop](../src/main/java/online/putl/harness/core/AgentLoop.java)、[ModelTurnDriver](../src/main/java/online/putl/harness/core/ModelTurnDriver.java) | 循环处理工具批次、补充输入、追问和终止。协议转换集中在每次运行独有的驱动中 |
| Pi [持续会话](https://github.com/earendil-works/pi/blob/v1.12.0/packages/coding-agent/src/core/agent-session.ts) 与 [历史管理](https://github.com/earendil-works/pi/blob/v1.12.0/packages/coding-agent/src/core/session-manager.ts) | [Conversation](../src/main/java/online/putl/harness/Conversation.java)、[ConversationStore](../src/main/java/online/putl/harness/ConversationStore.java) | 日志保存原始消息，当前分支、摘要、授权和预算共同决定下次发送的内容。JSONL 使用本项目的记录格式 |
| Spring [依赖注入](https://docs.spring.io/spring-framework/reference/core/beans/dependencies/factory-collaborators.html) 和 [Java 配置](https://docs.spring.io/spring-framework/reference/core/beans/java/bean-annotation.html) | [HarnessBuilder](../src/main/java/online/putl/harness/HarnessBuilder.java)、[编程助手配置](../examples/coding-assistant/src/main/java/online/putl/example/coding/CodingAssistant.java) | 核心提供接口和默认实现。应用通过构造参数与 Bean 方法注入模型、工作区和审批策略，运行时不查找容器 |

### 扩展点和生命周期

- **应用级**　共享 `Harness`、`ModelClient`、`Workspace` 定义和无状态策略。自定义协议实现 `ModelAdapter`。切换模型用 `ModelCatalog`，按提交覆盖路由。
- **会话级**　应用按已核验的用户和资源范围选择存储，再打开 `Conversation`。刚进入模型请求的历史仍须通过全量请求授权。窗口中的展示、折叠和隐藏由应用控制。
- **调用级**　每次 `prompt` 或 `resume` 获得独立的 `RunCall`，由框架控制循环、取消和预算。使用 `AgentInterceptor` 定制请求或追加追问。
- **工具级**　使用 `ToolExecutionPolicy` 反复校验当前授权，使用 `Approval` 实施批量审核。[文件工具](../examples/coding-assistant/src/main/java/online/putl/example/coding/CodingTools.java) 通过 `Tool.prepared` 固定待审命令。审批通过后复核权限和版本。外部服务负责提交事务和幂等回执。

[终端示例](../examples/coding-assistant/README.md) 覆盖日常编程路径。终端使用行式交互，摘要由用户提供。Pi 的全屏界面、扩展包、会话文件格式和完整模型目录不在本示例的实现范围内。

## 代码边界

| 位置 | 职责 |
| --- | --- |
| [Harness](../src/main/java/online/putl/harness/Harness.java)、[Conversation](../src/main/java/online/putl/harness/Conversation.java) | 创建与关闭会话，限制同一会话内并发运行 |
| [配置](../src/main/java/online/putl/harness/config/)、[WorkspaceModule](../src/main/java/online/putl/harness/module/WorkspaceModule.java)、[TurnBudget](../src/main/java/online/putl/harness/client/TurnBudget.java) | 分别负责配置合并与默认值、可复用的工作区声明、每次决策前的额度快照 |
| [资源契约](../src/main/java/online/putl/harness/resource/)、[OpenWorkspace](../src/main/java/online/putl/harness/OpenWorkspace.java)、[ResourceDirectory](../src/main/java/online/putl/harness/ResourceDirectory.java) | 管理提供者生命周期，按工作区和用途校验引用及授权 |
| [TaskRequest](../src/main/java/online/putl/harness/TaskRequest.java)、[StageResources](../src/main/java/online/putl/harness/StageResources.java)、[ResourceAdapters](../src/main/java/online/putl/harness/ResourceAdapters.java) | 固定消息目标，生成阶段内代号，绑定工具并核验最终来源 |
| [Workspace](../src/main/java/online/putl/harness/Workspace.java)、[WorkspaceContext](../src/main/java/online/putl/harness/WorkspaceContext.java) | 定义和绑定资源、工具、通信与订阅。按 [Role](../src/main/java/online/putl/harness/Role.java) 保存读取记录 |
| [WorkspaceView](../src/main/java/online/putl/harness/WorkspaceView.java)、[WorkspaceTurn](../src/main/java/online/putl/harness/WorkspaceTurn.java) | 采集本轮环境，固定决策依据，执行前复核工具开关与目标 |
| [AgentPlan](../src/main/java/online/putl/harness/AgentPlan.java)、[DefaultAgentRuntime](../src/main/java/online/putl/harness/DefaultAgentRuntime.java) | 应用声明阶段和验收条件，运行时分配剩余额度，处理交接与审批暂停 |
| [ArtifactStore](../src/main/java/online/putl/harness/ArtifactStore.java) | 只保存一次任务内的阶段成果，按角色检查读写权限与提交版本 |
| [AgentLoop](../src/main/java/online/putl/harness/core/AgentLoop.java) | 依赖 [TurnRuntime](../src/main/java/online/putl/harness/core/port/TurnRuntime.java)、[ModelClient](../src/main/java/online/putl/harness/model/ModelClient.java) 或 [DecisionSource](../src/main/java/online/putl/harness/client/DecisionSource.java)，推进决策、调用与验收 |
| [ToolRun](../src/main/java/online/putl/harness/core/ToolRun.java)、[ToolScheduler](../src/main/java/online/putl/harness/core/ToolScheduler.java)、[ToolBatch](../src/main/java/online/putl/harness/core/ToolBatch.java) | 分别管理运行内共享的额度和线程池、按位置识别并行组与串行屏障、执行一次决策并按位置汇总 |
| [ToolExecutionPolicy](../src/main/java/online/putl/harness/runtime/tool/ToolExecutionPolicy.java)、[Approval](../src/main/java/online/putl/harness/approval/Approval.java)、[ToolRegistry](../src/main/java/online/putl/harness/runtime/tool/ToolRegistry.java) | 可重复授权检查、批量审批和工具调用校验 |
| [ModelTurnDriver](../src/main/java/online/putl/harness/core/ModelTurnDriver.java)、[AgentInterceptor](../src/main/java/online/putl/harness/agent/AgentInterceptor.java) | 组装每轮模型请求，处理路由覆盖、补充消息与工具结果 |
| [ConversationJournal](../src/main/java/online/putl/harness/ConversationJournal.java)、[WorkspaceHistory](../src/main/java/online/putl/harness/WorkspaceHistory.java)、[ConversationStore](../src/main/java/online/putl/harness/ConversationStore.java) | 保存原始交互与恢复点，按工作区来源和当前访问权限投影历史 |
| [SnapshotResources](../src/main/java/online/putl/harness/resources/SnapshotResources.java) | 可选的文本资源实现，按当前读取范围选择目录规则与技能摘要 |

## 历史版本

以下文档保留当时发布的接口和设计。当前版本的用法见页面顶部的专题指南。

- [0.4.2 发布说明](release-0.4.2.md) · [工具审批](design-0.4.2.md) · [验证记录](progress-0.4.2.md)
- [0.4.1 发布说明](release-0.4.1.md) · [Agent 与技能](design-0.4.1.md) · [验证记录](progress-0.4.1.md)
- [0.4.0 发布说明](release-0.4.0.md) · [配置与模块](design-0.4.0.md) · [验证记录](progress-0.4.0.md)
- [0.3.1 发布说明](release-0.3.1.md) · [并发工具调用](design-0.3.1.md) · [验证记录](progress-0.3.1.md)
- [0.3.0 共享工作区](design-0.3.0.md) · [验证记录](progress-0.3.0.md)
- [0.2.1 补丁说明](release-0.2.1.md) · [0.2.0 版本说明](release-0.2.0.md)

[工作区示例](workspace.md#设计参考)记录了读取、编辑与目录规则的设计来源。运行时分工也参考了 oh-my-pi 的 [Agent 循环](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/agent/src/agent-loop.ts#L1638-L1663)和[会话策略](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/coding-agent/src/session/agent-session.ts#L3089-L3104)。
