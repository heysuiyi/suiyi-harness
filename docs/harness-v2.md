# suiyi-harness V2 工作区与会话

[设计首页](README.md) · [当前版本使用说明](../README.md) · [0.1.0 运行时](runtime-design.md)

**Workspace 协调资源，Runtime 组织执行，模型决定下一步。** 第二版提供一套构建业务 Harness 的规范和基础实现。开发者可以把项目文件、文章服务和对话渠道接入工作区，用同一套执行机制完成不同业务的任务。

本文对应源码开发版 `0.2.0-SNAPSHOT`。V2 入口位于 [online.putl.harness.v2](../src/main/java/online/putl/harness/v2)，复用原有的 `ModelClient`、`Tool` 和 `RunResult`。已发布的 `0.1.0` 仍使用原有接口。

## 1. 使用者如何接入

只需问答时，提供模型即可。框架使用默认工作区和单 Agent Runtime。已知文章来源时，可以直接把读取工具交给 Harness。

```java
var assistant = Harness.builder().model(modelClient).build();
var reply = assistant.run("你好");

var reader = Harness.builder()
        .model(modelClient)
        .tool(readArticleTool)
        .build();

var summary = reader.run("帮我总结这篇文章");
System.out.println(summary.message());
```

`run` 返回 [RunResult](../src/main/java/online/putl/harness/core/RunResult.java)。宿主检查 `status()` 后决定怎样展示 `message()`。完整结果中的工具记录可能包含私有资料。每次 `harness.run(task)` 都会打开并关闭一个临时会话。

### 一个 IDE 插件如何打开项目

开发者先声明支持的能力。用户选定项目后，工作区才绑定实际目录。下面的宿主只信任所选项目根目录的 `AGENTS.md`，并给模型一个读取固定项目介绍的工具。示例假设宿主管理这个目录和文件。

```java
var workspace = Workspace.builder()
        .resource(Path.class, c -> c.input(Path.class).toAbsolutePath().normalize())
        .resource("project", c -> {
            var root = c.get(Path.class);
            var rules = new ProjectEnvironment(root, Path.of("."), "AGENTS.md", 8192).inspect();
            var readme = root.resolve("README.md");
            c.contribute(view -> {
                view.location(rules.location());
                rules.instructions().forEach(i -> view.instruction(i.source(), i.text()));
                if (!Files.isRegularFile(readme)) view.disable("readIntro");
            });
            c.tool(new Tool(new Tool.Spec("readIntro", "读取项目介绍", Map.of()),
                    i -> true, i -> Files.readString(readme)));
        }, Path.class)
        .build();

var coding = Harness.builder()
        .model(modelClient)
        .workspace(workspace)
        .build();

try (var session = coding.open(projectPath)) {
    var result = session.run("这个项目是做什么的？");
}
```

项目根目录来自本次 `open(projectPath)`。同一个 `coding` 可以同时打开两个项目，两个会话中的 `readIntro` 分别访问自己的文件。根规则在打开时读取，README 正文等模型调用后才读取。实际业务还需限制访问范围、文件类型和读取大小。

[完整编程示例](../examples/v2/Coding.java)使用内存中的项目快照，演示多轮工具调用和局部规则发现。在仓库根目录运行以下命令即可看到每一轮入选的来源。

```powershell
mvn verify
java -cp target/classes examples/v2/Coding.java
java -cp target/classes examples/v2/Writing.java
```

### 三个职责边界

| 组件 | 负责的决定 |
| --- | --- |
| Workspace | 当前处于什么环境，哪些资源可用，资源之间如何共享能力、记录状态、传递通知和提供材料 |
| Runtime | 由一个 Agent 还是团队执行，谁在本轮行动，何时请求模型、检查授权、等待回应、交接和结束 |
| Model | 根据任务和本轮可见信息，选择调用工具、请求澄清或提交结果。宿主通过模型客户端接入具体渠道 |

业务提供资源实现、权限策略和验收条件。框架定义调用时机和行为契约。接入新业务时，核心循环无需了解目录结构、文章表或消息协议。

## 2. 定义与打开工作区

**定义可以复用，打开后的状态归本次会话所有。** `Workspace.builder()` 适合直接组合现有资源。业务也可以实现 `Workspace.prepare(WorkspaceContext)`，在打开时根据业务输入注册资源。两种写法遵循同一套规则。

