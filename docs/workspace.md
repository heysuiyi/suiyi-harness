# 工作区与会话

[设计首页](README.md) · [安装与示例](../README.md) · [模型接入与运行结果](loop.md)

## 目标与边界

[Workspace](../src/main/java/online/putl/harness/Workspace.java) 声明资源、工具、技能和环境限制。应用按已验证的访问范围打开工作区，用 [Conversation](../src/main/java/online/putl/harness/Conversation.java) 继续任务。模型的决策、工具调度与验收由 Harness 执行。

## 如何选择入口

| 需求 | 入口 |
| --- | --- |
| 单次问答或普通工具任务 | `harness.run(text).result()` |
| 复用会话组件、通信和历史 | `harness.conversation(store, inputs...)` |
| 用户浏览资源、指定目标或让多个会话复用提供者 | `harness.openWorkspace(id, verifiedScope)`，随后用 `space.resources()` 和 `space.conversation(store, inputs...)` |

注册 `Workspace.Builder.provider` 后必须通过句柄绑定访问范围。`Workspace.Resource` 是会话初始化组件，业务对象由 `online.putl.harness.resource.Resource` 表示。以下示例假设宿主已经核验用户、工作区和会话归属，并选择了私有日志路径。`selected` 是用户指定的 `ResourceRef`。

```java
var store = ConversationStore.jsonl(privatePath);
try (var space = harness.openWorkspace(workspaceId, verifiedScope);
     var chat = space.conversation(store)) {
    var task = new TaskRequest("总结这一章", List.of(selected), WorkspaceFocus.EMPTY);
    var first = chat.prompt(task).result();
    if (first.status() == RunResult.Status.COMPLETED) {
        var shorter = chat.prompt("缩短到一百字").result();
    }
}
```

应用按已验证用户、工作区和对话隔离存储。空存储首次用于工作区任务时，框架将工作区 ID 写入首条记录。再次读取历史或提交任务时校验这个绑定，切换分支也不能改变它。已有工作区绑定的存储不能交给其他工作区或无绑定入口，已有内容且无绑定的存储也不能直接转为工作区会话。

工作区 ID 只标识工作区。用户身份和会话归属仍由应用验证，日志路径不能直接采信外部输入。省略 `store` 时，每次打开使用新的内存存储。原始消息、工具结果、分支和摘要均属于私有历史，展示内容由应用选择。详见[会话存储与恢复](history.md)。

### 追问与资源范围

单角色模型会话通过 [WorkspaceHistory](../src/main/java/online/putl/harness/WorkspaceHistory.java) 选择能进入下一次请求的内容。模型适配器只需处理工具协议和正文。应用可以显式选择目标，也可以让模型发现资源。

| 当前任务 | 下次追问 |
| --- | --- |
| 用户指定了目标 | 附件优先，其次是选择列表，再其次是当前活动对象。工具发现的其他对象不自动替换用户目标 |
| 用户未指定目标 | 继承同工作区、同角色最近一次已验收任务的焦点。没有既有焦点且最终请求只有一个已读取来源时，可采用这个来源 |
| 模型搜索到 A、B、C | 搜索候选不自动成为焦点。读取 B 后，模型可在符合条件时声明 B 为后续主题 |
| `chat.prompt(TaskRequest.independent("换个话题"))` | 在当前分支建立新的历史边界。后续追问从该任务开始，原始记录仍保留 |

仅当实际路由声明支持正文和工具调用并存、工具选择为自动、输出为文本、本轮有已观察的来源且用户未显式指定目标时，运行时才考虑加入保留声明 `harness_finish`。模型在同一回复中给出正文和这一个声明，`subjects` 只能引用本轮可见的来源代号。空列表保留原主题。普通正文仍能结束任务，未提供有效主题时按默认规则处理。只有声明没有正文，或混入业务调用时，整条回复被拒绝。若任务继续追问，中间声明不生效。

如果请求超过模型窗口，运行时可移除可选声明，再对精简后的完整请求重新授权和估算。仍超限时返回 `CONTEXT_LIMIT`。授权失败直接停止，整个过程不会额外调用模型。

