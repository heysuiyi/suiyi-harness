# suiyi-harness 0.2.1

2026-12-13 · Java 17+ · Git 标签 `v0.2.1` · [0.2.0 版本说明](release-0.2.0.md) · [接入反馈](integration-feedback/chat-book-cloud.md)

本补丁支持在工具执行后直接完成阶段或交回待确认引用。读稿和创建提案可以在两轮内完成。处理提案回执不再需要额外一次请求组装。

## 从 0.2.0 迁移

将消费端 Maven 坐标更新为 `online.putl:suiyi-harness:0.2.1`，通过 Nexus 聚合仓库 `maven-public` 获取正式版。运行时依然仅依赖 `java.base`。

- 现有工具、同步审批、模型接口、状态枚举和原构造器继续可用。普通工具返回观察后，仍由下一轮决定如何处理。
- `Decision.Use`、`Finish`、`Ask` 和 `RunResult` 新增了记录组件。使用 Java 21 记录模式解构、反射枚举组件或依赖整条记录序列化结构的消费端，需要核对匹配方式和字段映射。建议使用命名访问器和显式的协议字段。
- 先让需要交互的工具返回 `Tool.Result.pause(reference)`，再将长正文或结构化参数移到 `withInput`。原来的同步审批可以继续使用 `Communication.approve`。确认记录持久化、跨请求鉴权、版本锁和执行幂等由宿主负责。
- 对需要立即交还业务错误的流程启用 `stopOnToolFailure()`。默认行为仍允许模型处理失败观察。发生取消或输出失败时，先核对已执行工具的回执。

## 对应验收

| 场景 | 补丁行为 | 验证 |
| --- | --- | --- |
| 读稿后申请审批、编辑器交付预览 | 两轮暂停、单轮完成，照常检查验收条件和成果写权限 | [ToolOutcomeTest](../src/test/java/online/putl/harness/ToolOutcomeTest.java) |
| 长计划、可选字段、嵌套证据 | 公开参数和私有输入分开，授权前校验，重复检测比较完整输入 | [BoundToolTest](../src/test/java/online/putl/harness/BoundToolTest.java) |
| 聊天与评审 | 最终结果通过验收和提交后才交付，显式元数据按顺序保存，同一配置的并发运行互相隔离 | [HostResultTest](../src/test/java/online/putl/harness/HostResultTest.java) |
| 渠道失败、工具失败与输出中断 | 宿主取得错误分类和可用的原始业务异常，普通轨迹不记录异常详情 | [HostFailureTest](../src/test/java/online/putl/harness/HostFailureTest.java) |
| 模板、协议历史和输出预留 | 工作区先选材，再用宿主提供的完整请求估算检查模型窗口 | [HarnessRequestBudgetTest](../src/test/java/online/putl/harness/HarnessRequestBudgetTest.java) |

在仓库根目录运行[待确认提案示例](../examples/Proposal.java)。

```powershell
mvn verify
java -cp target/classes examples/Proposal.java
```

示例将 64,000 字符的计划保存在内存中，工作区预算为 16,384 个 UTF-16 码元。预期两轮完成读稿和提案，只创建一次待确认记录。完整接口说明见[模型接入与运行结果](loop.md)。
