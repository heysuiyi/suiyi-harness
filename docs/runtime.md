# Runtime 单轮执行与上下文

[返回设计目录](README.md) · [多角色示例](collaboration.md)

本文针对兼容入口 AgentRuntime.run。需要环境加载、工具执行和自动推进时使用[多轮接口](loop.md)。

## 从工作区到模型输入

```mermaid
sequenceDiagram
    participant H as 宿主
    participant R as AgentRuntime
    participant W as Workspace
    participant C as ContextAssembler
    participant A as Actor
    H->>R: run(role, task, actor)
    R->>W: view(role)
    W-->>R: 已过滤的版本快照
    R->>C: assemble(view, role, task)
    C-->>R: Context
    R->>W: checkVersion(context.version())
    R->>A: propose(context)
    A-->>R: 成果键及新内容
    R->>W: commit(version, role, changes)
    W-->>R: 提交后的工作区版本
    R-->>H: Turn
```

[AgentRuntime.prepare](../src/main/java/online/putl/harness/AgentRuntime.java) 可以单独预览上下文。调用 run 时会重新准备，期间如果状态发生变化，两次看到的版本可能不同。排查实际输入时应查看成功返回的 Turn.context()。Actor 抛异常时没有 Turn 返回，需要宿主自行记录必要的脱敏信息。

### 第一层筛选由角色决定

[Role](../src/main/java/online/putl/harness/Role.java) 的 writable 必须是 readable 的子集。工作区先按键过滤，Contributor 只能从传入的快照看到允许读取的成果。能读的内容还需要经过 Contributor 选取才会进入 Context。

目标和项目规范对所有角色可见。完整 snapshot() 是宿主接口，包含私有成果。不要将它直接序列化为模型输入，也不要让模型自行声明角色。回调仍能访问它捕获的外部对象，宿主需要自行限制工具和数据库权限。

### 第二层筛选由任务和预算决定

[ContextAssembler](../src/main/java/online/putl/harness/ContextAssembler.java) 固定放入以下四块，来源名不可重复使用。

| 顺序 | 来源 | 类型 | 示例 |
| --- | --- | --- | --- |
| 1 | project | INSTRUCTION | 按权限提交 |
| 2 | role | INSTRUCTION | 更新结果 |
| 3 | goal | TASK | 处理输入 |
| 4 | task | TASK | 根据反馈更新结果 |

Contributor 只能追加 DATA。先处理必需数据，再处理可选数据，各组按优先级从高到低排列，同优先级保持原顺序。外部文件、工具结果和其他角色的产出都应以数据身份传入。宿主适配模型协议时需保留这种区分。

假设预算为 100，固定四块合计 30。下表成本为演示值。

| 数据块 | 必需 | 优先级 | 成本 | 结果 | 剩余预算 |
| --- | --- | --- | --- | --- | --- |
| result | 是 | 1 | 45 | 保留 | 25 |
| history | 否 | 9 | 40 | 跳过 | 25 |
| feedback | 否 | 8 | 20 | 保留 | 5 |

最终 cost 为 95，omitted 只有 history。超额的可选块整块跳过，后面较小的块仍有机会进入。若任务明确要求使用反馈，应把 feedback 也标记为必需。内置 artifact 对缺失或不可见的必需项会抛出异常，可选项缺失则不生成块，也不会进入 omitted。

对必须与已知内容或版本匹配的输入，使用 [checkedArtifact](collaboration.md#判断反馈是否仍然有效)。它先检查可见的值，条件不满足时抛出 `ConcurrentModificationException`，不调用 Actor。匹配的原文作为必需块参与预算。

预算单位由 measure 函数决定。字符数只能用于估算。生产接入需为模型输出、工具定义和消息包装预留空间。当前没有自动摘要和截断。

## 提交与失败处理

[Workspace](../src/main/java/online/putl/harness/Workspace.java) 在同一个实例上同步读取快照和提交。若组装期间工作区发生变化，`run` 会在调用 Actor 前抛出 `ConcurrentModificationException`。模型执行期间不持有工作区锁，提交时再次核对版本。Actor 返回的 Map 只包含要新增或整份替换的成果，省略的键保持原样。

| 情况 | 结果 | 宿主处理建议 |
| --- | --- | --- |
| 必需块超额 | 调用 Actor 前失败 | 缩小输入范围或调整预算 |
| 越权写入 | SecurityException，整批拒绝 | 检查角色配置和输出键 |
| 工作区版本已变化 | ConcurrentModificationException | 读取新状态，判断任务是否仍需要执行 |
| 版本匹配且变更为空 | 原版本返回 | 由宿主判断是否结束 |
| 非空变更通过校验 | 整批提交，版本加一 | 保存成果并安排下一轮 |

版本检查覆盖整个工作区，即使两个角色修改不同的键也可能冲突。恢复同一份快照创建的两个 Workspace 实例各自独立。多实例部署应在业务存储层再次检查版本。Actor 已触发的外部写入无法随提交失败回滚，建议先生成提案，再由宿主安排带幂等保护的外部操作。
