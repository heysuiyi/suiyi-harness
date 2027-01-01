# suiyi-harness 0.5.0

2027-01-01 · Java 17+ · Git 标签 `v0.5.0` · [上一版 0.4.2](release-0.4.2.md)

Maven 坐标为 `online.putl:suiyi-harness:0.5.0`。**本版包含不兼容的 API 变更，升级时需要迁移并重新编译调用方。** Maven 会引入 Jackson。核心运行时不依赖 Spring。[终端编程助手](../examples/coding-assistant/README.md) 演示了用 Spring Context 装配模型、工具、工作区和审批策略。

## 一次任务与持续会话

```java
var harness = Harness.builder().model(client).workspace(workspace).build();
var once = harness.run("校对标题").result();

try (var chat = harness.conversation(store)) {
    chat.prompt("拟两个标题").result();
    var answer = chat.prompt("精简第二个").onText(System.out::print).result();
}
```

`generate`、`run`、`prompt` 和 `resume` 都返回惰性调用。第一次 `result()` 启动执行，重复取值共享同一结果。可在执行前注册流式监听器。完整用法见[接入指南](../README.md#用于其他项目)和[执行循环](loop.md)。

## 从 0.4.2 升级

| 调用方 | 迁移方式 |
| --- | --- |
| 一次性任务 | 将直接读取 `harness.run(text)` 的结果改为 `harness.run(text).result()` |
| 原来的 `Session` | 用 `harness.conversation(...)` 打开会话，将 `session.newRun(task).approvalMode(id).run()` 改为 `chat.prompt(task).approvalMode(id).result()`。注册了资源提供者时从已核验的工作区句柄打开会话 |
| 返回 `Decision` 的适配器 | 改用 `client.DecisionSource` 和 `builder.decisions(source)`。需要原生模型消息时，用 `model.ModelClient` 和 `builder.model(client)`，两种入口选其一 |
| 模型与工具历史 | 用 `ConversationStore.memory()` 或 `ConversationStore.jsonl(path)` 保存消息、分支和恢复点。应用决定展示内容。切换分支时保存任务完成后的 `store.load().leafId()`，以保留附带的工作区记录 |
| 跨请求审批 | 宿主核对并执行已确认的操作，用 `recordToolResults(reference, outcomes)` 回填真实结果。需要继续推理时调用 `resume(reference).result()`。业务端负责幂等和对账 |

## 已知限制与接入注意事项

- **动态撤权。** 同一次调用内的追问可能保留已移出上下文预算的资源所派生的回答。权限会变化的应用应在发送前复核任务所依赖的全部资源。无法确认仍有权限时停止本次调用，使用重新授权的新会话。
- **写操作。** 单独声明 `ReviewSpec` 不会开启审批。需要审批时显式注册 `standardApprovals()` 或自定义模式，验证用户选择。用 `toolPolicy` 在派发前重复校验动态条件，在业务提交时核验权限、目标和版本。
- **历史与显示。** 未绑定资源范围的会话可能回放未通过业务验收的模型回答。按用户、工作区和用途隔离存储。需要严格验收时，仅从上次已验收的分支点继续。JSONL 明文保存，应用负责访问控制和保留期限。

详见[模型协议](model.md)、[会话存储](history.md)、[工作区](workspace.md)和[审批恢复示例](../examples/model/ResumeWriting.java)。许可证随核心 JAR 分发，见 [LICENSE](../LICENSE)。
