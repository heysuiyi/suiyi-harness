# suiyi-harness 0.2.0

2026-12-13 · Java 17+ · Git 标签 `v0.2.0` · [安装与示例](../README.md#用于其他项目)

Maven 坐标为 `online.putl:suiyi-harness:0.2.0`，通过 Nexus 的 `maven-public` 获取。运行时仅依赖 `java.base`。

## 本版范围

- 通过 `Harness.builder().model(client).build().run(task)` 执行一次任务。需要绑定项目或对话时，用 `open(...)` 创建可顺序执行多次任务的会话。
- 工作区按当前角色和任务提供指令、资料与工具。工具同名时尽早报错。审批前后复核开关、目标和权限，阻止对已改变目标的写入。
- 单人执行和串行交接共用一个模型循环。阶段间只传递明确发布且角色有权读取的成果。成果仅在本次任务内有效，读取记录按会话和角色保存。

## 不兼容变更

从 `0.1.0` 或开发快照升级时需要调整接入代码并重新编译。正式版的业务入口统一在 `online.putl.harness` 包下。

| 原用法 | 本版接入方式 |
| --- | --- |
| `AgentRuntime`、开发快照的 `.v2` 包 | 统一使用 `Harness`、`Workspace` 和 `Session` |
| 用目标和规则构造 `Workspace` | 通过 `session.run(task)` 传入任务，在工作区绑定资源并提供规则 |
| `AgentProfile` 与角色分别配置权限 | 用 `Role` 声明工具许可和成果读写范围 |
| `Workflow` 组织串行阶段 | 用 `HarnessRuntime.sequence(...)` 或带验收条件的 `HarnessRuntime.Stage` |
| 独立的 `ActionLoop`、`ReviewLoop` 和 `ToolCatalog` | 已移除。通过模型决策、阶段验收和工具注册表达任务流程，自定义返工逻辑由宿主处理 |

详见[工作区与会话](workspace.md)、[运行结果与停止状态](loop.md)和[三项功能验收](workspace.md#6-验收)。
