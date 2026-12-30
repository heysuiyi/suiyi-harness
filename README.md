# suiyi-harness

**让 Agent 使用你已有的 Java 业务服务。**

suiyi-harness 是一个可嵌入 Java 应用的 Agent 运行框架。你提供模型、业务资源和允许执行的操作。框架负责组装上下文、调用模型、执行工具，再把结果交回模型。你可以在多个业务场景中复用这套执行循环。

**Java 17+** · **[0.3.1 正式版](docs/release-0.3.1.md)** · 核心运行时仅依赖 `java.base`

[快速开始](#快速开始) · [接入自己的业务](#接入自己的业务) · [示例](#构建和运行) · [开发文档](docs/README.md)

## 能解决什么问题

> 比较我勾选的三篇稿件，标出原文出处。改稿前先让我确认。

假设你的应用已有文章列表、阅读权限和改稿审批。要支持上面这条请求，可以让页面和 Agent 共用同一套文章服务。

- **把界面选区交给 Agent。** 页面和 Agent 通过同一个工作区（`Workspace`）定位文章。用户勾选的对象、版本和位置随任务提交，也可以先搜索再选择。
- **一轮读取多篇文章。** 模型一次提出三个读取请求。框架逐项检查权限，按并发上限执行，并按请求顺序返回结果。
- **从回答回到原文。** 框架核验模型引用的读取结果。你可以通过 `result.citations()` 将每条来源链接到对应的版本和选区。
- **保留现有审批流程。** 工具可以暂停任务，交给用户确认。提交时由业务服务核对权限和版本，避免覆盖别人的修改。

## 快速开始

### 运行文档工作区

安装 JDK 17 或更高版本和 Maven，在仓库根目录执行以下命令。示例用本地规则模拟模型决策，支持标题检索和原文摘录，无需 API 密钥。

```powershell
mvn install
mvn -f examples/workspace/pom.xml package
java -cp "examples/workspace/target/classes;target/suiyi-harness-0.3.1.jar" online.putl.example.workspace.WorkspaceExample
```

以上命令适用于 Windows PowerShell。macOS 和 Linux 将 `-cp` 路径之间的 `;` 换为 `:`。服务启动后，在浏览器打开终端打印的本机地址。

1. 在右侧目录点「多选」，依次勾选三个章节，点击「摘录所选章节」。
2. 查看按选择顺序返回的三段摘录。第一轮模型发出三个读取请求，第二轮汇总结果。
3. 切换到其他章节，再点击第一条来源，核对原文和行号。

发送「查找 工作区」，看看匹配多个标题时 Agent 如何请你选择。体验完毕后在终端按 `Ctrl+C` 停止服务。详见[示例说明](examples/workspace/README.md)和[工作区装配代码](examples/workspace/src/main/java/online/putl/example/workspace/Guide.java)。

### 用于其他项目

已配置 Nexus 聚合仓库 `maven-public` 读取权限的项目可以直接在 `pom.xml` 中加入以下依赖。使用本地源码时，先在仓库根目录执行 `mvn install`。

```xml
<dependency>
  <groupId>online.putl</groupId>
  <artifactId>suiyi-harness</artifactId>
  <version>0.3.1</version>
</dependency>
```

## 接入自己的业务

从最小的需求开始。纯问答只需接入模型。要读取当前文章，加一个工具就够了。当用户需要在多个对象之间搜索、选择和核对来源时，再接入工作区。

### 1. 接入模型

用 [ModelClient](src/main/java/online/putl/harness/client/ModelClient.java) 适配现有的模型客户端。每轮 `decide(request)` 接收当前消息、可用工具和已选入上下文的工具反馈，返回一个 `Decision`。模型供应商、凭据和网络超时由应用配置。

| 模型希望做什么 | 适配器返回 |
| --- | --- |
| 调用一个工具 | `new Decision.Use(call)` |
| 同时提出多个独立调用 | `Decision.batch(first, second)` |
| 请用户补充信息 | `new Decision.Ask(question)` |
| 交付答案 | `new Decision.Finish(answer)` |

只需问答时，接入 `modelClient` 即可运行。框架为这次请求自动创建并关闭临时会话。

```java
var harness = Harness.builder().model(modelClient).build();
var result = harness.run("请把「审核完成后方可发布」改写成更易懂的提示。");
```

使用模型的原生工具协议时，分别发送 `request.messages()`、`request.tools()` 和 `request.observations()`，保留调用 ID 和原始顺序。可参考[模型接入指南](docs/loop.md)和[流式适配示例](examples/streaming/Streaming.java)。

### 2. 把一个已有方法开放给 Agent

假设用户正在阅读一篇文章。应用已经从登录态和页面选择中拿到了 `userId` 和 `articleId`。可以把这两个值绑定到本次请求，只让模型决定是否读取。

```java
import online.putl.harness.Harness;
import online.putl.harness.client.ModelClient;
import online.putl.harness.core.RunResult;
import online.putl.harness.runtime.tool.Tool;
import java.util.Map;

class ArticleAssistant {
    interface Articles {
        boolean canRead(String userId, String articleId);
        String readExcerpt(String userId, String articleId);
    }

    static RunResult summarize(ModelClient model, Articles articles,
                               String userId, String articleId) {
        var read = new Tool(
            new Tool.Spec("read_article", "读取当前文章的摘录", Map.of()),
            call -> articles.canRead(userId, articleId),
            call -> articles.readExcerpt(userId, articleId)
        );

        return Harness.builder().model(model).tool(read).build()
            .run("请读取当前文章的摘录，用一句话概括主要观点。");
    }
}
```

用现有的文章服务实现 `Articles`。`canRead` 决定是否允许调用，`readExcerpt` 在实际读取时复核访问范围，只返回允许发送给模型的内容。这里的工具绑定了当前用户和文章，应随请求创建。

### 3. 让用户和 Agent 指向同一对象

给文章服务加一个适配器 `catalog`，实现 [Discoverable](src/main/java/online/putl/harness/resource/Discoverable.java)。`discover` 列出用户可见的文章，`resolve` 按引用核对身份、版本和选区。下面的 `canRead` 和 `read` 是适配器调用现有服务的业务方法。可参考[文档目录实现](examples/workspace/src/main/java/online/putl/example/workspace/Manual.java)。

将检索和读取注册到同一个工作区。这里的 `catalog` 会被多个会话共享，须支持并发访问。`ExecutionMode` 与 `Tool` 都位于 `online.putl.harness.runtime.tool` 包。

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

var harness = Harness.builder().model(modelClient).workspace(workspace)
    .maxCallsPerTurn(8).maxToolCalls(64).maxConcurrency(4)
    .build();
```

应用先验证用户身份和工作区成员资格，再用 `verifiedScope` 打开工作区。`catalog` 从每次调用的 `ResourceAccess` 取得访问范围。页面可以通过 `space.resources().discover(...)` 浏览文章，发送消息时把选中的引用列表 `selected`（`List<ResourceRef>`）交给会话。

```java
try (var space = harness.openWorkspace(workspaceId, verifiedScope);
     var session = space.openSession()) {
    var task = new TaskRequest("比较所选文章的观点并标明出处。", selected, WorkspaceFocus.EMPTY);
    var result = session.run(task);
    switch (result.status()) {
        case COMPLETED -> ui.showAnswer(result.message(), result.citations());
        case NEEDS_INPUT -> ui.ask(result.message());
        default -> ui.showStatus(result.status());
    }
}
```

`ui` 代表你的界面。读取时用 `call.observed` 记录实际返回的引用，模型适配器通过 `new Decision.Finish(answer).citing(sourceToken)` 选择[本轮可用的来源](docs/loop.md#工作区代号与来源)。用户稍后点击来源时，用届时有效的工作区句柄调用 `space.resources().resolve(citation.ref())` 重新鉴权和定位。

如果要求三篇文章都必须有出处，可以在 `Stage.acceptance` 中核对引用是否覆盖所选对象。[工作区示例](examples/workspace/src/main/java/online/putl/example/workspace/Guide.java)还会检查每段摘录是否与实际读取的内容一致。

### 4. 按业务设置执行边界

默认最多执行 16 轮，每轮最多调用一个工具，并发度为 1。上例允许每轮最多 8 项、任务累计 64 项、同时执行 4 项。需要搜索结果才能发起的读取放到下一轮。

| 工具执行模式 | 适用情况 |
| --- | --- |
| `SINGLE`（默认） | 独占本轮。适合需要审批、暂停或直接完成任务的操作 |
| `SERIAL` | 允许同轮提出多个请求，按顺序逐项执行 |
| `PARALLEL` | 允许同轮的独立操作在并发上限内同时执行 |

**写入仍由业务服务负责。** 即使工具独占本轮，其他会话仍可能修改同一对象。需要用户确认时，工具可返回 `Tool.Result.pause(key)`。应用收到 `NEEDS_INPUT` 后，用 `pauseReference()` 查找待确认记录。确认时由业务服务[原子校验权限、版本和必要依赖](docs/design-0.3.1.md#6-工作区乐观并发)，并保存幂等回执。

当业务服务确定版本冲突且变更未生效时，工具可返回 `Tool.Result.conflict(safeMessage)`，让模型在预算内重新判断。结果未知时先查业务回执，避免重复提交。详见[返回状态与重试](docs/loop.md#返回状态与重试)。

## 构建和运行

在仓库根目录执行 `mvn verify` 构建并运行测试。以下单文件示例可以直接使用编译后的类。

```powershell
java -cp target/classes examples/Coding.java
java -cp target/classes examples/Approval.java
java -cp target/classes examples/Proposal.java
java -cp target/classes examples/Writing.java
```

| 想验证的行为 | 从这里开始 |
| --- | --- |
| 读取多个章节并逐项回到原文 | [交互式文档工作区](examples/workspace/README.md) |
| 两个会话同时修改一篇文章，响应丢失后查询回执 | [并发写入](examples/workspace/README.md#两个会话同时提交) |
| 按项目目录加载局部规则与技能 | [Coding](examples/Coding.java) |
| 审批期间切换目标，或跨请求确认提案 | [Approval](examples/Approval.java) · [Proposal](examples/Proposal.java) |
| 让作者和编辑分阶段交接成果 | [Writing](examples/Writing.java) |
| 在独立 Maven 项目中接入资源与工具 | [Inspection](examples/inspection/src/main/java/online/putl/example/Inspection.java) · [SharedWorkspace](examples/inspection/src/main/java/online/putl/example/SharedWorkspace.java) |

<details>
<summary>运行独立 Maven 示例</summary>

在根目录执行过 `mvn install` 后，进入 `examples/inspection` 目录，用 PowerShell 运行以下命令。

```powershell
mvn package
$jar = "../../target/suiyi-harness-0.3.1.jar"
java -cp "target/classes;$jar" online.putl.example.Inspection
java -cp "target/classes;$jar" online.putl.example.SharedWorkspace
java -cp "target/classes;$jar" online.putl.example.ConfirmedUpdate
```

`Inspection` 输出 `Batch duration: 90 seconds (2 turns)`。`SharedWorkspace` 分别定位到 North v7 和 South v4。[ConfirmedUpdate](examples/inspection/src/main/java/online/putl/example/ConfirmedUpdate.java) 演示取消后核对回执、重复确认仅写入一次。

</details>

## 进一步阅读

- [工作区与会话](docs/workspace.md) · [模型接入与运行结果](docs/loop.md)
- [0.4.0 顶层设计提案 · 强类型配置与可组合模块](docs/design-0.4.0.md)
- [共享工作区设计](docs/design-0.3.0.md) · [多工具调度与乐观并发](docs/design-0.3.1.md) · [0.3.1 实现与验收](docs/progress-0.3.1.md)
- [0.3.1 版本说明与升级指南](docs/release-0.3.1.md) · [0.2.1 补丁说明](docs/release-0.2.1.md)
