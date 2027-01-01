# 0.4.2 按任务选择审批模式与批量确认

**[0.4.2 正式版](release-0.4.2.md)**。从[接入指南](../README.md#按任务选择审批模式)开始，或运行[写作示例](../examples/agents/README.md#同一批改稿三种审批模式)。本文记录[设计目标](design-0.4.2.md#11-验收标准)在本仓库中的实现和验证范围。

## 一次提交

```java
try (var session = writer.open(input)) {
    return session.newRun(task)
            .skills("proofread")
            .approvalMode(verifiedModeId)
            .run();
}
```

技能和模式分别可省略。`session.run(task)` 每次提交一个独立任务。`newRun(task)` 返回的执行对象在第一次 `run()` 时占用启动机会，即使会话忙碌、启动失败、取消或等待确认也不能重复启动。任务内可继续决策，以新调用 ID 再次提出同一工具。

| 关注点 | 实现与边界 |
| --- | --- |
| 配置与用户选择 | [Harness](../src/main/java/online/putl/harness/Harness.java) 在构建时固定公开描述、默认项和实现映射。[Session](https://github.com/heysuiyi/suiyi-harness/blob/v0.4.2/src/main/java/online/putl/harness/Session.java) 在取得运行权后解析一次模式，所有阶段共用。应用过滤目录、验证用户选择、管理偏好和撤销 |
| 工具与风险 | [Tool](../src/main/java/online/putl/harness/runtime/tool/Tool.java) 由 `of` 或 `bound` 创建。工具注册时用 [ReviewSpec](../src/main/java/online/putl/harness/approval/ReviewSpec.java) 声明风险。`material` 决定审核者可见的材料，`allowInputHandoff()` 单独允许受信宿主取得原命令。开发者负责两者的不可变性 |
| 模型提示 | [ToolReview](../src/main/java/online/putl/harness/ToolReview.java) 只描述当轮可见工具。[TurnInputs](../src/main/java/online/putl/harness/TurnInputs.java) 将 `@approval` 纳入已有预算和请求授权。未启用目录或没有可见工具时不添加 |
| 审核与派发 | [ToolBatch](../src/main/java/online/putl/harness/core/ToolBatch.java) 先预留后预检，按原位置保留失败和拒绝。[ToolRegistry](../src/main/java/online/putl/harness/runtime/tool/ToolRegistry.java) 分开处理一次性准入和可重复的动态授权。实际派发仍使用原调度器，取得容量后复核权限和目标 |
| 整批交接 | [ApprovalRequest](../src/main/java/online/putl/harness/approval/ApprovalRequest.java) 校验批次归属和位置。含等待项时，[Communication](../src/main/java/online/putl/harness/Communication.java) 最多交接一个 [PendingBatch](../src/main/java/online/putl/harness/approval/PendingBatch.java)，已放行项也尚未执行。宿主收到有效等待结果后激活草稿 |
| 完全访问 | 只有内置 `Approval.fullAccess()` 使用直接执行路径。跳过材料投影、审核与交接，保留工具本身的参数校验、业务准入和动态权限。迁移时应移除旧处理器或 `authorize` 中的同一审批交互 |
| 自定义代审 | [AgentApproval](../examples/agents/src/main/java/online/putl/example/agents/AgentApproval.java) 使用单独的一轮无工具会话，检查委托、可外发范围、取消及超时。[DraftEdits](../examples/agents/src/main/java/online/putl/example/agents/DraftEdits.java) 处理确认、撤权、冲突和重复回执 |

## 场景验证

| 设计用例 | 主要证据 | 观测结果 |
| --- | --- | --- |
| 01–06、10–11、31–33、36–38 | [任务入口测试](../src/test/java/online/putl/harness/ApprovalModeTest.java)、[原技能测试](../src/test/java/online/putl/harness/SessionSkillsTest.java) | 显式错误模式在模型前拒绝，没有用量。默认项、实例复用、多阶段、技能和用户并发互不串用。同一执行对象最多启动一次 |
| 07、09、12–15、17–20、28 | [批次测试](../src/test/java/online/putl/harness/ApprovalBatchTest.java) | 三读三改两次模型决策、六项工具预算、一份待办。混合批次交接时处理器启动数为零。错批、漏项、重复、空回执、缺失渠道均不派发。取消后保留已取得的引用 |
| 08、11–13、19–21、27 | [资源与调度](../src/test/java/online/putl/harness/ApprovalDispatchTest.java)、[调度基线](../src/test/java/online/putl/harness/ToolSchedulingTest.java)、[取消基线](../src/test/java/online/putl/harness/BatchCancellationTest.java) | 预检期间撤权的项不会送审，排队撤权后无法启动。待办带稳定资源引用，不生成读取证据。撤销外发后停止请求模型 |
| 16–17、22–26、29–30、33–36 | [多稿改写](../examples/agents/src/test/java/online/putl/example/agents/BatchWritingTest.java)、[独立代审](../examples/agents/src/test/java/online/putl/example/agents/ApprovalAgentTest.java) | 按选项确认、二次核对、整批取消、过期、并发提交、部分冲突、超时和撤销均在应用侧验证。直接提交和待确认使用同一写入服务 |
| 37–43 | [发布测试](../src/test/java/online/putl/harness/PublicationRetryTest.java)、[并发写入示例](../examples/workspace/README.md#两个会话同时提交) | 七组发布结果与 [0.4.1 基线](design-0.4.2.md#103-发布场景的基线验证)一致。确认未提交后可立即重试，补齐条件后可重新提出调用。丢失回复的模拟场景由业务操作记录阻止重复写入 |
| 44–45 | [工具工厂](../src/test/java/online/putl/harness/runtime/tool/ToolRegistryTest.java)、[命令与材料隔离](../src/test/java/online/putl/harness/ApprovalBatchTest.java)及下方的编译验证 | 工具只声明一次命令类型。单独配置材料时不可保存原命令，单独开启交接时审核者看不到原命令。无效输入不进入审核 |

**边界。** 表中编号用于定位设计场景。普通、流式模型、审核者和业务存储均为本地模拟。未运行真实模型渠道、浏览器确认界面、外部发布服务、数据库事务或跨进程恢复。同稿多处修改的合并、依赖拆分、委托范围和回执保留期由业务方定义。

**Chat Book 接入。** 只读核对了本地消费端。其依赖仍为 `0.4.1`，`ChatAgent.Exchange` 配置两轮和零次冲突重决策，在检查状态前强制合并用量。迁移时需允许模式无效的 `DENIED` 没有用量。两轮执行完读稿和直接改稿后，若还需模型总结，必须另预留一轮。详见[消费端迁移](design-0.4.2.md#92-用-chat-book-验证实际边界)。本次未改动或运行外部应用。

## 构建与兼容性

使用 JDK 21、Maven 3.9.11 和 Java 17 编译目标。在仓库根目录运行下列命令。依赖已缓存时可加 `-o`。

```powershell
mvn install
mvn -f examples/agents/pom.xml verify
mvn -f examples/workspace/pom.xml verify
mvn -f examples/inspection/pom.xml verify
jdeps --print-module-deps target/suiyi-harness-0.4.2.jar
```

- 从独立源码目录复测核心。312 项中 311 项通过，1 项因 Windows 账户缺少创建符号链接的权限跳过。写作示例 29 项、工作区示例 10 项全部通过。Inspection 工程构建成功，没有单元测试。
- 核心通过 `javac --release 17 -Xlint:all -Werror`，所有类文件主版本为 61，`jdeps` 只列出 `java.base`。无新增运行时依赖。
- Java 17 目标下，普通工具推断为 `Tool<Void>`，修改工具推断为 `Tool<Edit>`。用独立编译样例验证三个注册入口，错误的发布材料函数、为普通工具指定编辑命令材料以及直接调用私有构造器均编译失败。
- 用 0.4.2 正式 JAR 验证了 Coding、Writing、Approval、Proposal、Streaming、Inspection、SharedWorkspace、ConfirmedUpdate、WritingExample、BatchWritingExample 和 ConcurrentEdits 共 11 个入口。旧公开构造器与 `Tool.responding` 已移除，升级需要[修改调用并重新编译](release-0.4.2.md#从-041-升级)。

## 本地开销采样

以下数据来自工具工厂迁移前的 0.4.2 开发阶段，仅作历史参照。使用固定模型与立即返回的内存工具。每次运行在同一 Session 提交一个新任务，每批 1、3、8 项，各用并发上限 1、2、4。比较关闭目录、完全访问、自定义规则整批允许、人工等待四条路径，共 36 组。每组预热 40 次后取 120 次样本。下表摘录每批 3 项的端到端耗时，单位为微秒，单元格表示中位数与第 95 百分位。

| 并发上限 | 关闭目录 | 完全访问 | 自定义允许 | 人工等待至返回待办 |
| --- | ---: | ---: | ---: | ---: |
| 1 | 35 / 50 | 32 / 63 | 36 / 62 | 21 / 44 |
| 2 | 516 / 626 | 313 / 414 | 302 / 407 | 11 / 20 |
| 4 | 406 / 596 | 354 / 597 | 406 / 599 | 9 / 14 |

实际计数在所有组合中一致。关闭目录无提示，完全访问的额外提示为 14 个 UTF-16 码元，两者均无审核或待办。自定义模式每批调用一次审核。三种执行路径均有两轮模型决策。人工等待一轮决策、一次交接、零派发，耗时不含用户决策和后续提交。

该工作负载包含线程池创建与回收，工具本身没有 I/O。样本受 JVM 预热、调度和运行顺序影响，不能据此推断真实渠道性能、token 用量或并发收益。
