# suiyi-harness 0.4.0

2026-12-30 · Java 17+ · Git 标签 `v0.4.0` · [上一个正式版 0.3.1](release-0.3.1.md)

通过 Nexus 聚合仓库 `maven-public` 获取 `online.putl:suiyi-harness:0.4.0`。核心运行时仅依赖 `java.base`。完整依赖声明见[用于其他项目](../README.md#用于其他项目)。

## 这一版可以做什么

- **复用配置。** 多个助手可以共享 [HarnessOptions](design-0.4.0.md#5-强类型配置)。实例上的 `maxTurns(4)` 等设置优先于 `options(...)`，与调用顺序无关。通过 `harness.resolvedOptions()` 检查最终上限。
- **组合工作区。** 用 `Workspace.Builder.install(...)` 安装多个 [WorkspaceModule](design-0.4.0.md#6-模块装配)。例如，只读和共创助手可以共用读稿模块，只有共创助手安装提案模块。当前用户、选区和审批渠道在打开会话时绑定。
- **读取本轮余额。** [TurnBudget](loop.md#读取本轮剩余额度) 提供剩余模型轮次、工具调用总余额及本轮上限。跨阶段或裁剪历史后，估算器和模型适配器仍使用同一份快照。

## 从 0.3.1 升级

更新依赖版本并运行消费端测试。原有 `Harness.Builder` 方法、`Workspace`、`ModelRequest` 构造方法和普通、流式模型 lambda 均可继续使用。

1. 提取共用配置时，保留未设置的字段。省略 `maxToolCalls` 时，总额度跟随最终 `maxTurns`。`stopOnToolFailure()` 等价于 `failurePolicy(ToolFailurePolicy.STOP)`。
2. 提取[旧工作区](design-0.4.0.md#83-迁移已有工作区)时，一并迁移静态工具、提供者工厂和会话声明。多次调用 `workspace(...)` 仍只保留最后一个工作区。
3. 需要把余额写入模型提示时，额外覆写 `decide(request, budget)` 或 `stream(request, budget, onText)`。用 `requestBudgetForTurn(...)` 估算包含新提示的完整请求。
4. 依赖逐项工具诊断的项目应保留默认 `TraceLevel.TOOLS`。`LIFECYCLE` 只向监听器发送阶段开始和结束事件。

参见[可运行的读稿示例](../README.md#复用配置和模块)、[25 项验收记录](progress-0.4.0.md#逐项验收)与[兼容性复核](progress-0.4.0.md#兼容性复核)。
