# suiyi-harness 设计

[安装与示例](../README.md) · [工作区与会话](workspace.md) · [模型接入与运行结果](loop.md) · [0.2.1 补丁说明](release-0.2.1.md) · [0.2.0 版本说明](release-0.2.0.md)

**设计草案** · [0.3.0 详细设计 · 用户与 Agent 共享工作区](design-0.3.0.md) 介绍核心抽象和业务接入方式。下文介绍已发布的 0.2.1。

**业务定义资源和使用规则，框架统一执行任务。** 编程工作区可以绑定项目路径、规则和技能。写作工作区可以绑定用户、对话和文章服务。两者都通过 `Harness` 接入，执行循环无需了解资源存在哪里。

## 从打开工作区到任务完成

```text
Harness.build()        固定模型、通用工具、工作区定义和运行方式
  open(inputs)         创建 WorkspaceContext，绑定本次资源，检查依赖并初始化
    Session.run(task)  HarnessRuntime 生成阶段，共用本次任务的轮次和成果
      AgentLoop        每个阶段单独保存工具观察、调用 ID 和轨迹
        WorkspaceView  按角色和任务收集当前环境、指令、开关和操作目标
        WorkspaceTurn  组装模型请求，绑定本轮所见工具和目标
        ModelClient    Use → 工具可继续、完成或暂停，Ask → 提问，Finish → 验收
    Session.close()    清理读取记录和订阅，释放本次打开的资源
```

单人执行只有一个阶段。串行执行逐个调用同一个循环，阶段间只传递经授权的成果。`harness.run(task)` 自动管理一次临时会话。

## 代码边界

| 位置 | 职责 |
| --- | --- |
| [Harness](../src/main/java/online/putl/harness/Harness.java)、[Session](../src/main/java/online/putl/harness/Session.java) | 创建与关闭会话，限制同一会话内并发运行 |
| [Workspace](../src/main/java/online/putl/harness/Workspace.java)、[WorkspaceContext](../src/main/java/online/putl/harness/WorkspaceContext.java) | 定义和绑定资源、工具、通信与订阅。按 [Role](../src/main/java/online/putl/harness/Role.java) 保存读取记录 |
| [WorkspaceView](../src/main/java/online/putl/harness/WorkspaceView.java)、[WorkspaceTurn](../src/main/java/online/putl/harness/WorkspaceTurn.java) | 采集本轮环境，固定决策依据，执行前复核工具开关与目标 |
| [HarnessRuntime](../src/main/java/online/putl/harness/HarnessRuntime.java) | 用 `Plan` 指定阶段和验收条件，分配剩余轮次，将进度交给当前会话 |
| [ArtifactStore](../src/main/java/online/putl/harness/ArtifactStore.java) | 只保存一次任务内的阶段成果，按角色检查读写权限与提交版本 |
| [AgentLoop](../src/main/java/online/putl/harness/core/AgentLoop.java) | 依赖 [TurnRuntime](../src/main/java/online/putl/harness/core/port/TurnRuntime.java) 和 [ModelClient](../src/main/java/online/putl/harness/client/ModelClient.java)，推进决策、调用与验收 |
| [ToolRegistry](../src/main/java/online/putl/harness/runtime/tool/ToolRegistry.java) | 按名称注册工具，检查调用参数、权限和审批，记录执行结果 |
| [SnapshotResources](../src/main/java/online/putl/harness/resources/SnapshotResources.java) | 可选的文本资源实现，按当前读取范围选择目录规则与技能摘要 |

## 设计取舍

- 工具同名在首次能发现冲突时直接报错。授权前后复核当前范围，交互审批只发起一次。
- 通信渠道由宿主提供。模型提出问题时返回 `NEEDS_INPUT`，宿主决定如何收集答复和发起下一次任务。
- 资源归属、外部存储、真实写入时的版本校验和事务由业务实现。框架不假设路径一定指向文件系统。
- 版本范围以[三项验收](workspace.md#6-验收)为准。接入新业务先定义工作区和运行方式，无需另建一套循环。

[工作区示例](workspace.md#设计参考)记录了读取、编辑与目录规则的设计来源。运行时分工也参考了 oh-my-pi 的 [Agent 循环](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/agent/src/agent-loop.ts#L1638-L1663)和[会话策略](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/coding-agent/src/session/agent-session.ts#L3089-L3104)。