焦点决定下一次追问优先围绕什么资源。历史授权还要核对回答依赖的全部来源。例如上一答对比 A 和 B，即使新焦点为 B，下一轮也不会仅凭 B 的权限重放对比结论。来源不明、超出当前目标或无发送权限的历史会被跳过。已选目标本身失效时，本次请求可能被拒绝。可显式换到仍有权限的目标，或以独立任务重新开始。

持久历史保留完整工具交换。跨任务只把符合条件的问题和最终正文交给模型，摘要也需要其覆盖的前缀满足授权。上一轮的代号、工具调用和审批回执都不能授予当前写权限。应用仍需在执行工具和提交修改时检查身份、目标及版本。参见[资源历史测试](../src/test/java/online/putl/harness/WorkspaceHistoryTest.java)。

### 共享资源与并发调用

同一 `Conversation` 同时只运行一次任务。不同会话可以同时使用同一工作区，句柄只保护生命周期。模型推理、用户确认或业务请求期间不会锁住整个工作区。关闭句柄之前，需让进行中的资源访问结束并关闭所有会话。

`context.tool(read, ExecutionMode.PARALLEL)` 允许独立读取并发执行。处理器和共享服务要支持并发访问，身份与目标使用已绑定的请求数据。授权、角色检查、读取历史更新和资源事件交付由控制线程负责。工具并发上限只在当前运行内有效，跨会话限流由宿主实现。

用户侧 `space.resources().resolveAll(refs)` 按输入顺序返回可见项。提供者可覆盖 `ResourceProvider.resolveAll(access, refs)` 合并同一用途下的查询，用原请求引用作为键。默认逐项委托 `resolve`。派发时的 `USE` 仍单独复核，发送与引用权限分别在 `SEND`、`CITE` 核验。

处理器内暂停和直接完成要求 `SINGLE`。执行前审批支持 `SERIAL` 和 `PARALLEL` 批次。其他会话仍可能同时写入。业务服务在提交点原子验证操作主体、目标版本和必要依赖，将变更与幂等回执一起保存。无法确认写入是否生效时先查回执。参见[双会话示例](../examples/workspace/README.md#两个会话同时提交)。

## 1. 使用者如何接入

只需问答时，提供模型即可。框架使用默认工作区和单 Agent Runtime。已知文章来源时，可以直接把读取工具交给 Harness。

```java
var assistant = Harness.builder().model(modelClient).build();
var reply = assistant.run("你好").result();

var reader = Harness.builder()
        .model(modelClient)
        .tool(readArticleTool)
        .build();

var summary = reader.run("帮我总结这篇文章").result();
System.out.println(summary.message());
```

`run()` 和 `prompt()` 返回惰性的 [RunCall](../src/main/java/online/putl/harness/core/RunCall.java)，调用 `result()` 取得 [RunResult](../src/main/java/online/putl/harness/core/RunResult.java)。宿主检查 `status()` 后决定怎样展示 `message()`。完整结果中的工具记录可能包含私有资料。每次 `harness.run(task).result()` 都会打开并关闭一个临时会话。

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
            c.tool(Tool.of(new Tool.Spec("readIntro", "读取项目介绍", Map.of()),
                    i -> true, i -> Files.readString(readme)));
        }, Path.class)
        .build();

var coding = Harness.builder()
        .model(modelClient)
        .workspace(workspace)
        .build();

try (var chat = coding.conversation(projectPath)) {
    var result = chat.prompt("这个项目是做什么的？").result();
}
```

项目根目录来自本次 `conversation(projectPath)`。同一个 `coding` 可以同时打开两个项目，两个会话中的 `readIntro` 分别访问自己的文件。根规则在打开时读取，README 正文等模型调用后才读取。实际业务还需限制访问范围、文件类型和读取大小。

[终端编程助手](../examples/coding-assistant/README.md) 展示了真实目录读取、文件编辑、命令确认与会话恢复。可用 `--demo` 离线验证。只需观察审批期间的目标切换时，可运行[审批示例](../examples/Approval.java)。

```powershell
mvn verify
java -cp target/classes examples/Approval.java
java -cp target/classes examples/Writing.java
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
| 注册和 `build()` | 在同一构建器第二次注册同名工具时立即报错。通用工具与工作区静态工具的冲突在 `HarnessBuilder.build()` 合并时报告 |
| 打开 `conversation(...)` | 根据宿主输入确定工作区域和访问范围。合并通用声明与本次 `prepare` 提供的资源，先完成注册，再检查必要依赖并初始化 |
| 就绪 | 发现适用规则、技能和可用资料，绑定当前通信渠道。此时可以等待用户消息，无需请求模型 |
| 运行 `chat.prompt(task).result()` | Runtime 根据当前执行者取得工作区视图。工具反馈或环境变化后，下一轮重新选取材料和工具 |
| 关闭 `chat.close()` | 清理本会话的订阅和读取记录。按逆序关闭通过 `context.own(...)` 登记的资源。宿主管理的共享服务仍由宿主关闭 |

