# suiyi-harness 设计

**[新模型层与统一 Call](model.md)** · [可运行的两轮调用示例](../examples/model/Generate.java) · [持续会话](../examples/model/ContinueWriting.java) · [审批后恢复](loop.md#审批后的恢复) · [0.5.0-SNAPSHOT 迁移说明](loop.md)。下方版本记录保留了当时的接口。

**[0.4.2 正式版与升级指南](release-0.4.2.md)** · [按任务选择审批模式与批量确认工具调用](design-0.4.2.md) · [实现与验证](progress-0.4.2.md) · [普通 Java 接入](design-0.4.2.md#3-开发者如何接入) · [执行流程](design-0.4.2.md#6-从决策到派发) · [确认与提交](design-0.4.2.md#7-跨请求确认与业务提交) · [验收标准](design-0.4.2.md#11-验收标准)

**[0.4.1 正式版与升级指南](release-0.4.1.md)** · [Agent 与共享技能](design-0.4.1.md) · [模块复用](design-0.4.1.md#32-用同一模块装配不同工作区) · [技能激活](design-0.4.1.md#53-技能由业务入口或模型激活) · [可运行的普通 Java 示例](../examples/agents/README.md) · [实现与验收](progress-0.4.1.md)

[安装与示例](../README.md) · [工作区与会话](workspace.md) · [模型接入与运行结果](loop.md) · [0.2.1 补丁说明](release-0.2.1.md) · [0.2.0 版本说明](release-0.2.0.md)

**[0.4.0 正式版与升级指南](release-0.4.0.md)** · [强类型配置](design-0.4.0.md#5-强类型配置) · [模块装配](design-0.4.0.md#6-模块装配) · [本轮剩余额度](loop.md#读取本轮剩余额度) · [验收标准](design-0.4.0.md#9-验收标准) · [实现与验收](progress-0.4.0.md)

**[0.3.1 正式版与升级指南](release-0.3.1.md)** · [多工具调用、工具调度与工作区乐观并发](design-0.3.1.md) · [框架与业务方的职责](design-0.3.1.md#2-框架与业务方的职责) · [验收标准](design-0.3.1.md#11-验收标准) · [实现与验收](progress-0.3.1.md)

**0.3.0 共享工作区** · [详细设计](design-0.3.0.md) · [接入指南](design-0.3.0.md#7-开发者接入指南) · [实现与验收](progress-0.3.0.md)

**业务定义资源和使用规则，框架统一执行任务。** 编程工作区可以绑定项目路径、规则和技能。写作工作区可以绑定用户、对话和文章服务。两者都通过 `Harness` 接入，执行循环无需了解资源存在哪里。

## 从打开工作区到任务完成

```text
Harness.build()        固定模型、通用工具、工作区定义和运行方式
  openWorkspace(id, verifiedScope)  按已验证的身份绑定提供者
    resources()        无须会话即可解析和发现用户侧资源
    conversation(...)  创建独立 WorkspaceContext，检查依赖并初始化
    prompt(task).result()  HarnessRuntime 生成阶段，共享模型轮次、工具额度、冲突重决策次数和成果
      AgentLoop        每个阶段单独保存工具观察、调用 ID 和轨迹
        WorkspaceView  按角色和任务收集当前环境、指令、开关和操作目标
        WorkspaceTurn  组装模型请求，绑定本轮所见工具和目标
        模型或宿主决策   选择 ModelClient.generate 或 DecisionSource.decide
        ToolScheduler  按相邻模式识别并行组，ToolBatch 逐项授权、执行并按原序汇总
    chat.close()    清理读取记录、订阅和会话自有对象
  WorkspaceHandle.close()  在会话与资源访问全部结束后释放提供者自有对象
```

单人执行只有一个阶段。串行执行逐个调用同一个循环，阶段间只传递经授权的成果。未注册提供者时，可用 `harness.conversation(inputs...)` 或由 `harness.run(task).result()` 自动管理临时会话。

## 代码边界

| 位置 | 职责 |
| --- | --- |
| [Harness](../src/main/java/online/putl/harness/Harness.java)、[Conversation](../src/main/java/online/putl/harness/Conversation.java) | 创建与关闭会话，限制同一会话内并发运行 |
| [配置](../src/main/java/online/putl/harness/config/)、[WorkspaceModule](../src/main/java/online/putl/harness/module/WorkspaceModule.java)、[TurnBudget](../src/main/java/online/putl/harness/client/TurnBudget.java) | 分别负责配置合并与默认值、可复用的工作区声明、每次决策前的额度快照 |
| [资源契约](../src/main/java/online/putl/harness/resource/)、[OpenWorkspace](../src/main/java/online/putl/harness/OpenWorkspace.java)、[ResourceDirectory](../src/main/java/online/putl/harness/ResourceDirectory.java) | 管理提供者生命周期，按工作区和用途校验引用及授权 |
| [TaskRequest](../src/main/java/online/putl/harness/TaskRequest.java)、[StageResources](../src/main/java/online/putl/harness/StageResources.java)、[ResourceAdapters](../src/main/java/online/putl/harness/ResourceAdapters.java) | 固定消息目标，生成阶段内代号，绑定工具并核验最终来源 |
| [Workspace](../src/main/java/online/putl/harness/Workspace.java)、[WorkspaceContext](../src/main/java/online/putl/harness/WorkspaceContext.java) | 定义和绑定资源、工具、通信与订阅。按 [Role](../src/main/java/online/putl/harness/Role.java) 保存读取记录 |
| [WorkspaceView](../src/main/java/online/putl/harness/WorkspaceView.java)、[WorkspaceTurn](../src/main/java/online/putl/harness/WorkspaceTurn.java) | 采集本轮环境，固定决策依据，执行前复核工具开关与目标 |
| [HarnessRuntime](../src/main/java/online/putl/harness/HarnessRuntime.java) | 用 `Plan` 指定阶段和验收条件，分配剩余轮次，将进度交给当前会话 |
| [ArtifactStore](../src/main/java/online/putl/harness/ArtifactStore.java) | 只保存一次任务内的阶段成果，按角色检查读写权限与提交版本 |
| [AgentLoop](../src/main/java/online/putl/harness/core/AgentLoop.java) | 依赖 [TurnRuntime](../src/main/java/online/putl/harness/core/port/TurnRuntime.java)、[ModelClient](../src/main/java/online/putl/harness/model/ModelClient.java) 或 [DecisionSource](../src/main/java/online/putl/harness/client/DecisionSource.java)，推进决策、调用与验收 |
| [ToolRun](../src/main/java/online/putl/harness/core/ToolRun.java)、[ToolScheduler](../src/main/java/online/putl/harness/core/ToolScheduler.java)、[ToolBatch](../src/main/java/online/putl/harness/core/ToolBatch.java) | 分别管理运行内共享的额度和线程池、按位置识别并行组与串行屏障、执行一次决策并按位置汇总 |
| [ToolRegistry](../src/main/java/online/putl/harness/runtime/tool/ToolRegistry.java) | 按名称注册工具，检查调用参数、权限和审批，记录执行结果 |
| [SnapshotResources](../src/main/java/online/putl/harness/resources/SnapshotResources.java) | 可选的文本资源实现，按当前读取范围选择目录规则与技能摘要 |

## 设计取舍

- 工具同名在首次能发现冲突时直接报错。授权前后复核当前范围，交互审批只发起一次。
- 通信渠道由宿主提供。宿主通过 `Decision.Ask` 提问时返回 `NEEDS_INPUT`，宿主决定如何收集答复和发起下一次任务。
- 资源归属、外部存储、真实写入时的版本校验和事务由业务实现。框架不假设路径一定指向文件系统。
- 工作区支持[多工具决策与有界并发](design-0.3.1.md#9-开发者接入路径)，默认仍为单调用。接入新业务先定义工作区和运行方式，无需另建一套循环。

[工作区示例](workspace.md#设计参考)记录了读取、编辑与目录规则的设计来源。运行时分工也参考了 oh-my-pi 的 [Agent 循环](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/agent/src/agent-loop.ts#L1638-L1663)和[会话策略](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/coding-agent/src/session/agent-session.ts#L3089-L3104)。
