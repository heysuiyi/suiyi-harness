# 目录结构与依赖方向

[设计首页](README.md) · [Runtime 设计](runtime-design.md) · [原型执行细节](runtime.md)

## 目标目录

以下按职责划分 Java 包，仍可使用一个 Maven 坐标。类名用于说明边界。先实现可验证的行为，再按需要创建目录。

```text
suiyi-harness/
├── pom.xml
├── README.md
├── docs/
├── src/main/java/online/putl/harness/
│   ├── core/                         单个 Agent 的运行生命周期
│   │   ├── Agent、AgentLoop、AgentRun、AgentEvent
│   │   └── port/                     循环所需的运行环境、模型和事件接口
│   ├── client/                       轻量模型通信
│   │   ├── ModelClient、ModelRequest、ModelEvent、ModelCapabilities
│   │   └── protocol/                 按需适配网关协议
│   ├── runtime/                      环境感知、上下文和执行反馈
│   │   ├── environment/              运行位置、环境能力、可用资源
│   │   ├── workspace/                共享资源、引用、版本与变更
│   │   ├── instruction/              规则来源、作用域、优先级和信任边界
│   │   ├── context/                  选择、排序、预算、压缩和输入快照
│   │   ├── memory/                   历史检索、摘要、来源和有效期
│   │   ├── state/                    单次运行的目标、计划、进度与检查点
│   │   ├── tool/                     工具描述、授权、调用和取消
│   │   └── observation/              执行结果、证据、错误和验证反馈
│   ├── identity/                     角色定义、指令、可见范围和工具权限
│   ├── orchestration/                多个运行实例之间的协作
│   │   ├── delegation/               主子任务委派、取消和结果回收
│   │   ├── team/                     团队成员、职责和共享任务
│   │   └── coordination/             调度、交接、冲突处理与验收
│   └── observability/                追踪、脱敏快照、回放与评估
├── src/test/java/online/putl/harness/ 单元测试与跨包契约测试
└── examples/                         独立接入示例，按需要增加
```

## 谁依赖谁

箭头表示目标代码依赖。宿主负责创建对象和绑定接口。运行时的调用顺序可见[单轮推演](runtime-design.md)。

```mermaid
flowchart TD
    Host[宿主] --> Core[core / AgentLoop]
    Host --> Org[orchestration]
    Org --> Core
    Org --> Identity[identity]
    Core --> Port[core.port]
    Runtime[runtime] --> Port
    Runtime --> Identity
    Client[client] --> Port
    Trace[observability] --> Port
    Host --> Runtime
    Host --> Client
    Host --> Trace
```

- **Core 与 Client**。循环通过模型接口获得动作或答复。Client 负责把协议事件转换为循环理解的结果。模型提出工具调用时，Client 只传递请求。
- **Core 与 Runtime**。循环决定何时继续和停止，Runtime 提供本轮输入、执行被允许的动作并记录观察。核心接口使用最小的请求、动作和结果类型，避免依赖具体客户端或业务对象。
- **Identity 与 Orchestration**。身份策略只描述单个执行者。主子模式或团队模式管理多个 AgentRun。调度器不能扩大宿主授予的权限。
- **Observation 与 Observability**。测试失败的断言是下一轮决策所需的 observation。该次运行耗时、输入成本和被省略的数据来源供 observability 分析。关闭追踪不应导致模型丢失执行结果。

## 现有源码和迁移路径

当前生产代码都在 `src/main/java/online/putl/harness/`，测试入口为 [AgentRuntimeTest](../src/test/java/online/putl/harness/AgentRuntimeTest.java)。

| 当前实现 | 验证过的能力 | 目标归属与缺口 |
| --- | --- | --- |
| [AgentRuntime](../src/main/java/online/putl/harness/AgentRuntime.java) | 单轮准备、Actor 回调、提交 | 保留单轮入口。将决定下一步的逻辑移入 core，环境执行归 runtime。Actor 返回变更映射，无法表达完整工具循环 |
| [Workspace](../src/main/java/online/putl/harness/Workspace.java) | 内存快照、键级可见性、工作区版本检查 | 共享资源归 runtime.workspace，单次进度归 runtime.state。外部资源需要独立版本和授权 |
| [ContextAssembler](../src/main/java/online/putl/harness/ContextAssembler.java) | 数据块选择、排序和预算 | 归 runtime.context。逐步补充来源、时效、分层指令和工具反馈 |
| [Role](../src/main/java/online/putl/harness/Role.java) | 职责和读写集合 | 归 identity。补充工具策略和信息范围，实际授权在执行处落实 |

建议先用现有入口验证跨场景上下文，再引入只读工具和观察反馈，之后实现有停止条件的循环。单 Agent 能独立完成任务后再抽取委派和团队调度。现有包级方法跨包后不可直接访问，迁移时保留公开入口作为兼容门面，并用下游编译测试检查兼容性。

## 放置新代码的判断方法

文件系统访问、幻灯片渲染和文章草稿读取各自依赖宿主资源，具体实现留在接入项目。它们共同需要的资源引用、版本校验、能力描述和观察记录可以进入 Runtime。多个项目都要用的模型协议适配放在 Client。只有新增独立依赖或需要单独发布时，再考虑拆 Maven 模块。
