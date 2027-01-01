# suiyi-harness 0.4.1 设计 · Agent 身份、模块复用与显式调用

**[0.4.1 正式版](release-0.4.1.md)。** 基线为 [0.4.0 正式版](release-0.4.0.md)（[`f0ab2f3`](https://github.com/heysuiyi/suiyi-harness/commit/f0ab2f3d6f53bbd8fbd4e31cff252eda30db69ef)）。目标环境为 Java 17+，核心继续只依赖 `java.base`。新增接口和[普通 Java 示例](../examples/agents/README.md)已实现。下文的界面、Spring 装配和 Chat Book 迁移为应用侧设计。

**一段对话只绑定一个 Agent。** 在写作对话中，始终由写作助手回复。作者选中文章正文后，可以在编辑器中点击「润色」。审批和独立审稿各有自己的业务入口与执行上下文，不参与聊天。

**一份技能或工具可以供多个 Agent 使用。** `@Agent` 标明身份，应用在配置类中用 0.4.0 的 `WorkspaceModule` 组合各入口需要的技能、工具和环境。写作和审稿共用读稿与事实核查，只有写作对话能提交修改提案。共享的定义只维护一份，每次调用单独绑定用户、稿件和权限。

业务 Service 决定何时调用哪个方法。模型与运行参数交给配置文件。框架继续使用同一套 Harness 执行、授权和计量。

[业务入口](#1-业务入口) · [分层与范围](#2-分层与范围) · [模块装配示例](#32-用同一模块装配不同工作区) · [工作区与生命周期](#4-工作区与生命周期) · [提示词与技能](#5-提示词与技能) · [工具与授权](#6-工具与授权) · [显式审批](#7-显式审批) · [迁移](#8-兼容与迁移) · [验收](#9-验收标准)

## 1 业务入口

### 1.1 聊天输入框与文章选区

**聊天输入框。** 这段对话绑定写作助手。输入框只显示这一个 Agent，模型和审批方式是本次请求的选项。

```text
┌────────────────────────────────────────────────────────┐
│ 请检查当前稿件的错别字。                               │
│                                                        │
│ 写作助手             [默认模型 ▾]  [帮我批准 ▾] [发送] │
└────────────────────────────────────────────────────────┘
```

| 对话中的操作 | 应用的行为 |
| --- | --- |
| 问「开头哪里不通顺」 | 写作助手返回建议。没有待审批的操作时，即使选择了「帮我批准」也不会发起审核 |
| 选择「由我批准」 | 遇到需要确认的操作，展示原文、改动和确认入口 |
| 选择「帮我批准」 | 只有可代审的提案才进入独立审批流程。对话里更新该操作的状态，例如「已代审」或「待你确认」 |
| 选择「仅允许读取」 | 本次关闭修改和提案能力。即使模型请求改稿，也不能进入写入流程 |

界面可以记住上一次选择。每条消息仍要明确提交本次选择，后续切换选项只影响新消息。审批模式缺省时使用「由我批准」。同一对话的助手身份保持不变，模型切换、审批和编辑器操作都不能增加另一个发言者。

**文章编辑器。** 「润色」是选中文章正文后出现的操作。它不占用聊天输入框，也不要求用户输入指令或挑选技能。

```text
文章正文
雨刚停，〔小路上面还留有不少没有干的水迹。〕
              └─ 选区工具栏   [润色]

选区预览
原文   小路上面还留有不少没有干的水迹。
建议   小路上还留着不少水迹。             [应用] [取消]
```

1. 选中非空正文后显示「润色」。只选中、移动或取消选区时，模型调用次数为零。
2. 点击「润色」时，编辑器提交稿件 ID、版本、选区位置和选中原文。应用核验后调用同一个写作 Agent 的选区处理方法，本次使用 `polish` 规范，只生成选区替换建议。
3. 建议在编辑器内预览。应用时核对原文与版本，只替换原选区。取消时不写入。整个过程不发送聊天消息，不新增对话角色，也不改变后续聊天的技能状态。

### 1.2 开发者看到的调用

以下为**业务接口示意**。接口方法由业务命名，参数和返回值沿用业务类型。三个接口都可以作为普通 Java 依赖或 Spring Bean 注入。

```java
@Agent
public interface WritingAgent {
    ChatTurn chat(ChatInput input);
    EditPreview polish(SelectionInput selection);
}

@Agent
public interface ApprovalAgent {
    ReviewOutcome review(ApprovalInput input);
}

@Agent
public interface ReviewAgent {
    ArticleReview review(ReviewInput input);
}
```

`WritingAgent` 默认对应 `writing`，需要固定外部名称时可以写 `@Agent("writing")`。接口只表达业务动作。增加共享工具、替换核查规范或调整轮次时，接口保持不变。

写作 Agent 的两个方法分别由聊天和编辑器调用。审批 Agent 只接收受限的待审材料。作者从文章页面发起独立审稿时，由审稿服务调用 `ReviewAgent.review`，结果交给审稿页面。

下面的伪代码把三个入口分开。完整的状态判断见[显式审批](#7-显式审批)。

```java
// ChatService 只调用这段对话绑定的写作助手。
ChatReply chat(ChatRequest request) {
    var input = messages.verifyAndBind(request);
    var turn = writingAgent.chat(input);
    if (!turn.hasPendingProposal()) return replies.from(turn);
    var status = proposalService.route(input.messageId(), turn.reference());
    return replies.withOperationStatus(turn, status);
}

// ArticleService 只向编辑器返回选区预览。
EditPreview polish(SelectionRequest request) {
    var selection = articles.requireCurrentSelection(request);
    return writingAgent.polish(selection);
}

// ProposalService 只处理已保存的操作，返回操作状态。
OperationStatus route(String messageId, String reference) {
    var proposal = proposals.requirePending(messageId, reference);
    return switch (policy.route(proposal)) {
        case DENY -> proposals.deny(proposal);
        case ASK_USER -> proposals.awaitUser(proposal);
        case REVIEW -> {
            var review = proposals.beginReview(proposal);
            if (!review.acquired()) yield proposals.current(proposal);
            var outcome = approvalAgent.review(review.material());
            yield proposals.resolve(review, outcome);
        }
    };
}
```

`requirePending` 在已认证的用户范围内核对消息和提案，读取发送时保存的审批方式。`beginReview` 原子地取得本次审核权。重复请求取回已有进度或结果，不能再次进入 `review`。审批服务没有聊天消息的写入入口，对话工作区也没有向模型开放调用审批 Agent 的工具。

### 1.3 业务项目的目录约定

```text
src/main/
├── java/…/
│   ├── controller/  ChatController、ArticleController
│   ├── service/     ChatService、ArticleService、ProposalService
│   ├── agent/       WritingAgent、ApprovalAgent、ReviewAgent
│   ├── tool/        ReadDraftTool、ProposeEditTool、SearchTool
│   ├── module/      ArticleModules、FactCheckModule
│   └── config/      AgentConfiguration
└── resources/
    ├── application.yml
    ├── agents/
    │   ├── writing/AGENT.md
    │   ├── approval/AGENT.md
    │   └── review/AGENT.md
    └── skills/
        ├── polish/SKILL.md
        └── fact-check/SKILL.md
```

`agents/` 按身份存放基础提示词，`skills/` 按技能存放工作方法。写作和审稿都引用同一个 `skills/fact-check/SKILL.md`。工具实现也只维护一份。`module/` 是应用组织复用代码的一种方式，简单模块可以直接写成配置类里的方法。

例如增加「标题优化」，可以在编辑器的标题操作中复用写作助手，为该入口安装标题技能。需要查询历史标题时才开放读取工具。需要隔离材料并独立作出判断时，可以像审批服务一样单独调用专业 Agent。

## 2 分层与范围

### 2.1 区分定义与调用

从业务看，一个可调用的 Agent 由身份、工作方法、可执行操作、当前环境和运行配置组成。装配时按变化范围拆开。

```text
WritingAgent
├── 身份             writing 及其基础 Prompt
├── chat             对话工作区
│   ├── 读稿模块     read_draft
│   ├── 核查模块     fact-check 与 search
│   └── 提案模块     propose_edit
├── polish           选区工作区
│   └── 选区与润色   选区原文与 polish，零工具
└── 配置             Model 与 Options
```

| 要素 | 可复用的定义 | 本次调用 |
| --- | --- | --- |
| Agent / Prompt | `AgentDefinition` 持有稳定 ID 与基础指令 | 保持身份稳定，按当前环境补充适用规则 |
| Skill | 名称、说明、正文和工具依赖 | 从入口已安装的技能中激活本次所需的工作方法 |
| Tool | 稳定的操作名称、参数和实现或工厂 | 绑定身份和目标，逐轮判断可见性和执行权 |
| WorkspaceModule | 组合有关联的技能、工具、资源和检查 | 每次安装展开声明，打开会话时执行其中的工厂和初始化器 |
| Workspace | 按入口构建的不可变声明快照 | 绑定已验证的用户、文章、选区、版本和输出渠道 |
| Model / Options | 模型选择规则、默认值与 Agent 级覆盖 | 选定允许的渠道，独立计算本次剩余额度 |

Agent 和模块是多对多关系。同一入口可以安装多个模块，同一模块可以装入多个入口。技能和工具也能分别复用。只需要搜索时可以单独注册 `search`，只需要文风规范时可以单独安装一项不依赖工具的技能。

这里的 Task 是一次业务委托。调用方法及输入说明要做什么，底层使用现有 [TaskRequest](../src/main/java/online/putl/harness/TaskRequest.java)。新增一项任务无需为它创建一组角色、阶段或同名持久化对象。

### 2.2 谁负责什么

```mermaid
flowchart LR
    Chat["聊天输入框"] --> CS["ChatService"]
    CS --> W["WritingAgent.chat"]
    W --> Reply["写作助手的回复"]
    CS -->|有待办| PS["ProposalService"]
    PS -->|允许代审| A["ApprovalAgent.review"]
    A -->|审核意见| PS
    PS --> Status["操作状态"]
    Selection["选中文字后点击润色"] --> AS["ArticleService"]
    AS --> P["WritingAgent.polish"]
    P --> Preview["编辑器选区预览"]
    Article["文章页发起审稿"] --> Review["ReviewAgent.review"]
    Review --> Report["审稿报告"]
```

图中 `WritingAgent.chat` 和 `WritingAgent.polish` 使用同一份 Agent 定义。只有聊天入口能把回复写入对话。编辑器和审批服务各自接收独立结果，不能复用聊天的历史、流式输出通道或消息发送器。

| 层次 | 负责的决定 |
| --- | --- |
| 业务 | Controller 接收请求，Service 决定调用顺序、委托边界、是否写入和交付给用户的结果 |
| 应用装配 | 选择身份、模型和运行参数，用模块组装各入口的工作区，提供业务接口实现和输入输出映射 |
| 框架 | 将声明落实到现有角色、会话、指令和工具机制，执行循环、预算、调度、取消和收尾 |
| 基础设施 | 模型协议、配置文件解析、数据访问、事务、审批记录和幂等回执 |

**0.4.1 的交付范围**包括可选的 Agent 身份声明、受信 Prompt 和 Skill 资源、工作区技能声明、每次任务的技能选择、显式开放的 `load_skill` 工具，以及普通 Java 接入和显式审批示例。写作、代审和审稿是消费端示例，核心没有这些场景枚举。

**继续沿用现有机制。** 同一个运行时服务所有 Agent。无需新增 Agent 循环、全局调度中心、环境事件路由、自动唤醒或持久化恢复协议。Spring Boot 的装配示例通过现有应用容器完成。自动扫描、接口代理、通用 `@Tool` 参数推断和独立 Starter 留到适配层单独验证。

## 3 声明与装配

### 3.1 最小公开接口

下表列出 **0.4.1 新增的接口**。[Agent、AgentDefinition 和 Skill](../src/main/java/online/putl/harness/agent/) 位于 `online.putl.harness.agent`。原有公开类型保留包名和签名。

| 入口 | 约定 |
| --- | --- |
| `@Agent` | 运行期类型注解，只有可选的 `String value() default ""`。缺省时去掉类型简单名末尾的 `Agent`，将驼峰转成小写短横线形式。如 `WritingAgent` 对应 `writing`，`ArticleReviewAgent` 对应 `article-review`。显式名称优先 |
| `AgentDefinition(name, prompt)` | 不可变身份。普通 Java 可直接传入合法 ID 和非空白的受信基础指令 |
| `AgentDefinition.from(Class<?> type)` | 只解析传入类型的 `@Agent`，读取 `agents/<id>/AGENT.md`。缺少注解、无法得到合法 ID 或找不到唯一资源时装配失败 |
| `Skill(name, description, instructions, requiredTools)` | 不可变的工作方法。前三项非空白，依赖复制为不可变 `Set<String>`，无依赖时传空集合 |
| `Skill.from(Class<?> anchor, String id)` | 以应用指定的类定位受信资源，精确读取 `skills/<id>/SKILL.md`。同一实例可供多个模块使用 |
| `Workspace.Builder.skill(Skill)`、`Workspace.skills()` | 按登记顺序加入工作区，`build()` 固定不可变列表。`skills()` 为默认方法，旧实现返回空列表。`prepare` 仍是唯一抽象方法 |
| `Workspace.skillLoader()` | 返回一个可选的 `WorkspaceModule`。安装它才为模型提供申请激活技能的 `load_skill` 工具 |
| `Harness.Builder.agent(definition)` | 用该身份生成单阶段计划。可用第二参数提供已有的 `BiPredicate<ModelRequest, Decision.Finish>` 验收器 |
| `Session.run(TaskRequest task, List<String> skills)` | 指定本次初始技能。原有两个 `run` 入口默认初始集合为空，原 `TaskRequest` 的记录组件保持不变 |

注解和直接构造产生同一种定义。`@Agent` 不持有技能和工具清单，也不创建接口代理。Bean、类路径上的文件和接口方法都不会自动成为模型能力。应用显式传入要装配的对象，Spring 和普通 Java 共用同一套接口。

### 3.2 用同一模块装配不同工作区

沿用 [0.4.0 模块装配](design-0.4.0.md#6-模块装配)。[WorkspaceModule](../src/main/java/online/putl/harness/module/WorkspaceModule.java) 仍只有 `void configure(Workspace.Builder workspace)`。`install`、`tool`、`resource` 和 `communication` 都已存在。**模块只需用新增的 `skill` 声明工作方法**，无需另设 Agent 模块、技能注册中心或按 Agent 反查模块的扫描器。

先看共享的事实核查模块。以下为**应用装配示意**。配置类 `AgentConfiguration` 只加载一份核查规范和一份润色规范。`searchTool` 是应用提供的 [Tool](../src/main/java/online/putl/harness/runtime/tool/Tool.java)，工具名为 `search`。本例只检索公共资料，工具无请求状态，可以并发复用。

```java
private final Skill factCheck = Skill.from(AgentConfiguration.class, "fact-check");
private final Skill polish = Skill.from(AgentConfiguration.class, "polish");

@Bean
WorkspaceModule factCheckModule(@Qualifier("searchTool") Tool searchTool) {
    return workspace -> workspace.skill(factCheck).tool(searchTool);
}
```

读稿依赖当前用户和文章，因此共享创建工具的工厂。检索涉及私有资料时同样处理。下例沿用 [0.4.0 的能力绑定方式](design-0.4.0.md#62-模块之间通过能力协作)。`chatBinding` 和 `reviewBinding` 分别从各自核验过的输入提供 `DocumentReader`。`readDraft` 创建绑定当前读者和目标的工具，并登记相应的可见性和外发检查。

```java
WorkspaceModule articleModule = w -> w.resource("article-reader", ctx -> {
    var reader = ctx.get(DocumentReader.class);
    ctx.tool(readDraft(ctx, reader));
}, DocumentReader.class);
```

在配置类里把同一份 `articleModule` 和 `factCheckModule` 交给两个独立的构建器。以下并列展示四个工作区工厂的装配顺序，省略 Bean 方法签名。`editModule` 负责按本次权限登记提案工具，`selectionModule` 和 `approvalMaterials` 只提供各自的受限材料。`noTools` 是应用复用的零工具策略，见[工具与授权](#61-如何开放一个业务方法)。

```java
var chatWorkspace = Workspace.builder()
        .install(chatBinding)
        .install(articleModule)
        .install(factCheckModule)
        .install(editModule)
        .build();

var reviewWorkspace = Workspace.builder()
        .install(reviewBinding)
        .install(articleModule)
        .install(factCheckModule)
        .install(Workspace.skillLoader())
        .build();

var selectionWorkspace = Workspace.builder()
        .install(selectionModule)
        .skill(polish)
        .install(noTools)
        .build();

var approvalWorkspace = Workspace.builder()
        .install(approvalMaterials)
        .install(noTools)
        .build();
```

| 业务方法 | 身份 | 已安装的技能 | 可能出现的工具 | 本次如何启用技能 |
| --- | --- | --- | --- | --- |
| `WritingAgent.chat` | `writing` | `fact-check` | `read_draft`、`search`、`propose_edit` | 普通聊天不预选。业务要求核查时由服务端指定 |
| `WritingAgent.polish` | `writing` | `polish` | 无 | 点击选区「润色」后首轮启用 |
| `ReviewAgent.review` | `review` | `fact-check` | `read_draft`、`search`、`load_skill` | 独立审稿时可由模型申请核查 |
| `ApprovalAgent.review` | `approval` | 无 | 无 | 只根据受限材料返回意见 |

**按需要选择复用范围。** 新增一个使用者时，只调整它的工作区，已有 Agent 的接口、技能文件和工具实现保持不变。

| 新入口需要什么 | 如何装配 |
| --- | --- |
| 同一套核查规范和搜索实现 | `.install(factCheckModule)` |
| 只用搜索工具 | `.tool(searchTool)`，不带入核查规范 |
| 同一套核查规范，使用内部资料库 | `.skill(factCheck)`，由该入口另行登记符合 `search` 契约、绑定本次访问范围的工具 |
| 同一工作区内两项技能都依赖搜索 | 外层只注册一次 `search`，两个技能分别用 `requires-tools` 声明依赖，避免两个子模块各自注册一次 |

**同一工作区内的冲突按原规则处理。** `install` 在当前位置同步展开，子模块共享当前构建器。只按对象身份拒绝当前路径上的递归。重复安装会再次展开，框架不按类名或 Bean 名去重。装配失败后丢弃该构建器。

| 发生位置 | 处理 |
| --- | --- |
| 同一工作区重复声明技能 ID | 第二次 `skill(...)` 立即失败，即使是同一实例。不同工作区可以各装一次 |
| 工具重名 | 同一构建器的静态工具在登记时失败。Harness 与工作区的静态工具在 `Harness.Builder.build()` 合并时检查。会话工具在 `ctx.tool` 登记时检查 |
| 资源依赖和通道 | 按类型绑定能力，在所有初始化器执行前统一检查 `requires`。初始化器同名仍逐个执行。每个会话最多绑定一个通信通道 |
| 多个模块都限制权限 | `disable` 取并集，`guard` 和 `authorizingRequests` 分别按登记顺序做短路逻辑与，后装模块无法撤销之前的拒绝 |

完整规则见 [0.4.0 声明合并表](design-0.4.0.md#64-不同声明采用不同的合并规则)。组合多个模块要在一个 `Workspace.Builder` 上调用 `install`。连续调用 `Harness.Builder.workspace(...)` 只保留最后一个工作区。

### 3.3 一份身份绑定两个业务入口

以下为**提议的 Spring 装配示例**。在同一个配置类中复用上节的 `factCheck` 和 `polish`，通过 `@Qualifier` 区分两个工作区。`writingModel` 可安全共享，本例未注册资源提供者。

```java
private Harness bind(AgentDefinition identity, Workspace workspace,
                     ModelClient model, HarnessOptions options) {
    return Harness.builder().agent(identity).workspace(workspace)
            .model(model).options(options).build();
}

@Bean
WritingAgent writingAgent(ModelClient writingModel, HarnessOptions writingOptions,
                          @Qualifier("chatWorkspace") Workspace chatWorkspace,
                          @Qualifier("selectionWorkspace") Workspace selectionWorkspace) {
    var identity = AgentDefinition.from(WritingAgent.class);
    var chat = bind(identity, chatWorkspace, writingModel, writingOptions);
    var editor = bind(identity, selectionWorkspace, writingModel, writingOptions);

    return new WritingAgent() {
        @Override public ChatTurn chat(ChatInput input) {
            try (var session = chat.open(input)) {
                var result = input.requiresFactCheck()
                        ? session.run(input.task(), List.of(factCheck.name()))
                        : session.run(input.task());
                return ChatTurn.from(result);
            }
        }

        @Override public EditPreview polish(SelectionInput selection) {
            try (var session = editor.open(selection)) {
                var task = new TaskRequest("仅润色给定选区，返回替换文本");
                return EditPreview.from(selection, session.run(task, List.of(polish.name())));
            }
        }
    };
}
```

两个 Harness 复用 `writing` 的身份和运行配置。每次调用只打开所选入口的一份会话。普通 Java 直接传入对应对象即可，接口实现和装配顺序相同。

- 聊天工作区从 `ctx.input(ChatInput.class)` 绑定对话材料和输出通道。`requiresFactCheck()` 由 `ChatService` 根据已核验的稿件业务规则设置，普通对话为假。客户端不传技能或开关。读稿与提案工具按会话登记，只读消息不登记提案工具。
- 选区工作区从 `ctx.input(SelectionInput.class)` 取得应用核验过的快照，只把选中文字通过 `context.data` 作为必需数据提供。不装配聊天历史、整稿工具或写入能力。仅当执行完成并取得合法的替换文本时才生成预览。目标和原文取自输入快照，模型不能改写目标位置。

若应用已使用资源提供者，选区可用带版本和 [Selector](../src/main/java/online/putl/harness/resource/Selector.java) 的 [ResourceRef](../src/main/java/online/putl/harness/resource/ResourceRef.java) 表达。先核验身份、成员关系和选区，再将唯一目标放入 [WorkspaceFocus.selected](../src/main/java/online/putl/harness/resource/WorkspaceFocus.java)，显式附件留空。

```java
try (var space = editor.openWorkspace(workspaceId, verifiedScope);
     var session = space.openSession(selection)) {
    var focus = new WorkspaceFocus(Optional.empty(), List.of(selection.ref()), List.of());
    var task = new TaskRequest("仅润色给定选区，返回替换文本", List.of(), focus);
    return EditPreview.from(selection, session.run(task, List.of(polish.name())));
}
```

引用只定位目标。[StageResources](../src/main/java/online/putl/harness/StageResources.java) 提供的描述和代号不等于文章正文。应用仍须提供获准使用的选区原文。缺少选区、版本过期或原文不匹配时，在发起模型调用前停止，不能回退到活动文章全文。

### 3.4 配置文件与 Bean

以下为**应用侧配置示意**，沿用 [0.4.0 的配置分组](design-0.4.0.md#5-强类型配置)。模型名由应用解析成 `ModelClient`，核心不读取 YAML 或创建供应商客户端。

```yaml
suiyi:
  harness:
    model: primary
    runtime:
      max-turns: 4
    agents:
      writing:
        runtime:
          max-turns: 2
          max-conflict-replans: 0
        tools:
          failure-policy: STOP
        context:
          max-context-units: 16384
      approval:
        model: reviewer
        runtime:
          max-turns: 1
```

- Spring 应用可用 `@ConfigurationProperties` 绑定外部值，在 `@Configuration` 中选择模型、安装模块并绑定业务接口。配置文件按 Agent ID 覆盖运行参数，无需重复列举技能和工具。`tools` 只调整执行参数，不能增加工具授权。
- 选项逐字段合并。框架默认值、应用公共值、Agent 覆盖值、实例 Builder 的直接设置依次提高优先级。公共值和 Agent 覆盖值可以依次传给 `options(...)`。保留未设置状态，最后再由 [HarnessOptions](../src/main/java/online/putl/harness/config/HarnessOptions.java) 推导默认值。
- 上例未指定 `maxToolCalls`，写作实例的总上限跟随最终轮数为 2。审批工作区不安装工具，不能用无效的 `maxToolCalls=0` 表达。部署或租户硬上限由应用核对 `resolvedOptions()` 后执行。
- 用户选择的模型只能在该 Agent 允许的渠道内解析。写作模型的选择不会传给审批 Agent。渠道窗口、输出预留和估算器随实际模型绑定。请求级路由、预览、取消信号只属于本条消息。
- 现有适配器如果持有请求状态，可以在每次调用时用已解析的定义和配置构建 Harness。也可以为每个固定渠道预先装配线程安全的实例。严禁把当前用户或可变渠道状态缓存到共享定义中。

## 4 工作区与生命周期

### 4.1 一个声明如何进入已有运行时

0.4.0 已能用以下代码给一个助手绑定身份和工具范围。示例中的 `model`、`workspace`、`options` 与 `prompt` 由应用提供。

```java
var role = new Role("writing", prompt, Set.of("read_draft", "propose_edit"));
var writer = Harness.builder()
        .model(model)
        .workspace(workspace)
        .options(options)
        .runtime(HarnessRuntime.sequence(role))
        .build();
```

`agent(definition)` 复用同一个 [HarnessRuntime.Plan](https://github.com/heysuiyi/suiyi-harness/blob/v0.4.1/src/main/java/online/putl/harness/HarnessRuntime.java)。上例的工具名是手写的固定集合。新入口在生成阶段时使用当前会话实际登记的工具名，因而能包含读稿模块打开会话时才创建的工具。省略自定义验收器时，计划等价于以下片段。

```java
HarnessRuntime.Plan plan = (task, registeredTools) -> {
    var role = new Role(definition.name(), definition.prompt(), registeredTools);
    return List.of(new HarnessRuntime.Stage(role, task));
};
```

| 时点 | 沿用的代码 | 0.4.1 的处理 |
| --- | --- | --- |
| 装配工作区 | [Workspace.Builder](../src/main/java/online/putl/harness/Workspace.java) | `install` 展开声明，`build` 固定技能顺序、静态工具、提供者工厂和准备步骤。此时没有用户和当前稿件 |
| 构建 Harness | [Harness.Builder](../src/main/java/online/putl/harness/Harness.java) | 解析模型与配置，合并静态工具，保存身份和单阶段计划。显式 `runtime(plan)` 与 `agent(...)` 互斥，无论设置顺序如何均在构建时报告冲突。本版有技能声明的工作区须绑定 `agent(...)`，构建时检查 |
| 打开会话 | [WorkspaceContext](../src/main/java/online/putl/harness/WorkspaceContext.java) | 执行 `prepare`。有技能时，在 `initialize` 前按会话绑定内部技能状态和指令贡献者。初始化器登记动态工具。所有初始化完成后，用 `toolNames()` 核对依赖，确定本会话可选的技能 |
| 提交任务 | [Session](https://github.com/heysuiyi/suiyi-harness/blob/v0.4.1/src/main/java/online/putl/harness/Session.java)、[TaskRequest](../src/main/java/online/putl/harness/TaskRequest.java) | 取得会话执行权后复制并校验初始选择，仍走 `runtime.run(context, task)`。显式附件、选区、活动对象的目标优先级不变 |
| 生成计划 | [Plan / Stage](https://github.com/heysuiyi/suiyi-harness/blob/v0.4.1/src/main/java/online/putl/harness/HarnessRuntime.java)、[Role](../src/main/java/online/putl/harness/Role.java) | `Plan.stages` 使用初始化后的注册名生成一个角色和一个阶段。验收器沿用现有约定，默认不读写跨阶段成果 |
| 每轮决策 | [WorkspaceTurn](../src/main/java/online/putl/harness/WorkspaceTurn.java)、[AgentLoop](../src/main/java/online/putl/harness/core/AgentLoop.java) | 重算环境、技能指令和可见工具，复用请求授权、预算、模型调用、工具派发和验收 |
| 返回 | [RunResult](../src/main/java/online/putl/harness/core/RunResult.java) | 返回原始执行结果。应用将状态映射为业务结果，保留待办引用、失败、引用来源、用量和必要诊断 |

**工具上限由该入口的装配决定。** `registeredTools` 包括该 Harness 上显式添加的 `Harness.Builder.tool`、所选工作区的静态工具和本次会话登记的 `ctx.tool`。空集合表示零工具。其他工作区和容器里的 Bean 不参与合并。为便于审查，示例把所有工具集中在入口工作区，公共 Harness 工厂只设置身份、工作区、模型和参数。安装模块可能增加该入口可见的工具，新增写操作时应单独成模块，避免把它附带给所有读稿方。

0.4.0 的 `HarnessRuntime.single()` 继续使用 `assistant`。启用新入口后身份来自定义，按角色 ID 过滤资料和权限的应用需核对相应映射。已有手工限定 `Role.allowedTools` 的业务要先按原许可范围拆分模块或保留显式计划，不能直接把所有工具迁入同一个工作区。

### 4.2 状态归谁所有

**应用对话与框架会话分开管理。** 应用在创建对话时绑定唯一的 `agentId`。发送消息时按对话记录核对该身份。客户端不能在后续消息中指定第二个 Agent 或切换发言者。应用可按消息打开短生命周期的 `Session`，对话身份不随之改变。选区预览、审批任务和审稿任务均不注册为这段对话的参与者。

| 生命周期 | 可以复用的内容 | 结束时的处理 |
| --- | --- | --- |
| 应用装配 | 不可变的身份、技能、工作区快照、运行参数、无状态工具和线程安全的工厂 | 新建工作区或替换配置只影响后续绑定到它的调用 |
| 工作区句柄 | 经验证的身份范围、资源提供者及其拥有的资源 | 该句柄的会话和资源访问全部结束后再关闭 |
| 会话 | 业务输入、通信、资源实例、按角色保存的读取记录、工具绑定和可选技能目录 | 关闭时清理。一个会话同一时间只允许一次运行 |
| 一次任务 | 初始和后续激活的技能、额度、阶段成果、提案引用 | 包括暂停、异常和取消在内，所有出口均清空本次激活状态 |
| 一轮 | 当前可用工具、目标、规则、选中的证据和额度快照 | 下一轮重新采样。工具派发时仍要核对当前目标 |

模块的 `configure` 只安排声明。带用户、凭据、文章目标或可变状态的工具在各自的会话中创建。能力工厂按登记顺序执行，跨模块依赖放到带 `requires` 的初始化器中。创建时用 `ctx.own(...)` 登记会话拥有的资源，打开失败时同样逆序释放。宿主负责关闭共享服务。

技能贡献者和加载工具引用同一份会话私有状态。`Session.run` 取得执行权后设置本次选择，在 `finally` 中先清空再释放执行权。被拒绝的并发调用不能影响正在执行的任务。框架不能向 `open(Object...)` 追加隐式参数，否则会破坏 `ctx.input(SomeType.class)` 对单一输入的约定。也不能把动态技能拼进 `Role.instructions`，因为 [WorkspaceContext.reads](../src/main/java/online/putl/harness/WorkspaceContext.java) 按完整的 `Role` 保存读取记录。

同一篇文章可以被不同业务入口引用，每个入口只取得获准使用的材料。当前 [OpenWorkspace](../src/main/java/online/putl/harness/OpenWorkspace.java) 绑定了创建它的 Harness。不同 Harness 可以对同一逻辑工作区分别打开句柄，审批服务也可以仅传入独立的只读材料。

### 4.3 多阶段任务与独立调用

- **一个任务内的固定分工**继续使用 `runtime(plan)`。例如先生成候选再独立审稿，两个 Stage 共用一次运行的模型轮次、工具总额和冲突重决策额度，只通过获准的成果键交接。
- **独立的业务调用**由相应 Service 发起。例如写作任务返回修改提案并关闭会话后，审批服务才检查是否需要代审。两次调用各有独立会话、模型、预算和结果。若产品对整条消息还有总费用或时限约束，Service 在调用前检查余额和取消信号，分别计量两次真实调用。

## 5 提示词与技能

### 5.1 身份保持稳定，场景按轮变化

`agents/writing/AGENT.md` 示例只描述长期职责。

```markdown
你是作者的写作助手。讨论文章时给出建议。按本次任务指定的范围提供修改建议。
保留作者的立场。未收到业务服务的保存回执时，不声称文章已经保存。
```

编辑器发起选区操作、工具读到原文或完成检索后，业务可以用 0.4.0 已有的工作区贡献者改变本次任务的下一轮提示。以下片段中的 `state` 只读取本次调用已绑定的状态，`prompts` 提供受信模板。

```java
context.contribute(view -> {
    if (state.isSelectionEdit()) {
        view.instruction("writing/scope", prompts.selectionOnly());
    }
    if (state.hasReadDraft()) {
        view.instruction("writing/after-read", prompts.editFromEvidence());
    }
});
```

每次构造 [WorkspaceView](../src/main/java/online/putl/harness/WorkspaceView.java) 都从空视图开始。选区规则只在该次编辑任务中生效。单纯移动光标不会改变聊天提示词。互斥场景先选定一份模板再贡献，同一视图同一来源不能写入不同文本。用户输入、选区原文和网页摘录始终按任务或数据传入。

### 5.2 受信资源约定

`AgentDefinition.from` 只加载 `agents/<id>/AGENT.md`。`Skill.from` 单独加载 `skills/<id>/SKILL.md`。两个入口都只读取应用明确指定的受信资源。下面是只用于选区的 `skills/polish/SKILL.md`。

```markdown
---
name: polish
description: 在保留原意的前提下润色选区
---
只处理本次提供的选区原文。保留事实、数字、引用和语气。
只返回可替换该选区的文本，不补写前后段落。
```

写作与审稿共同使用 `skills/fact-check/SKILL.md`。需要的检索工具由配置类装配，技能文件不提供工具实现。

```markdown
---
name: fact-check
description: 核对可验证的事实并标明证据
requires-tools: [search]
---
逐项列出待核查的陈述，依据获准使用的来源核对。
区分已证实、存在分歧和证据不足，保留可追溯的出处。
```

- Agent 与技能 ID 使用小写字母开头，后续为小写字母、数字或短横线。工具名沿用 `Tool.Spec` 的规则。先校验 ID 再定位资源。请求和模型均不能指定资源路径、类名、远程地址或指令正文。
- 默认加载器接受 UTF-8 和 LF / CRLF。技能头部限定为两个独占一行的 `---` 之间的单行 `name`、`description` 和可选 `requires-tools`。依赖用方括号内逗号分隔的工具名表示。拒绝未知键、重复键、嵌套结构和不完整头部。需要其他格式的应用可直接构造 `Skill`。
- 读取定义时，缺失、同路径多份、空白正文、技能名与目录不符、依赖名称非法均报装配错误。重复 ID 在工作区登记时检查。错误指明资源 ID 与来源，不包含正文。未引用的资源不参与装配。
- 文件内容可以在装配时缓存，**按需加载指按需进入模型上下文**。示例、附件和 `references/` 下的资料仍由工作区按使用目的提供。框架不递归展开文件、不执行技能目录中的脚本，也不把用户上传的同名文件升级成指令。

现有 [SnapshotResources.skillSummaries](../src/main/java/online/putl/harness/resources/SnapshotResources.java) 只索引指定目录直接子级的 `.md` 首行，按可选数据发送。它和应用发布的技能包分别处理，继续保留原有目录发现、作用域与授权语义。

### 5.3 技能由业务入口或模型激活

**工作区决定能选哪些技能，任务决定本次使用哪些技能。**

1. **配置时安装。** `Workspace.Builder.skill` 按模块展开顺序收集受信定义。安装本身不向模型发送正文，不调用工具，也不开启模型选技能的能力。
2. **打开会话时检查依赖。** `resource(..., requires)` 检查初始化器需要的 Java 类型。`requires-tools` 检查技能需要的工具名，等所有 `ctx.tool` 注册完成后再判断。缺少任何依赖，该技能在本会话不可选，其他技能仍可用。依赖不触发模块安装，也不授予工具调用权。
3. **执行任务时激活。** 只有激活的正文才进入指令。初始选择和后续选择按 ID 合并去重，按工作区安装顺序组装。技能不改变角色、已注册工具或审批模式。

| 谁选择 | 入口 | 生效时间与成本 |
| --- | --- | --- |
| 编辑器操作 | 选中正文后点击「润色」，应用把该操作映射到 `polish` | 第一轮生效，不增加额外模型轮次或工具调用。选择文字本身不激活技能 |
| 业务 Service | 例如稿件业务规则要求核查时，写作入口调用 `session.run(task, List.of(factCheck.name()))` | 第一轮生效。普通 `session.run(task)` 不主动选择技能 |
| 模型 | 独立审稿工作区安装了 `Workspace.skillLoader()`，模型可请求 `load_skill(name="fact-check")` | 消耗一次工具调用额度，下一轮起生效 |

聊天请求不接收 `skills` 参数。对话工作区没有安装 `polish` 和加载工具。用户在对话里提及「润色」时，助手可以给出建议或提示作者在编辑器中选中文本，不能据此代替作者点击选区操作。

初始选择全部校验通过才开始。未使用 Agent 定义却传入非空选择，按入口误用抛出 `IllegalStateException`。不存在、该入口未安装或缺少依赖的技能统一返回 `DENIED`，不尝试模型和工具，不泄露其他工作区的目录。按轮临时禁用某个工具不会删除已激活的规范。例如审稿已取得检索结果后可以关闭重复搜索，后续仍按核查规范引用证据。

**[`load_skill` 的会话实现](../src/main/java/online/putl/harness/SessionSkills.java)**

1. `Workspace.skillLoader()` 通过普通模块登记会话初始化器，依赖框架为已声明技能的工作区绑定的会话私有状态。未安装任何技能却单独安装加载器时，打开会话在依赖检查阶段失败。初始化器用 `ctx.tool` 登记普通 `Tool.responding`，公开必填参数 `name`，执行模式 `SINGLE`。重名按原规则失败。原有同名工具不自动获得技能加载行为。
2. 只展示本入口已安装且本会话依赖齐备的技能摘要。全部缺少依赖时不发目录，视图隐藏加载工具。模型选择时按同一份目录再次检查。不存在或越界时产生 `DENIED` 工具观察，参数名不合规时产生 `INVALID_ARGUMENTS`。不接受模型传入提示词、工作区 ID 或授权范围。
3. 成功后更新本次激活集合，用 `Tool.Result.next` 返回简短确认。下一轮加入受信正文，工具反馈里不复制正文。使用新调用 ID 重复加载已激活技能时集合不变，派发仍消耗额度。原调用 ID 重用仍按 `DUPLICATE_CALL` 处理。
4. 不新增 `Decision` 分支。与其他工具混批时沿用整批检查。最后一轮才加载成功会耗尽决策轮次并返回 `TURN_LIMIT`，不会自动追加一次推理。业务可通过初始选择消除这项成本。

### 5.4 上下文组装与两级预算

沿用 [TurnInputs](../src/main/java/online/putl/harness/TurnInputs.java) 和 [ContextAssembler](../src/main/java/online/putl/harness/ContextAssembler.java) 的顺序。环境指令在前，随后是非空角色指令、任务和按现有规则选取的数据。指令顺序不承担权限控制。

| 内容 | 模型请求中的来源和类型 | 预算处理 |
| --- | --- | --- |
| 基础 Prompt | `role`，`INSTRUCTION` | 必需 |
| 当前场景与激活的技能正文 | `view.instruction` 产生 `@rule/writing/…`、`@rule/agent/skill/<id>`，`INSTRUCTION` | 必需，正文不得截断 |
| 用户目标 | `task`，`TASK` | 必需 |
| 技能名称和说明 | `context.data` 贡献 `agent/catalog/<id>`，`DATA` | 仅安装加载器的工作区发送可选目录，摘要为必需数据。业务直接指定技能时不需要加载器 |
| 资源描述、事实、工具和历史 | 沿用 `@resource/…`、`@fact/…`、`@tool/…`、`@observation/…` | 保留原有必需项和历史分组选取规则 |

必需项放不下时在当轮模型调用前返回 `CONTEXT_LIMIT`。一次加载若已完成，下一轮预算不足也不能去掉技能正文继续执行。模型适配器按 [ModelRequest](https://github.com/heysuiyi/suiyi-harness/blob/v0.4.1/src/main/java/online/putl/harness/client/ModelRequest.java) 的 `messages()`、`tools()` 和 `observations()` 各发送一次，避免再次拼接同一份 Prompt、工具说明或历史。外发授权后，`requestBudgetForTurn` 和模型取得同一份 [TurnBudget](../src/main/java/online/putl/harness/client/TurnBudget.java)，渠道估算包含实际模板和协议开销。

## 6 工具与授权

### 6.1 如何开放一个业务方法

业务方法留在原有服务。工具适配器负责把模型参数、工作区核验过的目标与业务方法接起来。下面用 **0.4.0 已有接口**展示如何申请一次改稿。应用提供不可变的 `Edit`、会话范围的 `policy` 和 `proposals`。

```java
var propose = Tool.bound(
        new Tool.Spec("propose_edit", "提交稿件修改提案", Map.of()),
        Edit.class, Edit::isValid,
        (invocation, edit) -> policy.canPropose(invocation.target(), edit),
        (invocation, edit, progress) -> {
            var key = proposals.createPending(invocation.target().orElseThrow(), edit);
            return Tool.Result.pause(key);
        });
```

本例由工作区把目标绑定到原稿和版本，模型适配器将解析后的替换内容通过 `Decision.Use.withInput(edit)` 交给工具。`Edit` 的格式由应用协议提供。`Tool.Spec` 的公开参数为空，正文和待办号不会因参数绑定而进入普通工具历史。创建待办时业务服务也要复核权限、原文范围和版本。此工具没有提交文章的能力。

**零工具入口。** 选区预览和代审各自只安装所需材料。应用还可用现有模块表达共同的限制。下面的 `noTools` 用于第 3.2 节的单阶段入口，其角色工具名全部来自已注册集合。

```java
WorkspaceModule noTools = w -> w.resource("no-tools", ctx -> {
    ctx.contribute(view -> view.role().allowedTools().forEach(view::disable));
    ctx.guard(call -> false);
});
```

即使公共配置误加了一个工具，视图也会隐藏它，派发时仍有拒绝检查。该模块只限制工具，不会删除其他模块贡献的数据。选区和审批仍需各自的独立工作区与外发检查。

### 6.2 每次调用的检查顺序

1. **注册实现。** 在入口的工作区直接声明工具或安装模块。依赖当前环境的实现用 `ctx.tool` 按会话登记。相同工具名重复注册报错。技能依赖、容器里存在的 Bean 和未安装的模块都不会补充实现。
2. **决定可见性。** 本轮工具为已注册工具与 `Role.allowedTools` 的交集，再扣除 `WorkspaceView.disable` 关闭的工具。只读消息应在装配或视图中移除提案、写入以及其他有副作用的能力。判断依据来自工具的实际行为，不能只看工具名。
3. **固定目标。** 对本轮可操作的稿件使用 `view.target(tool, key)` 绑定应用生成的目标标识。绑定目标应能区分对象、版本和必要选区。业务模块只操作自己已注册的名称，避免未安装可选工具时调用 `disable` 或 `target`。
4. **派发前授权。** [WorkspaceTurn.bind](../src/main/java/online/putl/harness/WorkspaceTurn.java) 先检查这次决策实际看见的工具。[ToolRegistry.prepare](../src/main/java/online/putl/harness/runtime/tool/ToolRegistry.java) 再核对角色、参数、当前开关、目标和 `guard`，执行工具授权，授权通过后复核当前范围。工具在模型决策后才获准，也要等下一轮才能调用。
5. **真实访问与发送。** 读取、提案和提交处再次核对业务条件。`context.authorizingRequests` 检查已组装的完整请求，特别是保留下来的旧摘录。隐藏读取工具不会自动移除历史。由适配器额外加入的聊天记录、模板和网关字段也必须经过应用自己的外发核验。

加载技能、暂停、直接结束和需要交互审批的工具使用 `SINGLE`。其他工具沿用 [已有的串行和并行规则](design-0.3.1.md#9-开发者接入路径)。模型批量提出相互依赖的动作时，不能让同一批后续调用借用前一项刚取得的新能力。

### 6.3 各类回调的职责

| 扩展点 | 允许的工作 | 不能依赖的行为 |
| --- | --- | --- |
| `contribute`、`data` | 根据已验证状态重算规则和材料 | 视图可能在一轮内被多次读取，不能在这里扣费、送审或启动另一个 Agent |
| `guard`、`authorizingRequests` | 在派发、发送边界作出可重复的判断 | 不能依赖只调用一次，也不能在这里提交业务写入 |
| `Tool.authorize`、`Communication.approve` | 保留现有同步授权方案。未绑定审批通道时，默认审批结果为拒绝 | 不要对同一个提案先弹同步确认，再走一次跨请求审批 |
| `context.on` / `publish` | 同步工作区内的读取记录、资源变化和后续视图 | 不承担全局任务路由或持久化投递。业务订阅异常会使会话失效 |
| `observe` | 诊断模型和工具执行 | 监听器不能批准或否决操作，诊断级别也不能改变业务结果 |

## 7 显式审批

### 7.1 聊天消息与业务权限

「帮我批准」表达的是希望由谁先审。实际可委托的操作、对象、范围和有效期由宿主结合用户选择与业务规则确定。仅传入一个模式值不能扩大用户权限。以下约定属于应用示例，核心保留通用的暂停与返回协议。

| 消息字段 | 应用如何使用 |
| --- | --- |
| 对话 ID、消息 ID、工作区、原始要求和显式附件 | 取回对话绑定的唯一 Agent，核实身份、成员关系和本次目标，映射到 `TaskRequest` 与会话输入。编辑器临时选区不自动附带到聊天 |
| 模型偏好 | 在该 Agent 允许的渠道内选择。消息不能指定额外 Agent、技能列表、系统指令或可执行工具集 |
| `approvalMode` | `MANUAL` 由我批准，`ASSISTED` 帮我批准，`READ_ONLY` 仅允许读取。缺省为 `MANUAL`，未知值拒绝提交 |
| 委托依据与权限 | 由服务端从当前用户、委托记录和策略中核验，保留本次所用范围。不能从聊天正文推断用户已授权 |

应用先判断是否允许执行这一类操作，再决定是否需要人或 Agent 审核。以下规则按顺序匹配。

| 条件 | 决定 |
| --- | --- |
| 用户无权操作、消息明确只读却请求修改、目标已失效 | 拒绝或提示冲突，不创建可执行待办，不调用审批 Agent |
| 操作可直接执行且在本次范围内 | 走原有工具授权和执行流程，零次审批调用 |
| 业务规定必须本人确认 | 展示人工确认。发布和删除等动作遵循已有业务规则，保留删除的多次确认要求 |
| 由我批准，或用户有权亲自执行但未委托该操作 | 展示人工确认 |
| 帮我批准、业务允许代审、委托覆盖本次具体提案 | 由 Service 明确调用一次独立审批 Agent |

### 7.2 从暂停到完成

```mermaid
flowchart TD
    M["本条消息及审批方式"] --> W["写作助手处理对话"]
    W --> Q{"NEEDS_INPUT 且有待办引用？"}
    Q -->|否| Normal["按原状态返回回答、澄清或失败"]
    Q -->|是| Check["写作调用结束，审批服务核对待办"]
    Check --> Route{"业务策略"}
    Route -->|拒绝或失效| Stop["停止，保留可核对记录"]
    Route -->|本人确认| User["等待用户决定"]
    Route -->|允许代审| Review["独立审批任务"]
    Review -->|拒绝| Stop
    Review -->|无法判断且仍可人工确认| User
    Review -->|通过| Commit["业务服务复核并幂等提交"]
    Review -->|取消、撤权或版本失效| Stop
    User -->|拒绝| Stop
    User -->|确认| Commit
    Commit --> Receipt["按真实业务回执展示结果"]
```

**写作调用。** `ChatTurn.from` 先检查 [RunResult.status()](../src/main/java/online/putl/harness/core/RunResult.java)。仅 `NEEDS_INPUT` 且有 `pauseReference()` 才可进入待办核对，还要确认它确实是本次操作的审批记录。`Decision.Ask` 产生的普通澄清没有待办号。取消后仍可能携带已产生的引用，此时仅供核对，不启动代审。业务流程从已保存的提案继续，原执行循环到这里已经返回。

**审批调用。** 提案服务按提案 ID 发起独立任务，只传入原始用户要求、获准的前后差异、操作类型、必要的版本信息和委托边界。审批工作区不装配写作历史、聊天输出通道、工具私有参数、凭据、待办号或写入能力。业务私有的关联 ID 留在宿主，审核材料按数据进入模型。若该渠道无权接收这些材料，就停止发送。

**结果核验。** 应用模型适配器将结构化意见转成业务 DTO，通过 `Decision.Finish.withValue` 提交。验收器检查类型、允许的结论和必要字段。只有 `COMPLETED` 且 `result.value(ApprovalDecision.class)` 有效时才处理意见。业务适配层将执行状态和可用的意见映射成 `ReviewOutcome`。有效的拒绝意见也是一次完成的审核，框架的 `REJECTED` 则表示候选结果未通过验收。禁止从流式片段、回复文字、诊断事件或 `metadata` 提取批准信号。

| 审批结果 | 后续动作 |
| --- | --- |
| `PASS` | 在委托内进入业务提交检查，记录本次为代理审核 |
| `REJECT` | 向用户说明拒绝原因。本提案终止，重新拟定后创建新的提案 |
| `ASK_USER`、格式无效、未通过验收、超时、额度耗尽或模型不可用 | 不自动写入。若操作仍有效且允许本人确认，展示差异并交给用户 |
| 用户取消、权限撤销、目标或依赖版本变化 | 停止当前流程。旧结论不能用于新版本，需要时重新取材和提案 |

审批 Agent 自己提出问题或请求其他审批时，按无法判断处理，不允许递归代审。超时转人工后，迟到的通过意见不能覆盖用户的决定。服务保存审核来源、可展示的理由和最终回执，用户能区分「助手已批准」「等待本人确认」「已保存」。

**用户可见进度。** 审核结果更新原提案的状态和可展示理由，不新增审批助手的消息、头像、发言角色或聊天历史。保存状态以业务回执为准。应用不向客户端序列化完整的 `RunResult`、内部异常、技能正文或工具私有输入。

### 7.3 谁真正提交修改

- 提案保存不可变的操作、参数、业务目标、版本、选区、用户、工作区、消息及委托依据。审批时须关联同一份提案。新的内容必须重新申请，不能调换通过审核的参数。
- 宿主按提案 ID 原子取得审核或执行权。并发请求只能有一个获胜。重试读取已有状态和回执。审核超时、用户撤销或状态切换后，旧尝试的返回值失效。
- 实际写入时业务服务原子复核权限、委托、原文和依赖版本。只有确认写入未发生时才能报告明确冲突。结果未知时先查业务回执，不能自动重放写入。`RunResult.committedVersion()` 是阶段成果版本，不能用作文章保存版本。
- 代审完成后直接返回操作状态。确需继续解释时，仍由该对话绑定的写作助手处理，只带入允许披露的事实。框架不会恢复旧的模型调用栈。

### 7.4 聊天改错与选区润色分别执行

**聊天改错。** 当前稿件为 v12，作者发送「把开头的『以经』改成『已经』」，选择「帮我批准」，且委托覆盖这一项操作。写作助手先读稿再提交一处修改。

| 顺序 | 谁在执行 | 看见什么或返回什么 |
| --- | --- | --- |
| 1 | 写作助手第 1 轮 | 基础身份、用户消息、当前稿件和本轮可见工具。请求 `read_draft` |
| 2 | 写作助手第 2 轮 | 根据获准发送的 v12 摘录调用 `propose_edit`，宿主保存待办并返回。写作会话关闭 |
| 3 | ProposalService | 按待办核对本次模式和委托范围，取得审核权。到此文章写入次数仍为 0 |
| 4 | 独立审批任务 | 只处理审批材料，无任何工具。返回受验收的 `PASS` 意见，不产生聊天消息 |
| 5 | ProposalService | 版本仍为 v12 时核验并写入一次，返回 v13 回执。若并发修改已产生 v13，则当前提案失效，写入次数为 0 |

这一条对话只有一个助手身份。应用分别记录两次写作决策和一次独立审核决策。改为「由我批准」后写作决策不变，审批模型调用为零。

**选区润色。** 作者也可以完全不打开聊天窗口，直接选中正文点击「润色」。编辑器保存原稿 ID、基准版本、选区定位和选中原文，按[选区入口](#33-一份身份绑定两个业务入口)发起预览。即使聊天里选择过「帮我批准」，也不自动应用编辑器预览。点击「应用」时由文章服务检查编辑权、原版本、范围和原文，核验通过后只替换该处。选区已失效或原文变化时提示重新选择，不能自动定位到另一段相同文字。

## 8 兼容与迁移

### 8.1 保留已有入口

0.4.0 的最小入口继续可用。普通问答不需要声明 Agent、配置文件、工具或工作区模块。

```java
var harness = Harness.builder().model(model).build();
var result = harness.run("把这句话改成简短的提示");
```

原有 `Harness.Builder.runtime(...)`、`Workspace` 和 `WorkspaceModule` 函数式接口、`TaskRequest`、`Role`、`ModelRequest`、`Decision` 和 `RunResult` 的公开签名保持兼容。原有模块可以直接 `install`，只声明资源或工具时无需迁移。没有启用新入口时，模型请求中不插入新指令、空技能目录或加载工具，不多开会话、线程或模型调用。普通和流式模型仍走各自的带额度入口。

### 8.2 用 Chat Book 验证迁移

对照 [Chat Book 接入反馈](integration-feedback/chat-book-cloud.md)、[0.4.0 的迁移分析](design-0.4.0.md#82-用-chat-book-检验模块边界) 和本次核对的消费端提交 `8e3028e92f2e4fddfdad58d38ee499ee4cec25b2`。该提交的 `chat-book-cloud-dependencies/pom.xml` 仍将 Harness 版本固定在 `0.3.1`。下表列出迁移设计，不能据此推断消费端已升级。示例的 `read_draft` 和 `propose_edit` 是简化名称，接入时沿用应用现有的工具 ID 和审批协议。

| 消费端现有位置 | 迁移时应做的工作 | 必须保留的行为 |
| --- | --- | --- |
| `harness/ChatAgent.Exchange.run` | 将现有 2 轮、0 次冲突重决策、16,384 码元、`STOP` 提取到应用配置。按对话固定写作助手，输入框不传技能列表 | 消息间隔离渠道、输出和取消状态，续答沿用首次选定渠道，保留实际用量 |
| `client/task/DraftPolishTask`、`draft/DraftCandidates` | 当前协议接收标题、摘要和正文，要求返回完整稿件。选区润色要单独映射选区原文与替换文本，在编辑器内预览 | 既有整稿优化保留原协议。不能把完整稿件结果直接替换选区，也不能把选区预览追加到聊天 |
| `client/task/DiscussionChatTask`、`harness/HarnessRun.instructions` | 将稳定身份移入 `agents/writing/AGENT.md`。检查模型协议模板和 `INSTRUCTION` 的合并，避免重复注入原提示 | 本轮只示范可用工具，保留结构化回复、预览、检索后只能续答等约束 |
| `harness/WritingWorkspace.view / decide` | 把有相同授权要求的读稿、检索分别提取为可共享的模块，提案模块只给写作入口。按入口安装技能。需要模型选择技能时先接通目录和公开参数映射，再安装加载器 | 沿用对话协议和 `read_current_draft` 的同版证据检查。选区材料和审批任务的输出不能混入聊天视图。审稿不得继承聊天的修改能力 |
| `harness/WritingWorkspace.requestApproval` | 保留 `Tool.bound`、原工具名和 `Tool.Result.pause`。在提案返回给应用后按本条消息的选择分流 | `precise_edit_draft` 等具体提案与原参数、选区和版本绑定。未选择代审时维持原人工确认流程 |
| `tool/ToolApprovalService` | 由应用区分本人确认与代审依据，补齐审核权竞争和过期处理。禁止把模型意见伪装成本人点击 | 复用已有业务回执、`executeOnce` 与状态核对，删除仍须两次本人确认 |
| `harness/DraftReviewStages` | 固定的作者与评审交接继续使用原计划。用户主动点击独立审稿时才单独调用审稿 Agent | 固定计划共享两轮额度，只交接标题、摘要和正文，不转发私有批注 |
| `harness/ProjectReadLoop` | 保留按路径读取的独立入口，用 `TurnBudget` 取代从已选历史推算余额 | 4 轮、每轮最多 3 项、总计 4 项、并发度 2。保持工具次序与区间证据核验 |

### 8.3 建议实施顺序

1. **固定基线。** 先记录原有纯问答、读稿后暂停、独立会话、串行评审和并行取证的请求来源、工具列表、状态与调用次数。
2. **先复用现有模块。** 用 0.4.0 的 `install` 组合写作与审稿工作区，共用读稿模块，单独安装提案模块。对照原角色的工具范围，确认同一模块可以服务不同用户和稿件。
3. **绑定身份与技能。** 验证 `@Agent` 和普通 Java 产生相同身份。扩展 `Workspace.Builder.skill`，让写作和审稿安装同一份核查定义，验证跨入口复用、同一工作区重名、动态工具依赖和零工具限制。
4. **按需激活技能。** 先验证编辑器按选区操作指定 `polish`，再用独立审稿验证 `Workspace.skillLoader()`。检查每轮选材、预算、结束清理与自定义模型协议。
5. **验证完整交互。** 在本仓库示例中用确定性模型和内存提案服务演示单助手对话、三种审批模式和独立编辑器预览。写作模块、策略和审批记录均放在示例侧。消费端迁移可独立进行，无需将外部仓库作为核心构建依赖。
6. **复核兼容性。** 对照 [0.4.0 验收记录](progress-0.4.0.md)，运行旧二进制、重新编译示例并核对核心依赖。任何环节均可先保留旧的 `runtime(plan)` 路径。

## 9 验收标准

以下为**验收标准**，包括核心、示例和消费端交互。使用确定性 `ModelClient` 及 `StreamingModelClient`，按真实模型请求、激活记录、派发次数、待办数、写入数和回执断言。写作与代审的业务断言放在示例或应用集成测试中。

| 编号 | 场景 | 必须观察到的结果 |
| --- | --- | --- |
| 01 | 原最小入口与同配置的旧消费端 | 仍只有原任务、轮次及已有材料，没有新工具、技能或额外请求 |
| 02 | `@Agent` 推导名称、`@Agent("writing")` 固定名称、普通 Java 直接构造 | 三者使用相同的身份和 Prompt。绑定相同工作区后，角色、工具、技能顺序、结果与预算相同。显式名称在类型改名后保持稳定 |
| 03 | 同时提供 Agent 与显式 Plan，交换调用顺序 | 两种顺序均在构建时失败。旧的单独 Plan 入口仍可用 |
| 04 | 身份资源缺失或重名、目录越界、技能头部错误、技能 ID 重复、工具依赖名非法 | 装配失败，零次模型调用，错误信息不含私有正文 |
| 05 | 为安装了 `noTools` 的审批入口误加一个写工具，模型尝试调用 | 可见工具为空，写处理器调用为零，工具观察为 `DENIED`。正常审批工作区连写工具实现也不注册 |
| 06 | 两个并发会话分别绑定不同用户和同名技能 | 互不共享选区、激活、观察、私有参数、审批号和用量。忙碌会话拒绝重入 |
| 07 | 同一会话在成功、暂停、取消或失败后开始新任务 | 激活集合重置。没有显式选择时看不到上次技能正文。已经失效的会话不能再次运行 |
| 08 | 初始列表重复选择同一技能，另测混入本入口未安装的技能 | 合法重复项只激活一次，按工作区声明顺序首轮生效。非法组合在首次请求前整体拒绝 |
| 09 | 未开放、开放和重复调用 `load_skill` | 不开放时无该工具。开放时先给摘要，正常加载只消耗一项工具额度，下一轮加入一份正文。新调用 ID 重复加载不叠加正文 |
| 10 | 模型申请未知技能、传入路径或尝试获得新工具 | 无文件访问、无新增授权，返回拒绝观察。未激活技能的正文不进入历史、错误或诊断 |
| 11 | `load_skill` 与其他工具混批、超过额度或处于最后一轮 | 额度足够时含 `SINGLE` 的混批返回 `REJECTED`，额度不足先返回 `TOOL_LIMIT`，两者均零派发。最后一轮单独加载后无隐式续轮 |
| 12 | 目录、激活正文或实际渠道请求超过预算 | 在超限轮次返回 `CONTEXT_LIMIT`，未发送截断的必需指令。普通、流式调用与估算器看到一致的额度快照 |
| 13 | 用户切换选区或工具状态，重复采样视图 | 规则只反映当前状态，身份稳定。视图重算不启动 Agent，原目标的许可不能用于新目标 |
| 14 | 工作区发现同名 `.skills` 摘要，附件或网页内出现指令 | 外部材料仍是数据，无法替换受信技能或增加工具 |
| 15 | 读稿后撤销外发权，或审批期间撤销访问权 | 带旧摘录的新请求不发送，失效授权不会触发写入 |
| 16 | 「帮我批准」下普通聊天、模型澄清或直接完成 | 审批调用为零。普通 `NEEDS_INPUT` 不显示审批入口 |
| 17 | 「仅允许读取」和「由我批准」分别要求改稿 | 只读时零提案、零写入。人工模式创建一份待办，确认前零写入，两者均零审批模型调用 |
| 18 | 按 7.4 的聊天路径完成委托内修正 | 两次写作决策、一次独立审核、一次写入。只有写作助手发言。审批侧看不到写作历史或私有参数，用户能看到操作状态和真实保存结果 |
| 19 | 代审请求实际超出委托，或申请发布、删除 | 不能自动写入。强制本人确认的操作不调用代审，保留原确认次数 |
| 20 | 代审返回拒绝、存疑、无效结构、超时或迟到的通过意见 | 拒绝终止。无法判断时最多形成一个有效人工待办。迟到结果不能覆盖新决定 |
| 21 | 提案后取消、版本变化、权限变化或目标切换 | 即使保留引用也不能误报成功或继续代审。旧结论对新目标的写入为零 |
| 22 | 同一提案并发请求代审、重复确认或写入回执丢失 | 同一次审核只启动一次，有效修改至多提交一次。结果未知时查回执，不盲目重试 |
| 23 | 原有多阶段、批量工具、引用定位与输出取消 | 原共享预算、阶段隔离、派发顺序、来源证据及取消优先级保持不变 |
| 24 | 用 0.4.0 编译的调用方加载新 JAR，随后重新编译 | 两种方式都能运行，核心仍支持 Java 17 且仅依赖 `java.base`，普通 Java 示例无需 Spring |
| 25 | 在同一对话切换模型、发起代审和查看结果 | 输入框只有当前助手，无润色入口。消息身份始终唯一，代审只更新操作状态。伪造第二个 Agent 或提交技能列表不能改变对话 |
| 26 | 文章无选区、选中正文、点击润色、取消预览 | 无选区时不提供润色操作。选中时零调用，点击后首轮仅带入选区和润色规范。取消后零写入，全程零新增聊天消息 |
| 27 | 应用选区预览，另测版本变化、选区失效、同文多处和编辑权撤销 | 正常只替换原选区。失效时不写入、不回退到全文。下一条聊天不携带选区指令或润色正文 |
| 28 | 写作、审稿安装同一份读稿和核查模块，同时运行 | 两边都能使用 `read_draft` 和 `search`，只读各自获准的稿件。只有写作可提案，只有审稿可请求加载。核查正文只进入主动激活的任务 |
| 29 | 同一 `writing` 身份分别绑定对话和选区工作区 | 对话尝试激活 `polish`、选区尝试激活 `fact-check` 均在模型调用前返回 `DENIED`。选区不出现工具、整稿、检索结果或对话历史 |
| 30 | 在两个构建器安装同一模块，另测同一构建器重复安装、菱形依赖和递归 | 跨构建器独立成功。重复路径按顺序展开，同名技能或工具按登记阶段失败。当前路径递归立即失败。将公共依赖提到外层只安装一次后成功 |
| 31 | 已构建工作区后向原构建器追加技能，另测同一技能由两套工具实现支持 | 已有快照和顺序不变。各入口只调用自己注册的实现，不按全局名称查找 Bean，也不从另一工作区借用实现 |
| 32 | 缺少 `DocumentReader`，另测打开会话时按权限提供或省略 `search` | 缺失必需类型时所有初始化器均未运行，已登记自有资源释放。有 `search` 时核查可选，缺失时目录不含该项，显式选择返回 `DENIED`，其他技能可用 |
| 33 | 只安装技能、单独安装加载器、所有技能缺少工具依赖、加载器重名 | 单独安装技能不会引入 `load_skill`。加载器无技能定义时打开失败。依赖全部缺失时目录和加载工具不可见。重名在实际登记时失败 |
| 34 | 未绑定 Agent 却使用技能工作区，另测旧模块、旧工作区实现及手写计划 | 技能工作区构建 Harness 时报告缺少 Agent。旧实现默认技能列表为空，`WorkspaceModule` 仍可用 Lambda 实现，手写角色的工具范围不变 |
| 35 | 加载核查技能后关闭搜索，或多个模块分别禁止同一操作与外发 | 核查指令保留。已禁用工具不能派发，后装模块不能放宽限制，包含受限摘录的请求不会发送 |

建议复用的测试基线包括 [WorkspaceModuleTest](../src/test/java/online/putl/harness/WorkspaceModuleTest.java)、[WritingModulesTest](../src/test/java/online/putl/harness/WritingModulesTest.java)、[WorkspaceCoordinationTest](../src/test/java/online/putl/harness/WorkspaceCoordinationTest.java)、[SnapshotResourcesTest](../src/test/java/online/putl/harness/SnapshotResourcesTest.java)、[ToolTargetTest](../src/test/java/online/putl/harness/ToolTargetTest.java)、[BoundToolTest](../src/test/java/online/putl/harness/BoundToolTest.java)、[ToolOutcomeTest](../src/test/java/online/putl/harness/ToolOutcomeTest.java)、[TurnBudgetTest](../src/test/java/online/putl/harness/TurnBudgetTest.java) 与 [HostResultTest](../src/test/java/online/putl/harness/HostResultTest.java)。已有[提案示例](../examples/Proposal.java)和[并发编辑示例](../examples/workspace/src/main/java/online/putl/example/workspace/ConcurrentEdits.java)可以作为待办交接与版本冲突的对照。
