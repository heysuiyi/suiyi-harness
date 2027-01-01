# suiyi-harness

Java 17+ 的 Agent 运行时。用 `run()` 完成一次任务，打开 `Conversation` 后可多次调用 `prompt()`。模型、工具、工作区、审批和存储可以独立装配。核心通过构造参数和接口接收依赖，使用 Jackson 编解码数据，在普通 Java 和 Spring 应用中都能运行。

[0.5.0 升级指南与已知限制](docs/release-0.5.0.md) · [编程助手](examples/coding-assistant/README.md) · [Maven 依赖](#用于其他项目) · [Agent 与共享技能](#agent-与共享技能) · [配置和模块](#复用配置和模块) · [业务接入](#接入自己的业务) · [架构与职责](docs/README.md#pijava-和-spring-的分工) · [开发文档](docs/README.md)

## 快速开始

安装 JDK 17+ 和 Maven，在仓库根目录运行以下命令。

```sh
mvn install
mvn -f examples/coding-assistant/pom.xml verify
java -jar examples/coding-assistant/target/coding-assistant.jar --demo --root examples/coding-assistant -p "find *Test.java"
java -jar examples/coding-assistant/target/coding-assistant.jar --demo --root examples/coding-assistant
```

第一条 Java 命令列出真实项目中的测试文件。第二条进入交互终端，依次输入 `grep Confirmation`、`skill review`、`/history`、`/exit`，即可观察工具调用、技能加载和会话历史。离线模式使用确定性模型，支持的指令见[编程助手说明](examples/coding-assistant/README.md)。设置 `OPENAI_API_KEY` 并去掉 `--demo` 后可用自然语言交互。

**只在可信项目中运行。** 写入、编辑和执行命令需要在交互终端逐次确认。命令拥有当前用户的系统权限。单次输出模式 `-p` 和重定向输入仅开放只读工具。会话明文存放在用户目录的 `.suiyi-harness/coding/` 下。

### 用 Spring 装配

```java
@Bean
Harness harness(ModelClient model, Workspace workspace) {
    return Harness.builder().model(model).workspace(workspace).build();
}
```

[示例配置](examples/coding-assistant/src/main/java/online/putl/example/coding/CodingAssistant.java) 用 Spring Context 的 `@Bean` 注入模型、项目、工具和确认策略。业务类直接接收 `Harness`。普通 Java 使用同一个构建器，省略 `workspace(...)` 即可运行普通对话。

### 运行一次任务或继续对话

```java
var harness = Harness.builder().model(client).workspace(workspace).build();
var result = harness.run("检查标题").result();

try (var chat = harness.conversation(ConversationStore.jsonl(Path.of("draft.jsonl")))) {
    var first = chat.prompt("读一下我选中的稿件").result();
    var next = chat.prompt("精简上一句").onText(System.out::print).result();
    var history = chat.messages();
    var entries = chat.entries();
}
```

`generate()` 只调用一次模型。`run()` 用临时工作区完成一次任务。`prompt()` 在会话中发起新任务。`resume()` 在审批结果已写入后继续原任务。这些入口都在第一次 `result()` 时启动，重复取值不会再次调用工具。

```powershell
mvn package
java "-Dfile.encoding=UTF-8" "-Dstdout.encoding=UTF-8" -cp target/classes examples/model/ContinueWriting.java
```

[持续会话示例](examples/model/ContinueWriting.java) 调用一次读稿工具，关闭并重新打开会话，再依据已保存的工具结果改写。只需接入网关时参见[模型协议](docs/model.md)。

### 审批后继续原任务

[改稿示例](examples/model/ResumeWriting.java) 用同一个 `ConversationStore` 跨请求保存历史。用户确认后，应用先按原命令提交修改，再把真实结果写回会话。需要模型继续检查时才调用 `resume`。

```java
try (var chat = harness.conversation(store)) {
    var receipt = edits.confirm(user, reference);
    chat.recordToolResults(reference, receipt.outcomes());
    if (continueAfterSave) {
        var result = chat.resume(reference).onText(System.out::print).result();
    }
}
```

```powershell
java -cp target/classes examples/model/ResumeWriting.java
java -cp target/classes examples/model/ResumeWriting.java --save-only
```

两条路径都会重复提交同一份确认结果，两次确认只写入一次。第一条路径多生成一条助手回复。待确认批次解决后才能发起新任务。默认存储在内存中，使用 `ConversationStore.jsonl(path)` 可跨重启恢复。通过 `branch` 从已完成的回答继续，`compact` 只改变后续请求的上下文。详见[历史和存储](docs/history.md)与[审批后的恢复](docs/loop.md#审批后的恢复)。

### 运行写作与审稿示例

```powershell
mvn install
mvn -f examples/agents/pom.xml verify
java -cp "examples/agents/target/classes;target/suiyi-harness-0.5.0.jar" online.putl.example.agents.WritingExample
java -cp "examples/agents/target/classes;target/suiyi-harness-0.5.0.jar" online.putl.example.agents.BatchWritingExample
```

`WritingExample` 先输出写作建议、独立审稿报告和选区预览，随后演示原有提案流程。`BatchWritingExample` 用同一组两篇初稿分别演示本人确认、代审与完全访问。

```text
由我批准  待确认 → 已保存 v2
仅允许读取  开头可以更简洁。
帮我批准  已代审 → 已保存 v2，仅纠正错别字
```

从 [WritingExample.java](examples/agents/src/main/java/online/putl/example/agents/WritingExample.java) 查看完整调用过程。示例使用内存提案记录，权限、委托和版本由应用校验。详见[运行说明与测试](examples/agents/README.md)。

### 运行文档工作区

要在浏览器里体验多选、检索和来源回跳，运行以下命令。如果刚运行过上面的 `mvn install`，可以跳过第一行。

```powershell
mvn install
mvn -f examples/workspace/pom.xml verify
java -cp "examples/workspace/target/classes;target/suiyi-harness-0.5.0.jar" online.putl.example.workspace.WorkspaceExample
```

打开终端打印的本机地址，试试这两个操作。

1. 输入「查找 模块装配」。三轮内依次检索、读取、回答。点击来源可打开 0.4.0 设计文档第 6 节。
2. 在目录点「多选」，勾选三个章节，点击「摘录所选章节」。第一轮同时提出三个读取请求，第二轮按选取顺序汇总。切换章节后，点击第一条来源即可回到原文。

按 `Ctrl+C` 停止服务。更多操作见[示例说明](examples/workspace/README.md)，工具和预算的装配见 [Guide.java](examples/workspace/src/main/java/online/putl/example/workspace/Guide.java)。

### 用于其他项目

已配置项目 Maven 私服时，直接在业务项目中声明依赖。也可以检出 `v0.5.0`，在仓库根目录执行 `mvn install` 安装到本机 Maven 仓库。升级自 0.4.x 时请先按[升级指南](docs/release-0.5.0.md)迁移调用方并重新编译。

```xml
<dependency>
  <groupId>online.putl</groupId>
  <artifactId>suiyi-harness</artifactId>
  <version>0.5.0</version>
</dependency>
```

## 按任务选择审批模式

需要指定本次选择时，产品先验证用户能否使用该模式，再传入已登记的 ID。

```java
var read = Tool.of(readSpec, access::canRead, articles::read);
var edit = Tool.bound(editSpec, Edit.class, Edit::valid, access::canEdit, articles::edit);

var writer = Harness.builder().decisions(decisions)
        .workspace(Workspace.builder().communication(ctx -> ctx.input(Communication.class)).build())
        .tool(read, ExecutionMode.PARALLEL, ReviewSpec.of(RiskLevel.LOW))
        .tool(edit, ExecutionMode.SERIAL,
                ReviewSpec.of(RiskLevel.NORMAL).allowInputHandoff().material(Edit::reviewMaterial))
        .standardApprovals()
        .maxCallsPerTurn(3).maxToolCalls(6).maxTurns(3)
        .build();

return writer.run(task, channel).approvalMode(verifiedModeId).result();
```

模型适配器通过 `new Decision.Use(call).withInput(editCommand)` 传入不可变的 `Edit`。命令类型只在 `Tool.bound` 声明一次。`material` 选择交给审核者的内容，`allowInputHandoff()` 允许把原命令交给受信宿主保存待办。两者分别启用。审批类型位于 `online.putl.harness.approval`。完整应用见 [BatchWritingExample](examples/agents/src/main/java/online/putl/example/agents/BatchWritingExample.java)。

- 通过 `writer.approvalModes()` 和 `writer.defaultApprovalId()` 读取目录。产品负责过滤选项、保存偏好和重新核验。会话不记忆上次选择。需要技能时可加 `.skills("proofread")`。首次 `result()` 后调用配置冻结。
- `standardApprovals()` 默认选择 `manual`，低风险直接执行，普通与高风险交本人确认。显式选择 `full-access` 后，各风险等级均不再逐项询问。真实权限、目标与版本仍须有效。未启用目录的入口保留旧行为。
- 启用目录时所有工具都要登记风险。自定义模式用 `.approvalMode(id, name, description, approval)` 注册，独立目录另设 `.defaultApproval(id)`。参考[独立审核助手](examples/agents/src/main/java/online/putl/example/agents/AgentApproval.java)。
- 在 `Communication.deferTools(batch)` 中保存一份未激活的命令清单，返回本会话内唯一的私有引用。只在结果为 `NEEDS_INPUT` 且核对归属后展示。确认时由业务服务按原命令重新核验和提交。详见[执行协议](docs/loop.md#执行前审批)。

## Agent 与共享技能

**一段对话只绑定一个助手。** 以写作应用为例，聊天和选区润色都调用 `WritingAgent`。作者在文章中选中文字并点击「润色」后，编辑器才请求预览。独立审稿由文章页发起，代审由提案服务发起，两者都不会在聊天里增加发言人。

### 业务接口只声明身份和动作

下面摘自 [WritingAgent.java](examples/agents/src/main/java/online/putl/example/agents/WritingAgent.java)，省略了业务数据类型。

```java
@Agent
interface WritingAgent {
    ChatTurn chat(ChatInput input);
    EditPreview polish(Article.Selection selection);
}
```

`AgentDefinition.from(WritingAgent.class)` 从类型名推导出 `writing`，读取 [agents/writing/AGENT.md](examples/agents/src/main/resources/agents/writing/AGENT.md) 作为基础指令。需要固定名称时可以写 `@Agent("writing")`。接口实现由应用提供，注解不会自动创建代理或把方法暴露给模型。

### 在两个工作区安装同一个模块

写作和审稿都需要[事实核查规范](examples/agents/src/main/resources/skills/fact-check/SKILL.md)与搜索工具。以下片段只展示共享部分。`search` 是应用提供的无会话状态的 `Tool`，工具名为 `search`。

```java
var check = Skill.from(WritingAgent.class, "fact-check");
WorkspaceModule factCheck = w -> w.skill(check).tool(search);

var chatWorkspace = Workspace.builder().install(factCheck).build();
var reviewWorkspace = Workspace.builder().install(factCheck)
        .install(Workspace.skillLoader()).build();
```

`install` 决定入口能使用哪些能力，`run` 决定本次激活哪些技能。例如，业务要求写作助手从首轮开始核查时，使用上面的 `chatWorkspace` 和应用提供的 `modelClient`。

```java
var writer = Harness.builder()
        .agent(AgentDefinition.from(WritingAgent.class))
        .workspace(chatWorkspace).model(modelClient).build();

try (var chat = writer.conversation()) {
    var task = new TaskRequest("核查「昨夜下了雨」是否有依据。");
    var result = chat.prompt(task).skills(check.name()).result();
}
```

- 普通 `chat.prompt(task)` 不预选技能。任务结束后，下一次调用从空的激活集合开始。
- 审稿工作区额外安装了 `Workspace.skillLoader()`。模型可通过 `load_skill` 请求技能，消耗一次工具调用额度，正文从下一轮起生效。
- `requires-tools: [search]` 只声明依赖。会话初始化后缺少 `search` 时，模型看不到该技能的摘要，业务显式选择它会在首次模型调用前得到 `DENIED`。

### 按入口控制数据和权限

完整示例在 [AgentConfiguration](examples/agents/src/main/java/online/putl/example/agents/AgentConfiguration.java) 中读取 [agents.properties](examples/agents/src/main/resources/agents.properties) 的模型渠道和轮次，通过 [ArticleModules](examples/agents/src/main/java/online/putl/example/agents/ArticleModules.java) 按会话绑定当前用户、稿件和授权检查。

| 入口 | 工作区提供的能力 | 结果 |
| --- | --- | --- |
| 写作对话 | 读稿、搜索、核查。允许修改且读过当前版本后才能提案 | 回复和操作状态 |
| 选区润色 | 仅选区原文和 `polish` 规范，无工具 | 编辑器预览，应用时复核原文、版本和编辑权 |
| 独立审稿 | 读稿、搜索、按需加载核查规范 | 审稿报告 |
| 独立代审 | 仅获准发送的审核材料，无工具 | 结构化意见，由业务服务复核并决定是否写入 |

选择「帮我批准」后，[ChatService](examples/agents/src/main/java/online/putl/example/agents/ChatService.java) 只把有待办引用的提案交给 [ProposalService](examples/agents/src/main/java/online/putl/example/agents/ProposalService.java)。只有操作符合业务规则且委托仍有效时才调用审批助手。普通问答和澄清不会触发审批。

使用 `.agent(...)` 时，角色的工具范围来自当前 Harness 和会话显式注册的工具。将写入能力放在单独模块中，只安装到需要的入口。固定多阶段任务使用 `.plan(agentPlan)`，同一个构建器不能同时设置这两个入口。

## 复用配置和模块

下面的示例可以独立运行。`selection` 从会话输入绑定当前文章，`reader` 声明自己需要这篇文章，再注册读取标题的工具。同一个 `Harness` 打开两个会话，分别请求一篇已发布的文章和一篇草稿。

将以下内容以 UTF-8 保存为仓库根目录的 `TitleDemo.java`。

```java
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import online.putl.harness.Harness;
import online.putl.harness.Workspace;
import online.putl.harness.client.Decision;
import online.putl.harness.client.DecisionSource;
import online.putl.harness.config.HarnessOptions;
import online.putl.harness.module.WorkspaceModule;
import online.putl.harness.runtime.observation.Observation;
import online.putl.harness.runtime.tool.Tool;

public class TitleDemo {
    record Article(String title, boolean published) {}

    public static void main(String[] args) {
        WorkspaceModule selection = w -> w.resource(Article.class, c -> c.input(Article.class));
        WorkspaceModule reader = w -> w.resource("reader", c -> {
            var article = c.get(Article.class);
            c.tool(Tool.of(new Tool.Spec("read_title", "读取已发布文章的标题", Map.of()),
                    call -> article.published(), call -> article.title()));
        }, Article.class);

        DecisionSource decisions = request -> {
            if (request.turn() == 1) {
                return new Decision.Use(new Tool.Call("t1", "read_title", Map.of()));
            }
            var observation = request.observations().get(0);
            return observation.status() == Observation.Status.SUCCESS
                    ? new Decision.Finish(observation.text())
                    : new Decision.Ask("请选择一篇已发布的文章");
        };

        var options = HarnessOptions.builder().runtime(r -> r.maxTurns(2)).build();
        var workspace = Workspace.builder().install(selection).install(reader).build();
        var harness = Harness.builder().decisions(decisions).workspace(workspace).options(options).build();

        var out = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
        var articles = List.of(new Article("春日来信", true), new Article("未公开的草稿", false));
        for (var article : articles) {
            var result = harness.run("这篇文章叫什么？", article).result();
            out.println(result.status() + " " + result.message());
        }
    }
}
```

在仓库根目录执行过 `mvn install` 后，用 UTF-8 终端编译并运行示例。

```powershell
javac --release 17 -encoding UTF-8 -cp target/classes -d target TitleDemo.java
java -cp "target/classes;target" TitleDemo
```

```text
COMPLETED 春日来信
NEEDS_INPUT 请选择一篇已发布的文章
```

第二次运行中，工具授权返回 `false`，读取处理器没有执行。宿主决策函数在下一轮收到 `DENIED` 观察，选择向用户追问，因此最终状态为 `NEEDS_INPUT`。

[WorkspaceModule](src/main/java/online/putl/harness/module/WorkspaceModule.java) 在 `install` 时展开声明。打开会话时，框架先绑定能力、检查依赖，再按声明顺序执行初始化器。当前用户、选区和审批渠道适合在此时绑定。

给共创助手增加提案工具时，可以复用 `selection` 和 `reader`，再安装应用提供的 `proposals` 模块。请在同一个 `Workspace.Builder` 上调用 `install(...)` 组合模块。多次调用 `HarnessBuilder.workspace(...)` 只保留最后一个工作区。

### 配置上限与本轮余额

| 想知道什么 | 从哪里读取 | 示例 |
| --- | --- | --- |
| 应用显式配置了哪些值 | [HarnessOptions](src/main/java/online/putl/harness/config/HarnessOptions.java) | 上例设置了 2 轮，未指定工具总数 |
| 这个助手最终允许多少次调用 | `harness.resolvedOptions().tools().maxToolCalls()` | 工具总数默认跟随最终轮次，上例为 2 |
| 模型这次还能申请几项 | [TurnBudget](src/main/java/online/putl/harness/client/TurnBudget.java) 的 `maxCallsThisTurn()` | 默认每轮 1 项。第二轮开始时，总余额和本轮上限都为 1 |

多次调用 `options(...)` 时按字段合并，后传入的显式值覆盖同名字段。实例方法优先级更高。例如 `.maxTurns(4).options(options)` 与 `.options(options).maxTurns(4)` 都得到 4 轮。显式设置过 `maxToolCalls` 时，总调用数保持该值。详见[配置分组与覆盖规则](docs/design-0.4.0.md#5-强类型配置)。

`TurnBudget.remainingTurns()` 包含当前轮，`remainingToolCalls()` 表示本次运行还可调用多少次工具。各阶段共享预算，历史裁剪不会返还额度。

宿主决策函数可覆写 `decide(request, budget)`，流式决策函数可覆写 `stream(request, budget, onText)`。`requestBudgetForTurn(...)` 的估算器可从 `turn.modelInput()` 取得实际的发出请求。详见[读取本轮剩余额度](docs/loop.md#读取本轮剩余额度)。

## 接入自己的业务

### 1. 接入模型

使用内置的 [OpenAI Chat Completions 或 Anthropic Messages 适配器](docs/model.md)，或将自有网关接入 [ModelClient](src/main/java/online/putl/harness/model/ModelClient.java)。模型返回 `AssistantMessage`，工具调用和结果由循环配对。

```java
var client = ModelClient.of(gateway::generate);
var harness = Harness.builder().model(client).build();
var result = harness.run("请把「审核完成后方可发布」改写成更易懂的提示。").result();
```

需要由宿主选择私有命令、阶段产物、提问或引用时，用 `Harness.builder().decisions(source)`。每个 Harness 只选择一种来源。两者共用授权、审批、工具调度和验收。参见[循环与返回状态](docs/loop.md)和[流式示例](examples/streaming/Streaming.java)。

### 2. 把一个已有方法开放给 Agent

只读当前文章时，可以直接注册工具。下面的 `articles` 代表现有文章服务，`userId` 和带版本的 `articleRef` 由应用根据登录态和页面选择确定。

```java
var read = Tool.of(
        new Tool.Spec("read_article", "读取当前文章的摘录", Map.of()),
        call -> articles.canRead(userId, articleRef),
        call -> articles.readExcerpt(userId, articleRef));

var result = Harness.builder().model(modelClient).tool(read)
        .workspace(ctx -> ctx.authorizingRequests(request ->
                articles.canSend(userId, articleRef, request)))
        .build().run("请读取当前文章的摘录，用一句话概括主要观点。").result();
```

`readExcerpt` 在实际读取时复核权限和版本。`canSend` 在每次调用模型前检查选入请求的内容，防止撤权后继续发送[历史中的摘录](docs/loop.md#撤权后的历史)。此例直接捕获了用户和文章，只供本次请求使用。需要跨用户复用时，按前面的[模块示例](#复用配置和模块)在会话中绑定。

### 3. 让用户和 Agent 指向同一对象

需要检索、多选和来源回跳时，给文章服务加一个实现 [Discoverable](src/main/java/online/putl/harness/resource/Discoverable.java) 的适配器 `catalog`。`discover` 列出用户可见的文章，`resolve` 按引用核对权限、版本和选区。参考[目录实现](examples/workspace/src/main/java/online/putl/example/workspace/Manual.java)。

<details>
<summary>注册检索和读取工具，按所选文章返回出处</summary>

`catalog` 由多个会话共享，应支持并发访问。`canRead` 和 `read` 是适配器调用现有服务的业务方法。

```java
var workspace = Workspace.builder()
    .provider("articles", binding -> catalog)
    .resource("operations", ctx -> {
        var tools = ctx.resourceTools();
        ctx.tool(tools.discoveryTool("find", "articles", 20));
        var read = tools.on("articles",
            new Tool.Spec("read", "读取文章摘录", Map.of("ref", "本轮文章代号")),
            call -> catalog.canRead(call.access(), call.ref()),
            call -> {
                var article = catalog.read(call.access(), call.ref());
                return call.observed(article.ref(), article.excerpt());
            });
        ctx.tool(read, ExecutionMode.PARALLEL);
    })
    .build();

var harness = Harness.builder().decisions(decisions).workspace(workspace)
    .maxCallsPerTurn(8).maxToolCalls(64).maxConcurrency(4)
    .build();
```

注册提供者后，应用先验证用户身份和工作区成员资格，再用 `verifiedScope` 打开句柄。页面通过 `space.resources().discover(...)` 浏览文章，把用户选中的引用列表 `selected`（`List<ResourceRef>`）交给会话。`ui` 代表你的界面。

```java
try (var space = harness.openWorkspace(workspaceId, verifiedScope);
     var chat = space.conversation()) {
    var task = new TaskRequest("比较所选文章的观点并标明出处。", selected, WorkspaceFocus.EMPTY);
    var result = chat.prompt(task).result();
    switch (result.status()) {
        case COMPLETED -> ui.showAnswer(result.message(), result.citations());
        case NEEDS_INPUT -> ui.ask(result.message());
        default -> ui.showStatus(result.status());
    }
}
```

读取时用 `call.observed` 记录实际返回的引用，宿主决策函数通过 `new Decision.Finish(answer).citing(sourceToken)` 选择[本轮可用的来源](docs/loop.md#工作区代号与来源)。用户点击出处时，用当前有效的工作区句柄调用 `space.resources().resolve(citation.ref())` 重新鉴权和定位。

</details>

如果三篇文章都必须有出处，可在 `Stage.acceptance` 中检查引用是否覆盖全部所选对象。[工作区示例](examples/workspace/src/main/java/online/putl/example/workspace/Guide.java)还会核对每段摘录与实际读取的内容。

### 4. 按业务设置执行边界

默认最多 16 轮，每轮最多 1 项工具调用，并发度为 1。要在一轮里读取三篇文章，先根据操作性质选择工具模式。如果必须先检索才能确定读取目标，就把读取放在下一轮。

| 工具执行模式 | 适用情况 |
| --- | --- |
| `SINGLE`（默认） | 独占本轮。适合旧同步弹窗、处理器内暂停或直接完成任务的操作 |
| `SERIAL` | 允许同轮提出多个请求，按顺序逐项执行 |
| `PARALLEL` | 允许独立操作在 `maxConcurrency` 上限内同时执行 |

例如，允许模型一轮申请读取三篇文章，同时最多执行两项。多个助手可以复用这组参数。以下配置类型均位于 [online.putl.harness.config](src/main/java/online/putl/harness/config/)。

```java
var options = HarnessOptions.builder()
        .runtime(r -> r.maxTurns(4))
        .tools(t -> t.maxCallsPerTurn(3).maxToolCalls(4).maxConcurrency(2)
                .failurePolicy(ToolFailurePolicy.STOP))
        .context(c -> c.maxContextUnits(16_384))
        .observation(o -> o.traceLevel(TraceLevel.LIFECYCLE))
        .build();
```

通过 `Harness.builder().options(options)` 应用这份配置。首轮执行三项读取后，总额度还剩一项。下一轮若再申请两项，整批返回 `TOOL_LIMIT`，两项都不会执行。

- `STOP` 在工具产生 `FAILED` 观察时停止新派发。默认 `CONTINUE` 允许模型在剩余轮次中处理失败。
- `maxContextUnits` 以 UTF-16 码元计算选入的文本长度。渠道的完整请求窗口由[模型适配器单独估算](docs/loop.md#每轮模型能看到什么)。
- `LIFECYCLE` 只向诊断监听器发送每个阶段的开始和结束事件。默认 `TOOLS` 还发送逐项工具结果。切换级别不影响运行轨迹或额度。

**写入前确认。** 在工具执行层配置审核策略，同一动作只保留一条确认路径。确认时由业务服务[原子校验权限、版本和必要依赖](docs/design-0.3.1.md#6-工作区乐观并发)，并保存幂等回执。

已确认发生冲突且变更未生效时，工具可返回 `Tool.Result.conflict(safeMessage)` 让模型在预算内重新判断。取消或提交结果未知时先查回执，避免重复写入。详见[返回状态与重试](docs/loop.md#返回状态与重试)。

## 构建和运行

在仓库根目录执行 `mvn verify` 构建核心并运行测试。以下单文件示例可以直接使用编译后的类。本文命令采用 PowerShell，在 macOS 和 Linux 上将 `-cp` 中的路径分隔符 `;` 换成 `:`。

```powershell
java -cp target/classes examples/SnapshotProject.java
java -cp target/classes examples/Approval.java
java -cp target/classes examples/Proposal.java
java -cp target/classes examples/Writing.java
```

| 想验证的行为 | 从这里开始 |
| --- | --- |
| 绑定 Agent、共享技能与工具、按消息选择审批方式 | [写作、选区润色、独立审稿与代审示例](examples/agents/README.md) |
| 复用配置、组合模块、检查工具授权 | [标题示例](#复用配置和模块) · [读稿、检索与提案测试](src/test/java/online/putl/harness/WritingModulesTest.java) |
| 读取多个章节并逐项回到原文 | [交互式文档工作区](examples/workspace/README.md) |
| 两个会话同时修改一篇文章，响应丢失后查询回执 | [并发写入](examples/workspace/README.md#两个会话同时提交) |
| 按项目目录加载局部规则与技能 | [SnapshotProject](examples/SnapshotProject.java) |
| 审批期间切换目标，或跨请求确认提案 | [Approval](examples/Approval.java) · [Proposal](examples/Proposal.java) |
| 让作者和编辑分阶段交接成果 | [Writing](examples/Writing.java) |
| 在独立 Maven 项目中接入资源与工具 | [Inspection](examples/inspection/src/main/java/online/putl/example/Inspection.java) · [SharedWorkspace](examples/inspection/src/main/java/online/putl/example/SharedWorkspace.java) |

<details>
<summary>运行独立 Maven 示例</summary>

在根目录执行过 `mvn install` 后，进入 `examples/inspection` 目录，用 PowerShell 运行以下命令。

```powershell
mvn package
$jar = "../../target/suiyi-harness-0.5.0.jar"
java -cp "target/classes;$jar" online.putl.example.Inspection
java -cp "target/classes;$jar" online.putl.example.SharedWorkspace
java -cp "target/classes;$jar" online.putl.example.ConfirmedUpdate
```

`Inspection` 输出 `Batch duration: 90 seconds (2 turns)`。`SharedWorkspace` 分别定位到 North v7 和 South v4。[ConfirmedUpdate](examples/inspection/src/main/java/online/putl/example/ConfirmedUpdate.java) 演示取消后核对回执、重复确认仅写入一次。

</details>

## 进一步阅读

- [运行入口与扩展点](docs/loop.md#选择运行入口) · [模型协议](docs/model.md) · [会话存储与历史投影](docs/history.md) · [资源范围与追问](docs/workspace.md#追问与资源范围)
- [0.4.2 按任务选择审批模式与批量确认工具调用](docs/design-0.4.2.md) · [实现与验证](docs/progress-0.4.2.md)
- [0.4.1 Agent 与模块复用设计](docs/design-0.4.1.md) · [按入口装配工作区](docs/design-0.4.1.md#32-用同一模块装配不同工作区) · [实现与验收](docs/progress-0.4.1.md)
- [工作区与会话](docs/workspace.md) · [模型接入与运行结果](docs/loop.md)
- [0.4.0 强类型配置与可组合模块](docs/design-0.4.0.md) · [迁移已有工作区](docs/design-0.4.0.md#83-迁移已有工作区) · [实现与验收](docs/progress-0.4.0.md)
- [共享工作区设计](docs/design-0.3.0.md) · [多工具调度与乐观并发](docs/design-0.3.1.md) · [0.3.1 实现与验收](docs/progress-0.3.1.md)
- [0.3.1 版本说明与升级指南](docs/release-0.3.1.md) · [0.2.1 补丁说明](docs/release-0.2.1.md)

## 许可证

本项目采用 [MIT + NO CLAUDE License（MITNC-1.0）](LICENSE)。第 2 条将 Anthropic 及其关联方等排除在授权范围外。分发源码或 JAR 时，请保留版权声明、许可声明和第 2 条。核心 JAR 中的协议全文位于 `META-INF/LICENSE`。
