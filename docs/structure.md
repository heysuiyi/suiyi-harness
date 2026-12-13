# 目录结构与依赖方向

[设计首页](README.md) · [多轮运行](loop.md) · [单轮接口](runtime.md)

## 开发版的 V2 入口

[V2 工作区与会话](harness-v2.md)和首版接口在同一个 JAR 中。新增类型集中在 [online.putl.harness.v2](../src/main/java/online/putl/harness/v2)。

| 入口 | 职责 |
| --- | --- |
| `Harness`、`Session` | 保存可复用配置，在打开时绑定资源，控制一次性或多次运行及关闭 |
| `Workspace`、`Workspace.Resource`、`WorkspaceContext` | 声明并初始化能力、工具、通信渠道和订阅，检查依赖。资源声明可跨工作区复用 |
| `WorkspaceView`、`ReadHistory` | 提供当前决策的可信规则、环境事实、工具限制与目标标识，记录最近一次读取和已读范围 |
| [resources.SnapshotResources](../src/main/java/online/putl/harness/v2/resources/SnapshotResources.java) | 可选的文本快照适配器，根据当前角色最近读取的目录选择规则与技能摘要 |
| `Communication` | 对接宿主进度、取消和审批 |
| `HarnessRuntime` | 指定执行者、任务与验收条件，交由 `Workflow` 和 `AgentLoop` 执行 |

首版根包的 `Workspace` 仍负责成果存储。新的 `v2.Workspace` 是工作区定义。两个类型同名时可用完整包名指定其中一个。只有工具返回有效的 `TextEvidence` 后，运行时才会通知 V2 工作区更新读取记录。

## 0.1.0 实际布局

一个 Maven 坐标发布一个 Java 17 JAR。下游示例有独立 POM，不参与库的发布。

```text
suiyi-harness/
├── pom.xml
├── README.md
├── docs/
├── examples/inspection/                         独立消费者与只读样本
├── examples/streaming/Streaming.java             流式输出与终止标记示例
├── src/main/java/online/putl/harness/
│   ├── AgentRuntime.java                         单轮 API 和 agent 工厂
│   ├── Role.java                                 职责与资源读写集合
│   ├── Workspace.java                            共享目标、规则、成果和版本
│   ├── ContextAssembler.java                     分块、预算、排序与省略记录
│   ├── TurnInputs.java                           环境与反馈投影
│   ├── RuntimeBinding.java                       绑定宿主能力与身份
│   ├── core/
│   │   ├── ActionLoop.java                       类型化动作、反馈与语义键去重
│   │   ├── AgentLoop.java                        推进单次运行、检查请求和停止条件
│   │   ├── CompletionChecks.java                 本次提案的必交键与证据范围检查
│   │   ├── Deadline.java                         可跨阶段共享的协作式截止时间
│   │   ├── RepetitionGuard.java                  连续相同读取的停止条件
│   │   ├── RunOutput.java                        本次运行的增量交付与取消
│   │   ├── StreamDelta.java                      带轮次和来源的私有预览
│   │   ├── RunResult.java                        结果、轨迹和已执行工具记录
│   │   └── port/TurnRuntime.java                 准备输入、检查版本、执行与提交
│   ├── client/
│   │   ├── ModelClient.java                      单次决策接口
│   │   ├── StreamingModelClient.java             模型文本增量与最终决策
│   │   ├── ModelRequest.java                     受预算限制的模型输入
│   │   └── Decision.java                         Use、Ask、Finish
│   ├── runtime/
│   │   ├── environment/                          Environment、ProjectEnvironment
│   │   ├── memory/ObservationRenderer.java        原文、分层摘录或自定义转换
│   │   ├── tool/                                 Tool、ToolRegistry、ToolCatalog、SnapshotReader
│   │   ├── workspace/TextSnapshot.java           版本化虚拟资料、区间摘录和分页
│   │   └── observation/                          Observation、TextEvidence
│   ├── identity/AgentProfile.java                 组合角色和工具许可
│   ├── orchestration/
│   │   ├── Workflow.java                         受总轮次限制的串行角色交接
│   │   └── ReviewLoop.java                       生成、预检、评审与返工
│   └── observability/
│       ├── InputTrace.java                       每次模型请求的来源与成本
│       └── RunEvent.java                         运行与工具执行事件
└── src/test/java/online/putl/harness/             组件测试和运行时集成测试
```

