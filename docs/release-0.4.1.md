# suiyi-harness 0.4.1

2026-12-31 · Java 17+ · Git 标签 `v0.4.1` · [上一个正式版 0.4.0](release-0.4.0.md)

通过 Nexus 聚合仓库 `maven-public` 获取 `online.putl:suiyi-harness:0.4.1`。核心运行时仅依赖 `java.base`。完整依赖声明见[用于其他项目](../README.md#用于其他项目)。

## 这一版可以做什么

- **声明助手身份。** 使用 `@Agent` 和 `AgentDefinition.from(...)` 从应用类路径读取 `agents/<id>/AGENT.md`，也可以直接构造 `AgentDefinition`。
- **共享技能。** 用 `Skill.from(...)` 加载 `skills/<id>/SKILL.md`，通过 `WorkspaceModule` 复用技能和工具。每个会话根据实际注册的工具确定可用技能。
- **按任务激活技能。** 通过 `Session.run(task, skills)` 指定初始技能。需要允许模型自行申请时，显式安装 `Workspace.skillLoader()`。任务结束后清空激活状态。

[写作与审稿示例](../examples/agents/README.md) 演示了两个助手如何共享事实核查技能，并分别控制选区预览、提案和审批权限。

## 从 0.4.0 升级

1. 将依赖版本改为 `0.4.1`，运行消费端测试。原有 `Harness.builder()`、`Workspace` 和普通、流式模型接口均可继续使用。
2. 切换到 `agent(...)` 时，核对角色 ID 和工作区内的工具授权。已有多阶段计划可以继续使用 `runtime(...)`。同一个构建器只能选择其中一种入口。
3. 从应用受信资源加载技能，并在工作区单独注册所需工具。技能依赖仅用于检查可用性，工作区文件不能替代应用提供的技能定义。

参见 [Agent 与共享技能设计](design-0.4.1.md)、[35 项验收记录与兼容性验证](progress-0.4.1.md)。
