# suiyi-harness 0.3.0 实现记录

[详细设计](design-0.3.0.md) · [文档首页](README.md)

本次从 `v0.2.1` 开始，每个功能和对应的测试、记录一起提交。文末对照设计稿第 9 节逐项验收。版本发布和远程推送不在本次变更范围内。

## 基线

实现前执行 `mvn --offline verify`，145 项测试中 144 项通过，1 项跳过。保留 Java 17 编译目标和仅依赖 `java.base` 的运行时。

## 已完成功能

### 01 资源契约和请求快照

定义资源标识、可选版本与选区、授权用途、提供者、工具和结果契约。`TaskRequest` 在发送时复制列表，按显式引用、选区、活动对象的顺序取目标，后台标签不参与。Maven 项目版本已切至 `0.3.0`。`ResourceContractTest` 验证身份、快照和分页边界。

### 02 工作区句柄和用户资源入口

`openWorkspace` 绑定已验证身份，按句柄创建提供者。用户可独立解析和分页发现资源。多个会话独立装配，共享句柄在访问或会话存续时拒绝提前关闭。`WorkspaceHandleTest` 覆盖无模型浏览、命名空间、并发关闭、部分失败回收和异常页。

### 03 任务目标与预算

`Session.run(TaskRequest)` 只向首阶段提供目标，按角色解析并固定版本。模型通过 `ModelRequest.resources().targets()` 获取代号与预算内描述，每轮复核发送权限。`TaskTargetsTest` 验证优先级、跨阶段隔离、无效范围、撤权、版本冲突和可选描述裁剪。

### 04 资源操作与发现

`WorkspaceContext.resourceTools()` 创建普通工具。`on` 只接收本轮获准的目标，审批前后复核身份和范围。`discoveryTool` 隔离查询和翻页代号。成功取用和发现通过 `ResourceEvent` 反馈，`ResourceToolsTest` 验证授权、错误来源、同名候选和跨用户隔离。

### 05 来源核验与最终交付

`Decision.Finish.citing` 选择来源，运行时仅对最后一次请求实际包含的成功反馈复核展示权限。阶段验收读取 `finish.citations()`，只有验收和成果提交都通过后才交付 `RunResult.citations()`。`ResourceCitationTest` 覆盖伪造、预算裁剪、跨阶段重放、直接完成及撤权。

### 06 独立消费端

`examples/inspection` 依赖本次构建的 0.3.0 JAR。新增 `SharedWorkspace` 控制台示例，用两个会话分别处理用户点选和模型发现的目标，再按来源打开原版本。独立 Maven 打包与运行通过，原有 `Inspection` 仍输出 90 秒。

### 07 业务回执与幂等确认示例

独立消费端 `ConfirmedUpdate` 演示由宿主保存提案、重新确认身份和预期版本、按回执幂等提交。示例验证工具开始后取消只核对待处理记录，两次确认只产生一次写入。业务数据仅在示例进程内保存。

### 08 审阅修正 · 重复发现

回归测试复现了重复搜索把两个对象显示为四个候选的问题。阶段内现在按完整引用复用目标代号，按工具、查询和原始游标复用翻页代号。每轮仍从预算内数据重新构建可用集合，重复调用检测恢复生效。

### 09 交叉验收 · 会话和权限变化

`WorkspaceResourceFlowTest` 用同步屏障让两个会话同时处理无搜索、无版本的不同对象，核对通信和事件隔离。还验证了提交后切换焦点、审批期间切换实时目标、取用后撤销发送权限、按引用重新打开时改名、改版及撤权。

### 10 审阅修正 · 投影与来源

回归测试复现了摘要渲染删除原反馈后仍可引用的情况。运行时改为只给完整反馈附加来源，再统一计算上下文预算。被改写或未选入的内容不授予来源、目标和翻页权限，仍对选中的材料执行发送检查。

### 11 接入文档校准

同步首页、工作区、模型适配和详细设计，标明源码版与旧版入口。对实际 JAR 执行 `javac --release 17`，由测试外壳补齐应用方法、外部类和导入后，首页的共享工作区片段及第 7 节三个 Java 片段均编译通过。8 个 Java 示例均可编译与运行，另验证了流式输入缺少结束标记时返回 `MODEL_FAILED`。

### 12 验收负例 · 撤权与越界

