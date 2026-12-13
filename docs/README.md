# suiyi-harness 设计

suiyi-harness 的目标是让同一个 Agent Loop 在不同工作环境中完成任务。**Runtime 决定模型每轮依据哪些事实做决策，以及行动之后怎样获得可信反馈。** 身份决定职责和权限，组织策略决定怎样分工。单个 Agent 可以独立运行。

| 阅读目的 | 文档 | 状态 |
| --- | --- | --- |
| 了解首版能力与升级注意事项 | [0.1.0 版本说明](release-0.1.0.md) | 首个正式版 |
| 了解 V2 的交付范围和完成条件 | [V2 目标与边界](harness-v2.md#v2-目标与边界) | 功能范围已收敛，按[三项验收](harness-v2.md#6-验收与兼容性)收尾 |
| 理解模块边界和源码演进 | [目录结构与依赖方向](structure.md) | 当前布局与演进条件 |
| 了解环境如何转化为下一轮输入 | [Runtime 的状态与执行边界](runtime-design.md) | 设计方案 |
| 了解 oh-my-pi 中可借鉴的机制 | [运行时设计评估与接入进度](oh-my-pi.md) | 已接入部分机制 |
| 保留已有渠道和结构化任务 | [类型化动作、候选复验和资料快照](typed-runtime.md) | 已实现 |
| 接入模型并运行工具循环 | [多轮运行与返回状态](loop.md) | 已实现 |
| 接收模型预览和工具进度 | [流式输出与断流处理](streaming.md) | 已实现 |
| 使用当前 Java 库 | [安装与示例](../README.md)、[单轮执行](runtime.md) | 已实现 |
| 验证角色之间的成果交接 | [角色交接与阶段验收](collaboration.md) | 串行工作流已实现 |

## 框架与宿主的分工

宿主定义资源含义、角色职责、可用工具和验收条件。框架在执行中落实这些约束。具体任务和数据放在宿主应用或独立示例中，框架测试验证各组件的行为契约。

| 组件 | 职责 |
| --- | --- |
| Identity | 用角色的读写集合和工具许可限定访问范围 |
| Runtime | 刷新环境，按权限和预算组装输入，执行前复核授权，记录工具结果并按版本提交变更 |
| Client | 将一次模型请求映射为工具调用、澄清请求或完成提案 |
| Core | 推进决策循环，检查轮次、取消信号和验收条件，返回结束状态 |
| Observability | 记录每轮请求的版本、输入成本、选入和省略的来源，可选监听运行与工具执行事件 |
| Orchestration | 按宿主指定的顺序交接任务，或对候选执行预检、评审和有限次数的返工 |

## 三个关键取舍

- **工作区和运行实例分开。** 同一个工作区可能被多人使用。每次运行独立保存工具观察、调用 ID 和输入轨迹。共享资源不意味着共享所有对话。
- **上下文是按需生成的视图。** 模型只接收当前角色有权查看且本轮需要的内容。历史摘要需要标明依据和有效范围，环境变化后重新核验。
- **模型通信保持轻量。** Client 表达请求、响应、工具调用和能力需求。渠道配置、账号轮换、厂商适配及故障转移可交给已有网关。工具是否允许执行由 Runtime 判定。

## 当前交付边界

源码中的 `0.2.0-SNAPSHOT` 在已有循环上增加 [Harness](../src/main/java/online/putl/harness/v2/Harness.java)、[Workspace](../src/main/java/online/putl/harness/v2/Workspace.java) 和 [HarnessRuntime](../src/main/java/online/putl/harness/v2/HarnessRuntime.java)。可从[编程示例](../examples/v2/Coding.java)和[写作示例](../examples/v2/Writing.java)开始试用。

`online.putl:suiyi-harness:0.1.0` 支持单轮提交、多轮工具调用、按目录和角色加载项目规范、工作记忆摘录、正文证据验收、输入轨迹、流式预览和串行角色交接。模型适配器需由宿主提供。工作区状态保存在内存中，取消为协作式，不提供进程隔离、跨进程事务或自主团队派工。

| 行为验证 | 入口 |
| --- | --- |
| 刷新环境事实、隔离角色的工具历史 | [运行时集成测试](../src/test/java/online/putl/harness/workflow/RuntimeIntegrationTest.java) |
| 恢复快照、校验版本与写权限 | [单轮测试](../src/test/java/online/putl/harness/AgentRuntimeTest.java) |
| 限制工具和资源权限 | [工具注册表测试](../src/test/java/online/putl/harness/runtime/tool/ToolRegistryTest.java) |
| 阶段交接、验收和中止 | [工作流测试](../src/test/java/online/putl/harness/orchestration/WorkflowTest.java) |
| 输入与反馈匹配、本次提案必交键 | [阶段契约测试](../src/test/java/online/putl/harness/workflow/StageContractTest.java) |
| 分段读取、版本变化和权限撤销 | [快照读取测试](../src/test/java/online/putl/harness/runtime/tool/SnapshotReaderTest.java) |
| 取消前后的执行状态和诊断隔离 | [运行事件测试](../src/test/java/online/putl/harness/core/RunEventTest.java) |