动态注册冲突在 `conversation(...)` 返回前报告，失败时清理已登记的会话资源。一个会话可顺序执行多次 `prompt(...).result()`。运行中再次启动其他任务或调用 `close()` 会抛出 `IllegalStateException`。需要中止时，先调用 `call.cancel()`，等当前调用结束后再关闭。

## 3. 资源如何配合

工作区提供轻量的资源注册与查找能力。业务可以继续用构造函数或现有容器组装服务。框架只管理显式注册的能力和本次打开的生命周期，无需扫描类或推断构造函数依赖。

| 协作方式 | 何时使用 | 编程场景 |
| --- | --- | --- |
| 能力共享 | 需要调用其他资源提供的能力 | Skills 和项目规则共用当前工作区的文件系统 |
| 状态共享 | 后续操作需要核对先前的事实 | Edit 根据 Read 留下的记录检查文件版本与读取范围 |
| 行为通知 | 已发生的操作会影响其他资源 | 访问订单模块后，技能和规则提供方发现目录内的新增材料 |
| 上下文贡献 | 资源有材料可供本轮模型使用 | 规则提供指令，技能提供摘要，工具提供参数声明 |

### 复用工作区声明

[WorkspaceModule](../src/main/java/online/putl/harness/module/WorkspaceModule.java) 用 `Workspace.builder().install(read).install(search).build()` 组合。安装同步展开声明，支持嵌套。重复安装会重新执行，同一路径递归安装相同模块会报错。跨模块依赖由初始化器的 `requires` 声明，参见 [Inspection](../examples/inspection/src/main/java/online/putl/example/Inspection.java)。