补测发现后撤销使用权限、伪造候选为来源、提供者擅自扩大选区以及替换工作区。分别确认业务函数未运行、来源验收拒绝、选区冲突和跨工作区拒绝。

## 验收对照

编号与[设计稿第 9 节](design-0.3.0.md#9-验收标准)一致。测试使用确定性模型。业务状态、授权与确认记录由宿主或测试替身提供。

| 编号 | 验证结果 | 对应测试或独立示例 |
| --- | --- | --- |
| 01 | 旧普通工具、对话与会话回归通过。用 0.2.1 编译的独立类在新 JAR 下正常运行 | [HarnessTest](../src/test/java/online/putl/harness/HarnessTest.java)、[Inspection](../examples/inspection/src/main/java/online/putl/example/Inspection.java) |
| 02 | UI 在无会话、无模型调用的情况下获取候选和资源描述 | [WorkspaceHandleTest](../src/test/java/online/putl/harness/WorkspaceHandleTest.java) |
| 03 | 同一提供者处理两种无版本、无搜索的非文本对象 | [WorkspaceResourceFlowTest](../src/test/java/online/putl/harness/WorkspaceResourceFlowTest.java) |
| 04 | 两个会话并发访问不同目标，关闭其中一个后另一个仍可运行 | [WorkspaceResourceFlowTest](../src/test/java/online/putl/harness/WorkspaceResourceFlowTest.java)、[WorkspaceCoordinationTest](../src/test/java/online/putl/harness/WorkspaceCoordinationTest.java) |
| 05 | 消息显式附加的对象优先于界面焦点，实时目标失配时工具拒绝执行 | [ResourceContractTest](../src/test/java/online/putl/harness/ResourceContractTest.java)、[WorkspaceResourceFlowTest](../src/test/java/online/putl/harness/WorkspaceResourceFlowTest.java) |
| 06 | 同名候选按代号区分，翻页不能跨查询或跨用户，重复搜索不制造重复目标 | [ResourceToolsTest](../src/test/java/online/putl/harness/ResourceToolsTest.java) |
| 07 | 越界引用、旧代号、原始主键及扩大选区都无法派发 | [ResourceToolsTest](../src/test/java/online/putl/harness/ResourceToolsTest.java)、[WorkspaceResourceFlowTest](../src/test/java/online/putl/harness/WorkspaceResourceFlowTest.java) |
| 08 | 发现后撤权、审批中切换目标、观察后禁止外发分别在下一检查点被拦截 | [ResourceToolsTest](../src/test/java/online/putl/harness/ResourceToolsTest.java)、[WorkspaceResourceFlowTest](../src/test/java/online/putl/harness/WorkspaceResourceFlowTest.java) |
| 09 | 解析旧版本得到新版本时报告冲突。实际返回对象不符时无来源、无错误内容外发 | [WorkspaceHandleTest](../src/test/java/online/putl/harness/WorkspaceHandleTest.java)、[ResourceToolsTest](../src/test/java/online/putl/harness/ResourceToolsTest.java) |
| 10 | 描述按数据处理，可选说明按预算移除，必需目标过大时停止 | [TaskTargetsTest](../src/test/java/online/putl/harness/TaskTargetsTest.java) |
| 11 | 拒绝仅发现、伪造、截断、已裁掉、跨阶段或直接完成前不可见的来源 | [ResourceCitationTest](../src/test/java/online/putl/harness/ResourceCitationTest.java)、[ResourceToolsTest](../src/test/java/online/putl/harness/ResourceToolsTest.java) |
| 12 | 来源可在改名后定位。版本变化时报告冲突，撤权后返回不可用 | [WorkspaceResourceFlowTest](../src/test/java/online/putl/harness/WorkspaceResourceFlowTest.java) |
| 13 | 重复确认仅写一次，取消后核对回执，输出失败不重放 | [ConfirmedUpdate](../examples/inspection/src/main/java/online/putl/example/ConfirmedUpdate.java)、[ToolOutcomeTest](../src/test/java/online/putl/harness/ToolOutcomeTest.java)、[StreamingToolTest](../src/test/java/online/putl/harness/core/StreamingToolTest.java) |
| 14 | 初始化失败逆序清理自有对象，活跃会话和用户访问会阻止关闭句柄 | [WorkspaceHandleTest](../src/test/java/online/putl/harness/WorkspaceHandleTest.java) |
| 15 | 独立 Maven 项目通过公开 API 跑通控制台选择、发现、引用跳转和宿主审批 | [SharedWorkspace](../examples/inspection/src/main/java/online/putl/example/SharedWorkspace.java)、[ConfirmedUpdate](../examples/inspection/src/main/java/online/putl/example/ConfirmedUpdate.java) |

## 首轮验证

- 在空白构建目录仅复制 `pom.xml` 和 `src/`，执行 `mvn --offline verify`。179 项测试中 178 项通过，失败和错误均为 0，跳过 1 项。相对基线新增的 34 项测试全部通过。
- [ProjectEnvironmentTest](../src/test/java/online/putl/harness/runtime/environment/ProjectEnvironmentTest.java) 的 `rejectsSymbolicLinksForBothDirectoriesAndRules` 在当前 Windows 账户下缺少创建符号链接的特权。沙箱外单独复核仍跳过，未变更系统权限或放宽断言。
- 全新构建与工作目录中的 `target/suiyi-harness-0.3.0.jar` 包含的 135 个类文件逐字节一致。`jdeps --print-module-deps` 输出 `java.base`。
- 通过工作目录内隔离的 Maven 本地仓库验证 [examples/inspection](../examples/inspection/) 能独立解析 0.3.0 并运行。旧版编译的 `Inspection` 使用新 JAR 运行得到 90 秒、2 轮。复现新消费端见[构建与运行](../README.md#用于其他项目)。

本次未连接外部模型和生产数据源，未发布远程制品。业务成员资格验证、服务端数据过滤、真实事务以及回执的持久化由应用实现。

## 工作区示例与接入复核

参见[本机启动、验收步骤与接入边界](../examples/workspace/README.md)。业务页面、文档解析和决策规则全部位于独立示例中。核心库的依赖仍只有 `java.base`。

### 精简搜索结果

首次复现时，搜索候选只返回标题，发送校验返回带说明的完整描述，导致误报 `DENIED`。修正后只比较实际发送的字段，仍验证名称、类型和非空说明，且不会将检索结果中省略的说明补发给模型。`ResourceToolsTest` 和 `TaskTargetsTest` 覆盖精简结果与授权收紧。

### 读取完整反馈与按请求搜索

原 `SharedWorkspace` 始终查找 South，取用反馈时只留下最后一行。现由任务提取搜索词，读取失败时询问用户。新增 `ModelRequest.sourceText(callId)` 只返回已选入且有可信来源的完整正文，避免业务自行拆分协议文本。已用换行、伪造的来源标记、裁剪及独立消费端验证。

### 独立文档工作区

新增 `examples/workspace` 独立 Maven 项目，读取构建时收录的四份 Markdown。每个章节通过文件、版本和行号定位。`GuideTest` 使用公开 API 验证点选、按输入检索、歧义追问、无权限文件过滤和所有章节的来源回跳。

### 本地示例服务

`WorkspaceExample` 仅监听 127.0.0.1，提供章节目录、预览和任务提交接口。浏览器只收到授权的展示数据和宿主生成的章节键。`WorkspaceExampleTest` 实测受限文档、无效章节、跨站请求、原文换行以及来源重开。

### 交互页面与实测

左侧输入请求，右侧筛选和预览目录。选择候选会同步预览，点击来源按原章节重新解析。修复了候选切换时预览滞后、搜索时误显示绑定目标和图标策略冲突。在 Chrome 的 1360 × 860 和 390 × 844 下验证了摘录、检索、追问、回跳、清空和无结果，两种布局均无横向溢出和控制台错误。

### 同名章节消歧

同一文件内的多个同名标题原先显示为相同选项。现在目录、候选、输入框和已发送的请求都用行号区分。新增回归测试并在桌面及手机尺寸下用两处同名「附注」验证，选择第二处后，摘录和来源都指向第 3 行。

### 示例接入后的验证结果

- 核心库执行 `mvn --offline verify`，181 项中 180 项通过，1 项因 Windows 符号链接权限跳过，失败与错误均为 0。`jdeps --print-module-deps` 输出 `java.base`。
- 通过隔离的 Maven 本地仓库构建两个独立消费端。`examples/workspace` 的 5 项测试全部通过，覆盖 4 份文档中全部 25 节的摘录和来源。`examples/inspection` 的三个入口均运行成功。
- Chrome 桌面与手机尺寸的交互检查均通过。使用确定性规则模型及随示例打包的文档快照，未验证真实模型与生产身份服务。