| 时点 | 工作区的行为 |
| --- | --- |
| 注册和 `build()` | 在同一构建器第二次注册同名工具时立即报错。通用工具与工作区静态工具的冲突在 `Harness.build()` 合并时报告 |
| 打开 `open(...)` | 根据宿主输入确定工作区域和访问范围。合并通用声明与本次 `prepare` 提供的资源，先完成注册，再检查必要依赖并初始化 |
| 就绪 | 发现适用规则、技能和可用资料，绑定当前通信渠道。此时可以等待用户消息，无需请求模型 |
| 运行 `session.run(task)` | Runtime 根据当前执行者取得工作区视图。工具反馈或环境变化后，下一轮重新选取材料和工具 |
| 关闭 `session.close()` | 清理本会话的订阅和读取记录。按逆序关闭通过 `context.own(...)` 登记的资源。宿主管理的共享服务仍由宿主关闭 |

只有打开时才能确定的冲突在 `open` 返回前报告，并清理已登记的会话资源。缺少必需能力的错误会指出资源名和类型。一个会话可顺序执行多次 `run`。运行中再次调用 `run` 或 `close` 会抛出 `IllegalStateException`。需要中止时，先通过通信渠道发出取消信号，等当前调用返回后再关闭。

## 3. 资源如何配合

工作区提供轻量的资源注册与查找能力。业务可以继续用构造函数或现有容器组装服务。框架只管理显式注册的能力和本次打开的生命周期，无需扫描类或推断构造函数依赖。

| 协作方式 | 何时使用 | 编程场景 |
| --- | --- | --- |
| 能力共享 | 需要调用其他资源提供的能力 | Skills 和项目规则共用当前工作区的文件系统 |
| 状态共享 | 后续操作需要核对先前的事实 | Edit 根据 Read 留下的记录检查文件版本与读取范围 |
| 行为通知 | 已发生的操作会影响其他资源 | 访问订单模块后，技能和规则提供方发现目录内的新增材料 |
| 上下文贡献 | 资源有材料可供本轮模型使用 | 规则提供指令，技能提供摘要，工具提供参数声明 |

### 能力共享

用 `resource(类型, 工厂)` 在每次打开时绑定能力。用 `resource(名称, 初始化函数, 必需类型...)` 声明依赖它的资源。框架检查完所有声明的依赖后，才依次执行初始化函数。初始化函数通过 `context.get(类型)` 取得能力。相同类型重复绑定会报错，需要多种实现时由业务显式选择。

通用的 `tool(...)` 直接复用工具实例。依赖当前用户、文件或文章的工具放在 `prepare` 或初始化函数内创建，捕获本次打开的目标。切勿依赖进程级的“当前目录”或“当前用户”。

资源之间共享的是授权范围内的能力。读取项目规则可以直接使用文件系统，模型若要读取文件，仍需通过对它开放的工具和权限检查。

### 状态共享

状态按使用范围保存。共享一个工作区定义不会让不同用户或执行者自动共享历史。

| 范围 | 示例 | 可见边界 |
| --- | --- | --- |
| 工作区定义 | 资源创建方式、静态工具声明 | 可供多次打开复用，不保存当前用户或项目路径 |
| 会话 | 已绑定的工作区域、技能目录、通信渠道 | 同一会话跨任务使用，按当前身份和权限过滤 |
| 会话内的执行者 | 已读取的资源、版本和正文范围 | 默认只供该执行者使用，团队交接时只传递明确获准的成果 |
| 一次运行 | 轮次、调用 ID、工具观察、取消信号 | 每次 `run` 独立创建 |
| 一次模型请求 | 本轮有效指令、可见工具、获准发送的数据 | 当前请求组装完成后即固定，下一轮重新生成 |

