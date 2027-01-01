# 在写作和审稿中共享技能与工具

这是一个普通 Java 应用。两个助手共用读稿模块和事实核查规范。作者在聊天中只与写作助手交谈，文章选区、审稿报告和提案审核分别由自己的入口处理。所有模型与资料都在本地模拟，无需账号或网络服务。

## 运行

在仓库根目录使用 JDK 17+、Maven 和 PowerShell 执行以下命令。

```powershell
mvn install
mvn -f examples/agents/pom.xml verify
java -cp "examples/agents/target/classes;target/suiyi-harness-0.5.0-SNAPSHOT.jar" online.putl.example.agents.WritingExample
java -cp "examples/agents/target/classes;target/suiyi-harness-0.5.0-SNAPSHOT.jar" online.putl.example.agents.BatchWritingExample
```

在 macOS 或 Linux 上把类路径中的分号替换为冒号。程序依次输出写作建议、独立审稿报告、选区预览和应用结果，最后演示三种审批方式。示例中两次成功改稿各自作用于不同的初稿，保存版本均为 v2。

## 同一批改稿，三种审批模式

[BatchWritingExample](src/main/java/online/putl/example/agents/BatchWritingExample.java) 每次从两篇相同版本的初稿开始。作者要求修正开头的错别字，第一轮读取两篇，第二轮提出两项修改。需要本人确认时只勾选第二项。

| 本次模式 | 清单中的状态 | 最终结果 |
| --- | --- | --- |
| `manual` | 两项待确认 | 第一篇未改，第二篇保存 |
| `agent-review` | 第一项获代审通过，第二项待确认。两篇都尚未写入 | 确认后两篇均保存。选择取消全部时两篇均不写入 |
| `full-access` | 不创建清单 | 两篇直接保存。第三轮写作模型汇总实际回执 |

读稿用 `Tool.of`，改稿用 `Tool.bound` 绑定一次 `Edit.class`。审核者通过 `material(e -> fix(message, e))` 取得本次变更。待确认时，`allowInputHandoff()` 才允许交给宿主保存原始命令。两项配置可以独立选择。

[AgentApproval](src/main/java/online/putl/example/agents/AgentApproval.java) 是用 `approvalMode` 注册的应用策略。只把委托内的「以经」到「已经」交给无工具的独立审核会话。超时通过协作式取消处理，实际网关还需要设置 I/O 超时。聊天模型收不到代审凭据、私有引用或业务标识。

[DraftEdits](src/main/java/online/putl/example/agents/DraftEdits.java) 将批内位置解析为原始用户、目标、版本和具体替换内容。应用收到 `NEEDS_INPUT` 后核对引用并激活清单，确认时仍会核验委托、作者、原文、时效和版本。两条路径共用 `apply`。可选的二次确认只在应用中记录，第一步固定选择，最后一步才执行。内存示例仅验证单进程行为，详见[场景测试](src/test/java/online/putl/example/agents/BatchWritingTest.java)。

## 从业务入口读起

- [WritingExample](src/main/java/online/putl/example/agents/WritingExample.java) 提供确定性的模型响应和示例请求。[ChatService](src/main/java/online/putl/example/agents/ChatService.java) 只调用同一份 [WritingAgent](src/main/java/online/putl/example/agents/WritingAgent.java)。聊天参数可以选择允许的渠道和审批方式。
- [AgentConfiguration](src/main/java/online/putl/example/agents/AgentConfiguration.java) 从 [agents.properties](src/main/resources/agents.properties) 取得模型名和轮次。聊天和选区复用 `writing` 的 [身份提示词](src/main/resources/agents/writing/AGENT.md)，每次独立打开会话。应用可以将这些工厂方法作为 Spring Bean 提供。
- [ArticleModules](src/main/java/online/putl/example/agents/ArticleModules.java) 安装共享的读稿、检索和[事实核查技能](src/main/resources/skills/fact-check/SKILL.md)。项目只维护一个 `fact-check` 定义。写作入口可在首轮指定它，独立审稿的工作区额外安装 `Workspace.skillLoader()` 供模型按需申请。
- [Article](src/main/java/online/putl/example/agents/Article.java) 校验选区和版本。选中文本时没有模型调用，显式调用 `polish` 后才生成预览。取消时丢弃预览，应用时只替换同一版本的原选区。

## 原有 WritingExample 从提案到真实保存

| 消息选择 | 业务行为 |
| --- | --- |
| 仅允许读取 | 会话没有提案工具 |
| 由我批准（缺省） | 读过当前版本后才可申请修改。用户核对差异并确认后，文章服务重新检查权限和版本 |
| 帮我批准 | 仅在当前操作符合业务规则和宿主的有效委托时，单独调用一次 [ApprovalAgent](src/main/java/online/putl/example/agents/ApprovalAgent.java)。意见存疑或超时后交还本人，撤权、取消或目标失效时停止 |

[ProposalService](src/main/java/online/putl/example/agents/ProposalService.java) 只允许示例中已委托的「以经」到「已经」这一处纠错。代审看不到整稿、聊天历史和待办号。通过后仍由业务服务核验、写入并返回版本。授权与审批记录使用进程内存，重启后不会保留。接入生产系统时，由宿主提供认证身份、持久化待办、事务和可查询的幂等回执。

[集成测试](src/test/java/online/putl/example/agents/) 覆盖不同用户的稿件隔离、模型切换、重复文本、撤权、超时、迟到的意见和重复提交。详细契约见 [0.4.1 设计](../../docs/design-0.4.1.md)。