## 依赖与调用

```mermaid
flowchart TD
    Host[宿主] --> Facade[AgentRuntime]
    Host --> Workflow
    Workflow --> Loop[AgentLoop]
    Facade --> Loop
    Loop --> Kernel[ActionLoop]
    Loop --> Port[TurnRuntime]
    Loop --> Client[ModelClient]
    Loop --> Output[StreamDelta]
    Output --> Host
    Loop --> Trace[InputTrace]
    Loop --> Events[RunEvent]
    Binding[RuntimeBinding] -.实现.-> Port
    Facade --> Binding
    Binding --> Profile[AgentProfile]
    Binding --> Workspace
    Binding --> Env[Environment]
    Binding --> Inputs[TurnInputs / ContextAssembler]
    Binding --> Tools[ToolRegistry]
```

[AgentLoop](../src/main/java/online/putl/harness/core/AgentLoop.java) 只决定下一步调用模型、执行工具、提问或结束。每次 run 在局部 Execution 中独立维护工具记录、调用 ID 和轨迹。[RuntimeBinding](../src/main/java/online/putl/harness/RuntimeBinding.java) 从宿主获取环境、角色和工具，负责受控地访问共享工作区。实际的单轮与多轮接口共用同一套读写校验。

**为什么仍有几个根包类？** 已发布给本地消费者的 Role、Workspace、ContextAssembler 和 AgentRuntime 保留原有导入路径。组装与变更方法保持包级可见，TurnInputs 和 RuntimeBinding 作为内部实现可以复用它们。以后按需提取子包时应保留兼容入口。

## 新能力放在哪里

| 需求 | 位置 | 边界 |
| --- | --- | --- |
| 新模型渠道 | 接入项目实现 ModelClient | 凭证和厂商协议留在网关或宿主 |
| 展示生成过程和工具进度 | [StreamingModelClient 与 Tool.StreamingHandler](streaming.md) | 私有内容仅发给本次运行的接收器，诊断事件保持脱敏 |
| 根据工作目录加载规范 | runtime.environment | 宿主明确信任哪些规则源 |
| 控制长日志进入下一轮的片段 | runtime.memory | 保留调用身份和原始观察 |
| 按引用读取资源 | 宿主实现 Contributor 或 Tool，内存文本可用 SnapshotReader | 宿主校验业务资源归属与参数 |
| 改变单个执行者可见的工具 | identity 和工具的授权函数 | 同时控制声明与实际执行 |
| 任务分派、交接和团队验收 | orchestration | 复用同一套单 Agent 循环 |
| 估算输入成本与查看选取来源 | observability | 工具结果仍由 observation 提供 |

## 后续拆分条件

- 多种环境都需要统一规则作用域时，提取 runtime.instruction。当前项目规则由 ProjectEnvironment 按路径加载。
- 当持久化、恢复或多进程并发成为需求时，再将可变工作区和运行进度分离到 runtime.workspace 和 runtime.state。当前 snapshot 只保存工作区，不能恢复正在执行的循环。
- 当上下文选择策略需要独立复用时，将具体策略放入 runtime.context。当前 Contributor 已能按角色和任务选材。
- 主子委派、团队调度和结果回收可以按需拆入 orchestration 的子包。当前 Workflow 只执行宿主预定义的顺序。
- 协议适配、追踪后端等引入独立依赖时，再评估拆 Maven 模块。