Read 和 Edit 通过同一份读取记录配合。记录按会话、执行者和资源标识查找，保留版本与范围。只读了部分正文时，Edit 只能据此核对已读部分。若业务要求确认本轮请求包含某段正文，还需检查[本轮选入的正文证据](typed-runtime.md#核对本轮可见的正文)。

### 行为通知

普通工具返回的字符串只作为工具结果。要让读取参与协作，可以使用 [SnapshotReader](../src/main/java/online/putl/harness/runtime/tool/SnapshotReader.java)，也可以让 `Tool.Reader` 在结果里附上 [TextEvidence](../src/main/java/online/putl/harness/runtime/observation/TextEvidence.java)。下面的工具从本次会话的只读快照中读取获准文件。

```java
var files = context.get(TextSnapshot.class);
context.tool(SnapshotReader.tool("read", () -> files,
        i -> "order/OrderService.java".equals(i.call().arguments().get("path")), 4096));
```

Runtime 先保存工具结果，再把每个通过校验的正文区间记入 `context.reads(role)`，随后同步通知订阅者。通知只携带角色和区间元数据。下面两个订阅者可在各自的初始化函数中独立注册。

```java
context.on(TextEvidence.class, (role, span) -> rules.discoverFor(role, span.resource()));
context.on(TextEvidence.class, (role, span) -> skills.discoverFor(role, span.resource()));
```

`rules` 和 `skills` 是宿主的发现逻辑。它们按角色和来源保存适用范围，自行根据版本更新缓存。内部扫描规则文件不会产生模型读取事件。失败、拒绝或证据无效的读取没有记录和通知。通知处理抛出异常时，已完成的工具观察仍会保留，会话停止使用可能只更新了一部分的资源，修复后需要重新打开。宿主还可用 `context.publish(role, event)` 发送业务事件。订阅者属于受信任的业务代码，必须按执行者隔离各自的私有数据。

### 上下文贡献

**发现资源、加载内容、发送给模型是三个独立决定。** 工作区可以为解析技能描述读取完整文件，Runtime 仍然只向模型提供本轮有用的摘要。

| 资源 | 首次请求可提供的材料 | 何时补充或更新 |
| --- | --- | --- |
| Environment | 当前目录、项目类型、README 是否存在 | 位置或业务阶段变化时刷新 |
| Instruction | 宿主信任的项目规则、当前角色适用的局部规范 | 本轮适用范围变化时重新选择，移除已失效指令 |
| Skill | 当前执行者能调用的技能名称、说明和使用条件 | 发现新技能时更新目录，选用后再提供必要正文 |
| Tool | 名称、用途和参数定义 | 每轮按已注册工具、执行者许可和当前开关的交集筛选 |
| Memory 与资料 | 获准使用的历史摘要、资料地址和已选取的工具结果 | 按任务、版本、权限和预算取用正文 |
| Communication | 宿主把当前消息传入 `session.run` | 渠道接收区分角色的进度，提供取消信号和审批答复。宿主转发返回的提问和最终结果 |

`context.contribute` 提供当前环境、可信指令和工具限制。`context.data` 注册按角色和任务选材的 [Contributor](../src/main/java/online/putl/harness/ContextAssembler.java)，可将技能摘要等标为可选数据。必需材料放不下时，在调用模型前返回 `CONTEXT_LIMIT`。默认每次运行最多 16 轮，所有执行阶段共享。每轮默认预算为 65,536 个 UTF-16 单元，按文本块计量。可通过 `maxTurns(...)` 和 `contextBudget(...)` 修改。具体模型协议的 token 限制由接入方核对。

本轮规则和工具来自同一份环境视图。动态系统指令（Trends）只来自受信任的指令源。普通文件和工具返回值作为数据处理。隐藏工具只阻止后续调用。对历史有发送限制时，由宿主注册 `context.authorizingRequests(...)` [复核完整请求](loop.md#撤权后的历史)，拒绝时返回 `DENIED`。

## 4. 一次读取怎样改变下一轮

假设项目根目录有 `AGENTS.md` 和 `.skills/`，订单模块另有 `order/AGENTS.md` 和 `order/.skills/`。宿主已将这些规则来源列为可信。

1. **打开项目。** 工作区确定根目录和权限，发现根级规则与技能。用户还没发消息，无需读取所有模块源码。
2. **首次请求。** 用户提出“检查订单金额的计算，修正舍入错误”。模型收到当前任务、根级指令、技能摘要及可用工具，自行决定先读哪个文件。
3. **读取文件。** 模型请求读取 `order/OrderService.java`，Runtime 核验工具和目标。读取成功后，工作区根据正文证据保存记录并发布通知。
4. **下一轮决策。** 工作区按访问路径补充适用的订单规则和技能。Runtime 将必要规则、可用技能及工具反馈一起交给模型。必需规则无法加载时，停止依赖这些规则的操作。
5. **提出修改。** Edit 核对读取记录及当前版本。若文件已变更，要求重新读取。若需要用户确认，Runtime 通过当前工作区的通信渠道发起审批，批准后再核对开关、目标和权限。

```mermaid
flowchart TD
    Read["Read 成功读取订单源码"] --> State["记录文件版本与范围"]
    State --> Event["发布文件读取通知"]
    Event --> Rules["发现订单目录规则"]
    Event --> Skills["发现订单目录技能"]
    Read --> Result["返回工具结果"]
    Rules --> Request["Runtime 组装下一轮请求"]
    Skills --> Request
    Result --> Request
    Request --> Decision["模型提出修改"]
    Decision --> Edit["Edit 核对目标和当前权限"]
    State --> Edit
```

### 开关、授权与写入

下面的宿主将修改目标固定为本次打开的一个文件。工具要求模型提交预期版本。业务服务提供当前阶段、版本和原子写入操作。每次构造视图只采样一次阶段。

```java
context.contribute(view -> {
    boolean review = project.inReview();
    view.instruction("phase", review ? "只读评审" : "允许申请修改");
    if (review) view.disable("edit");
});
context.guard(i -> {
    if (!i.call().name().equals("edit")) return true;
    var expected = i.call().arguments().get("version");
    return expected.equals(project.version())
            && context.reads(i.role()).covers(path, expected, "text", 0, project.length());
});
context.tool(new Tool(editSpec, context.communication()::approve,
        i -> project.saveIfAuthorizedAndCurrent(i)));
```

工具参数通过校验后，Runtime 在 `Tool.authorize` 前后分别检查动态开关和 `guard`。这两处检查可能多次执行，应保持无副作用。交互审批只在 `authorize` 中发起一次。未配置审批逻辑的 `Communication.approve` 默认拒绝。业务需把批准绑定到当前用户、会话、操作、目标版本和本次改动。实际写入处仍需原子地核对版本和权限。

等待期间如果业务已单向切换到只读评审，旧调用收到 `DENIED` 观察，处理器不会执行。下一轮同时更新指令和工具列表。单向阶段由业务系统持久化，重新打开时读取最新状态。模型请求澄清时返回 `NEEDS_INPUT`。宿主把问题交给用户，并在下次运行时显式提供获准使用的答复和背景。普通澄清不能充当批准。

## 5. 同一套规范如何用于写作

`path` 表示工作区域内的资源访问地址。代码项目可以用相对文件路径，写作服务可以用文章标识。文章正文存放在数据库、Redis 还是内存 Map，由业务服务决定。

[写作示例](../examples/v2/Writing.java)用一个业务对象表示用户和对话。宿主在打开前验证身份，工作区只给模型提供读取当前文章的工具。

```java
record Address(String user, String conversation) {}

record WritingWorkspace(Map<Address, String> articles) implements Workspace {
    @Override
    public void prepare(WorkspaceContext context) {
        var address = context.input(Address.class);
        var read = new Tool.Spec("readArticle", "读取当前文章", Map.of());
        context.tool(new Tool(read, i -> articles.containsKey(address), i -> articles.get(address)));
        context.data(ContextAssembler.artifact("draft", 1, false));
    }
}
```

也可以直接使用 `open(userId, conversationId)`，在 `prepare` 中通过 `input(0, String.class)` 和 `input(1, String.class)` 取值。下面的作者和编辑使用各自的 `AgentProfile`，只有作者能提交草稿，编辑只有读取权限。

```java
var builder = Harness.builder().model(modelClient).workspace(writingWorkspace);
var writer = builder.build();
var team = builder.runtime((task, tools) -> List.of(
        new HarnessRuntime.Stage(author, task, CompletionChecks.publishes("draft")),
        new HarnessRuntime.Stage(editor, "复核已提交的草稿"))).build();

try (var session = team.open(new Address(userId, conversationId))) {
    var result = session.run("润色当前章节，并请编辑复核");
}
```

独立写作使用 `writer`。作者和编辑协作使用 `team`，两者复用工作区定义。各阶段使用同一个任务且没有额外验收条件时，可以简写为 `HarnessRuntime.sequence(author, editor)`。每个阶段有独立的观察和调用 ID。交接只通过明确提交且可读的成果进行。返回值属于最后执行的阶段，阶段间耗尽轮次或取消时只返回停止状态。

## 6. 实现与验收

首版 [Workspace](../src/main/java/online/putl/harness/Workspace.java) 继续管理内存成果和版本。V2 的 [Workspace](../src/main/java/online/putl/harness/v2/Workspace.java) 定义资源，[Session](../src/main/java/online/putl/harness/v2/Session.java) 管理本次打开的生命周期。[HarnessRuntime](../src/main/java/online/putl/harness/v2/HarnessRuntime.java) 指定单人或串行阶段，由已有的 [Workflow](../src/main/java/online/putl/harness/orchestration/Workflow.java) 执行。

| 顺序 | 交付内容 | 验收条件 |
| --- | --- | --- |
| 1. 定义与打开 | 默认工作区、两种定义方式、能力查找。复用 [ToolCatalog](../src/main/java/online/putl/harness/runtime/tool/ToolCatalog.java) 的注册检查 | 只提供模型即可问答。重名或缺失必需能力时模型调用为零。并行打开两个项目，读取同名文件互不干扰 |
| 2. 状态与通知 | 会话内的读取记录、订阅和关闭。沿用 [TextEvidence](../src/main/java/online/putl/harness/runtime/observation/TextEvidence.java) 对版本和区间的表达 | 失败读取不产生成功记录。重复访问不重复注入规则。关闭一个会话后，其订阅不再收到通知 |
| 3. 上下文贡献 | 由 [RuntimeBinding](../src/main/java/online/putl/harness/RuntimeBinding.java) 取得统一视图，复用 [TurnInputs](../src/main/java/online/putl/harness/TurnInputs.java) 的分类和预算机制 | 首轮只展示必要材料。访问订单目录后，下一轮出现适用规则和技能。撤销发送权限后不再发送旧正文 |
| 4. 修改与授权 | 在 [ToolRegistry](../src/main/java/online/putl/harness/runtime/tool/ToolRegistry.java) 的授权回调返回后补充动态复核 | 审批期间关闭写入，审批请求 1 次，修改处理器执行 0 次。读取后文件变化时不覆盖新版本 |
| 5. 跨业务与运行方式验证 | 提供编程与写作示例，复用 [AgentLoop](../src/main/java/online/putl/harness/core/AgentLoop.java) 和已有交接能力 | 新增写作业务无需改动核心循环。切换单 Agent 和团队无需改写资源。不同执行者的私有历史相互隔离 |

可运行的验收用例见[会话与生命周期](../src/test/java/online/putl/harness/v2/HarnessTest.java)、[资源与权限](../src/test/java/online/putl/harness/v2/WorkspaceCoordinationTest.java)和[单人与团队](../src/test/java/online/putl/harness/v2/HarnessRuntimeTest.java)。当前基础实现提供同步调用和串行交接。目录扫描策略、技能格式、业务阶段持久化、外部写入和聊天协议由接入方负责。

## 设计参考

参考 [Claude Code 2.1.88 非官方还原仓库](https://github.com/ChinaSiro/claude-code-sourcemap/blob/a8a678cb6244e6770e1e421767ff0987a1d95549/README.md) 的两个案例。一是 [Read 保存读取记录](https://github.com/ChinaSiro/claude-code-sourcemap/blob/a8a678cb6244e6770e1e421767ff0987a1d95549/restored-src/src/tools/FileReadTool/FileReadTool.ts#L1030-L1038) 后由 [Edit 核对文件变化](https://github.com/ChinaSiro/claude-code-sourcemap/blob/a8a678cb6244e6770e1e421767ff0987a1d95549/restored-src/src/tools/FileEditTool/FileEditTool.ts#L275-L309)。二是访问路径触发[技能发现](https://github.com/ChinaSiro/claude-code-sourcemap/blob/a8a678cb6244e6770e1e421767ff0987a1d95549/restored-src/src/tools/FileReadTool/FileReadTool.ts#L575-L590)和[目录规则收集](https://github.com/ChinaSiro/claude-code-sourcemap/blob/a8a678cb6244e6770e1e421767ff0987a1d95549/restored-src/src/utils/attachments.ts#L2163-L2194)。本文的 Java 接口、会话隔离和通知约定属于 suiyi-harness 的设计选择。