模块管理声明，应用可以用构造函数或 Spring 装配服务。审批模式由 `HarnessBuilder` 配置，业务工具用 `ReviewSpec` 提供风险等级和审查材料。通信渠道负责显示进度、接收取消信号和交接待确认批次。更换审批方式时可以单独替换 `Approval` 策略。详见[执行前审批](loop.md#执行前审批)。

### 按任务激活技能

```java
var skill = new Skill("proofread", "校对", "检查错别字并引用原句。", Set.of("read"));
var workspace = Workspace.builder()
        .tool(read)
        .skill(skill)
        .install(Workspace.skillLoader())
        .build();
var editor = Harness.builder()
        .agent(new AgentDefinition("editor", "帮助作者校对文章。"))
        .model(client)
        .workspace(workspace)
        .build();
try (var chat = editor.conversation()) {
    var result = chat.prompt("校对开头").skills("proofread").result();
}
```

带技能的工作区需绑定 `AgentDefinition`。上例假设工具名为 `read`。应用用 `skills(...)` 选择本次任务的初始技能，也可以安装 `Workspace.skillLoader()` 允许模型通过 `load_skill` 自行选择。技能的工具依赖只用于检查可用性。技能不会注册额外工具或扩大权限。新任务重新选择技能，审批后恢复沿用原任务的激活列表。

### 能力共享

用 `resource(类型, 工厂)` 在每次打开时绑定能力。用 `resource(名称, 初始化函数, 必需类型...)` 声明依赖它的资源。框架检查完所有声明的依赖后，才依次执行初始化函数。初始化函数通过 `context.get(类型)` 取得能力。相同类型重复绑定会报错，需要多种实现时由业务显式选择。

要在多个应用复用同一段初始化逻辑，可以将它封装成 `new Workspace.Resource(名称, 初始化函数, 必需类型...)`。构建器与自定义 `prepare` 都能通过 `resource(声明)` 注册它。每个会话的可变状态放在初始化函数内创建。

通用的 `tool(...)` 直接复用工具实例。依赖当前用户、文件或文章的工具放在 `prepare` 或初始化函数内创建，捕获本次打开的目标。切勿依赖进程级的“当前目录”或“当前用户”。

资源之间共享的是授权范围内的能力。读取项目规则可以直接使用文件系统，模型若要读取文件，仍需通过对它开放的工具和权限检查。

### 状态共享

工作区按会话绑定资源。可变状态和面向用户的通信渠道应在打开时创建。例如 `Workspace.builder().communication(c -> ...)` 在每次打开时调用工厂。共享服务由宿主明确提供。

| 范围 | 示例 | 可见边界 |
| --- | --- | --- |
| 工作区定义 | 资源创建方式、静态工具声明 | 可供多次打开复用，不保存当前用户或项目路径 |
| 会话 | 已绑定的工作区域、技能目录、通信渠道 | 同一会话跨任务使用，按当前身份和权限过滤 |
| 会话内的角色 | 已读取的资源、版本和正文范围 | 使用完整的 `Role` 作为键。角色标识、指令、工具许可或成果权限不同，就不会共用记录 |
| 一次任务 | 总轮次、已发布成果和提交版本 | 只供本次 `run` 的阶段交接使用。下一次任务从空成果开始 |
| 一个阶段 | 工具观察、调用 ID、输入轨迹 | 各阶段独立创建。即使使用同一个角色也不转发私有观察 |
| 一次模型请求 | 本轮有效指令、可见工具、获准发送的数据 | 当前请求组装完成后即固定，下一轮重新生成 |

Read 和 Edit 通过同一份读取记录配合。记录按会话、执行者和资源标识查找，保留版本与范围。只读了部分正文时，Edit 只能据此核对已读部分。若业务要求确认本轮请求包含某段正文，还需检查[本轮选入的正文证据](loop.md#核对本轮可见的正文)。

`context.reads(role).latest()` 返回本会话中该角色最近一条已验证的 `TextEvidence`。同一结果有多个区间时，以列表中最后一条为准。拒绝、读取失败和没有正文证据的结果不会切换当前资源。`covers(...)` 仍可核对其他资源的已读区间，读到同一资源的新版本时才会替换该资源的旧区间。关闭会话时两类记录一起清空。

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
| Communication | 宿主把当前消息传入 `chat.prompt` | 渠道接收区分角色的进度，提供取消信号和审批答复。宿主转发返回的提问和最终结果 |

`context.contribute` 提供当前环境、可信指令和工具限制。`context.data` 注册按角色和任务选材的 [Contributor](../src/main/java/online/putl/harness/ContextAssembler.java)，可将技能摘要等标为可选数据。必需材料放不下时，在调用模型前返回 `CONTEXT_LIMIT`。默认每次运行最多 16 轮，所有执行阶段共享。每轮默认预算为 65,536 个 UTF-16 单元，按文本块计量。可通过 `maxTurns(...)` 和 `contextBudget(...)` 修改。具体模型协议的 token 限制由接入方核对。

本轮规则和工具来自同一份环境视图。系统指令只来自受信任的指令源。普通文件和工具返回值作为数据处理。隐藏工具只阻止后续调用。应用可注册 `context.authorizingRequests(...)` [复核完整请求](loop.md#撤权后的历史)，拒绝时返回 `DENIED`。

### 文本快照里的局部规则与技能

[SnapshotResources](../src/main/java/online/putl/harness/resources/SnapshotResources.java) 为 `TextSnapshot` 提供两项可独立注册的资源。需要目录层级的应用可以采用这一约定。Redis、Map 等业务入口仍可自行定义地址和选材规则。

```java
var trusted = Set.of("AGENTS.md", "order/AGENTS.md", "tax/AGENTS.md");
var rules = SnapshotResources.instructions("AGENTS.md", 4096,
        (role, path) -> trusted.contains(path));
var skills = SnapshotResources.skillSummaries(".skills", 256,
        (role, path) -> role.id().equals("assistant"));
var workspace = Workspace.builder()
        .resource(TextSnapshot.class, c -> c.input(TextSnapshot.class))
        .resource(rules)
        .resource(skills)
        .resource("reader", c -> c.tool(SnapshotReader.tool("read", () -> c.get(TextSnapshot.class),
                i -> readable.contains(i.call().arguments().get("path")), 4096)), TextSnapshot.class)
        .build();
```

上例的 `readable` 是宿主允许读取的资源地址集合。工具访问、规则信任和技能摘要发送分别授权。规则按根目录到当前目录的顺序加入指令。缺失或空白文件可以跳过，受信任的规则文件超过单文件长度上限时返回 `CONTEXT_LIMIT`，避免截断后继续运行。技能目录只索引直接子级的 `.md` 文件，按给定上限读取首行作为可选数据。两个上限都按 UTF-16 单元计量。

| 当前执行者的读取记录 | 生效规则 | 技能摘要 |
| --- | --- | --- |
| 尚未读取 | 根目录 | 仅根目录下获准的摘要 |
| 读取 `order/OrderService.java` | 根目录和订单目录 | 根目录和订单目录 |
| 改读 `tax/TaxService.java` | 根目录和税务目录 | 根目录和税务目录，移除订单摘要 |

只有最近证据的表示形式为 `text`、资源路径和内容版本与快照匹配时，适配器才选择局部目录，否则只使用根目录。切换局部材料不会抹掉工具历史。业务需要限制旧正文继续发送时，仍需单独配置发送权限。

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

**同一个工具仍然可用，当前目标也可能已改变。** 例如在同一会话里从草稿 A 切换到 B，两个草稿都支持 `edit`。宿主用 `view.target("edit", key)` 为本轮工具绑定目标。标识取自业务状态，可包含资源标识、版本和业务阶段。需要识别离开后又回到原位置的情况时，加上随切换递增的序号。

目标标识由宿主保存，不进入模型请求和输入轨迹。工具在审批前、审批后分别复核本轮标识。标识改变、增加或消失时，旧调用会得到 `DENIED` 观察。其他工具的目标变化不影响本次调用。审批、业务检查和处理器通过 `invocation.target()` 取得原始标识。未绑定目标的工具返回 `Optional.empty()`。`disable` 和 `target` 都检查注册名。引用未知工具或给同一工具声明冲突的目标时，构建本轮视图就会失败，返回 `RUNTIME_FAILED`。

下面的宿主将修改目标固定为本次打开的一个文件。工具要求模型提交预期版本。业务服务提供当前阶段、版本和原子写入操作。宿主通过 `approvalMode` 选择审批策略，通过 `callMaterial` 限定审批器可见的材料。

```java
context.contribute(view -> {
    boolean review = project.inReview();
    view.instruction("phase", review ? "只读评审" : "允许申请修改");
    view.target("edit", project.version());
    if (review) view.disable("edit");
});
context.guard(i -> {
    if (!i.call().name().equals("edit")) return true;
    var expected = i.call().arguments().get("version");
    return expected.equals(project.version())
            && context.reads(i.role()).covers(path, expected, "text", 0, project.length());
});
context.tool(Tool.of(editSpec, i -> project.canEdit(), project::saveIfAuthorizedAndCurrent),
        ExecutionMode.SERIAL, ReviewSpec.of(RiskLevel.HIGH)
                .callMaterial(i -> i.target().orElseThrow()));
```

工具参数通过校验后，Runtime 在审批前和派发时分别检查动态开关、目标和 `guard`。这些检查可能多次执行，应保持无副作用。`Tool.authorize` 负责准入，同步确认使用独立的 [Approval 策略](../examples/Approval.java)。业务需把批准绑定到当前用户、会话、操作、目标版本和本次改动。处理器应使用本次绑定的标识，实际写入处仍需原子地核对版本和权限。

跨请求确认时，`Communication.deferTools` 保存待确认批次。收到 `NEEDS_INPUT` 并核对引用后即可关闭原会话。用户确认时由宿主重新验证身份、目标版本和权限，按业务幂等规则执行。用同一身份、工作区和存储重新打开会话，[记录结果并按需继续](loop.md#审批后的恢复)。处理器主动返回的 `Tool.Result.pause(reference)` 已经启动过工具，由宿主处理[单项提案](../examples/Proposal.java)，不创建可恢复的预检批次。

等待期间如果业务切换到只读评审，宿主应拒绝过期的写入。重新打开时读取最新状态，同时更新指令和工具列表。宿主决策源也可用 `Decision.Ask` 返回 `NEEDS_INPUT` 请求澄清。澄清答复不能充当批准。

## 5. 同一套规范如何用于写作

`path` 表示工作区域内的资源访问地址。代码项目可以用相对文件路径，写作服务可以用文章标识。文章正文存放在数据库、Redis 还是内存 Map，由业务服务决定。

[写作示例](../examples/Writing.java)用一个业务对象表示用户和对话。宿主在打开前验证身份，工作区只给模型提供读取当前文章的工具。

```java
record Address(String user, String conversation) {}

record WritingWorkspace(Map<Address, String> articles) implements Workspace {
    @Override
    public void prepare(WorkspaceContext context) {
        var address = context.input(Address.class);
        var read = new Tool.Spec("readArticle", "读取当前文章", Map.of());
        context.tool(Tool.of(read, i -> articles.containsKey(address), i -> articles.get(address)));
        context.data(ContextAssembler.artifact("draft", 1, false));
    }
}
```

也可以直接使用 `conversation(userId, conversationId)`，在 `prepare` 中通过 `input(0, String.class)` 和 `input(1, String.class)` 取值。`Role` 依次指定标识、指令、允许的工具、可读成果和可写成果。无需交接成果时只需填写前三项。不同用户应打开独立的会话。

```java
var builder = Harness.builder().decisions(decisions).workspace(writingWorkspace);
var writer = builder.build();
var author = new Role("author", "提交草稿", Set.of("readArticle"), Set.of("draft"), Set.of("draft"));
var editor = new Role("editor", "复核草稿", Set.of(), Set.of("draft"), Set.of());
var team = builder.plan((task, tools) -> List.of(
        new AgentPlan.Stage(author, task, CompletionChecks.publishes("draft")),
        new AgentPlan.Stage(editor, "复核已提交的草稿"))).build();

try (var chat = team.conversation(new Address(userId, conversationId))) {
    var result = chat.prompt("润色当前章节，并请编辑复核").result();
}
```

独立写作使用 `writer`，作者和编辑协作使用 `team`。作者通过 `new Decision.Finish(answer, Map.of("draft", text))` 提交草稿。`CompletionChecks.publishes("draft")` 要求本阶段提交非空草稿，否则不会进入编辑阶段。各阶段使用同一个任务且没有额外验收条件时，可以简写为 `AgentPlan.sequence(author, editor)`。`agent(definition)` 和 `plan(plan)` 二选一。

## 6. 验收

在仓库根目录执行 `mvn verify`，按[示例命令](#一个-ide-插件如何打开项目)核对以下三项行为。示例使用本地确定性模型。

| 验收项 | 通过条件 
共用 [AgentLoop](../src/main/java/online/putl/harness/core/AgentLoop.java)。写作使用同一份工作区定义完成单人执行和作者、编辑串行交接。编辑只收到获准共享的草稿，无法读取作者的私有工具历史 | [写作](../examples/Writing.java)、[阶段计划测试](../src/test/java/online/putl/harness/AgentPlanTest.java) |

## 设计参考

参考 [Claude Code 2.1.88 非官方还原仓库](https://github.com/ChinaSiro/claude-code-sourcemap/blob/a8a678cb6244e6770e1e421767ff0987a1d95549/README.md) 的两个案例。一是 [Read 保存读取记录](https://github.com/ChinaSiro/claude-code-sourcemap/blob/a8a678cb6244e6770e1e421767ff0987a1d95549/restored-src/src/tools/FileReadTool/FileReadTool.ts#L1030-L1038) 后由 [Edit 核对文件变化](https://github.com/ChinaSiro/claude-code-sourcemap/blob/a8a678cb6244e6770e1e421767ff0987a1d95549/restored-src/src/tools/FileEditTool/FileEditTool.ts#L275-L309)。二是访问路径触发[技能发现](https://github.com/ChinaSiro/claude-code-sourcemap/blob/a8a678cb6244e6770e1e421767ff0987a1d95549/restored-src/src/tools/FileReadTool/FileReadTool.ts#L575-L590)和[目录规则收集](https://github.com/ChinaSiro/claude-code-sourcemap/blob/a8a678cb6244e6770e1e421767ff0987a1d95549/restored-src/src/utils/attachments.ts#L2163-L2194)。本文的 Java 接口、会话隔离和通知约定属于 suiyi-harness 的设计选择。
