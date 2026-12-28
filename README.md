# suiyi-harness

**0.3.1 源码版** · Java 17+ · [共享工作区设计](docs/design-0.3.0.md) · [多工具调度与乐观并发](docs/design-0.3.1.md) · [实现与验收](docs/progress-0.3.1.md)

一个 Java 17 任务执行库。宿主提供模型、业务资源和权限。工作区为当前任务整理材料，模型决定下一步，运行时执行工具、检查结果并控制停止条件。

## 最小接入

有现成的模型客户端和工具时，可以直接运行一次任务。

```java
import online.putl.harness.Harness;
import online.putl.harness.client.ModelClient;
import online.putl.harness.core.RunResult;
import online.putl.harness.runtime.tool.Tool;

class ArticleAssistant {
    RunResult summarize(ModelClient modelClient, Tool readArticleTool) {
        var agent = Harness.builder().model(modelClient).tool(readArticleTool).build();
        return agent.run("帮我总结这篇文章");
    }
}
```

纯问答只需要 `model(...)`。一次性 `run` 自动打开并关闭临时会话。先检查 `result.status()`，再向用户展示 `result.message()`。完整工具记录可能包含私有数据。

已有模型执行器的项目可以继续直接处理无工具、无交接的单次摘要和润色。需要按轮选择工具、限制资源范围或验收阶段成果时，再接入 Harness。

仅使用会话组件时，用 `workspace(...)` 配置工作区，通过 `open(...)` 创建会话。同一份定义可以同时打开多个工作区域。

```java
var coding = Harness.builder().model(modelClient).workspace(codingWorkspace).build();
try (var session = coding.open(projectPath)) {
    var result = session.run("这个项目是做什么的？");
    System.out.println(result.message());
}
```

## 让用户和 Agent 指向同一对象

先运行[交互式文档工作区](examples/workspace/README.md)，在右侧选中章节并发送「摘录这里」。换到另一节后，点击回答下的来源，可以回到刚才读取的原文。也可以输入「查找 工作区」，体验多个候选时的追问。

在 `Workspace.builder()` 上通过 `provider(name, factory)` 接入业务数据源，通过 `context.resourceTools()` 注册需要向模型开放的操作。由宿主验证用户身份和成员资格，再调用 `openWorkspace`。用户可以先浏览，选定对象后再开启会话。

```java
try (var space = harness.openWorkspace(workspaceId, verifiedScope)) {
    var ui = space.resources();
    var page = ui.discover("main", new ResourceQuery(query, 20));
    var selected = chooseInHost(page.items());
    try (var session = space.openSession()) {
        var task = new TaskRequest("看一下这里，说明依据。", List.of(selected.ref()), WorkspaceFocus.EMPTY);
        var result = session.run(task);
        if (result.status() == RunResult.Status.COMPLETED) {
            result.citations().forEach(source -> ui.resolve(source.ref()).ifPresent(this::showSource));
        }
    }
}
```

`chooseInHost` 和 `showSource` 代表应用的选择和展示逻辑。已有明确目标时可以直接附加引用，省去搜索。若用户稍后才点击来源，应使用届时有效的句柄重新鉴权。可运行的 [SharedWorkspace](examples/inspection/src/main/java/online/putl/example/SharedWorkspace.java) 包含提供者、角色、工具和模型适配器。

[工作区与会话](docs/workspace.md) 介绍组件装配和生命周期。[模型接入与运行结果](docs/loop.md) 说明请求、来源、停止状态和工具副作用。[设计与源码](docs/README.md) 说明各组件的分工。

## 一轮读取多个对象

用户在[文档工作区](examples/workspace/README.md)中点「多选」后可勾选最多 8 节。适配器一次发出全部读取，下一轮按选择顺序摘录并引用原文。宿主需同时开启批量调用并声明哪些工具允许并行。

```java
var agent = Harness.builder().model(modelClient)
        .tool(readTool, ExecutionMode.PARALLEL)
        .maxCallsPerTurn(8).maxToolCalls(64).maxConcurrency(4)
        .build();
```

模型适配器收到完整响应后保留渠道的调用 ID 和原始顺序。一个调用返回 `new Decision.Use(call)`，多个调用返回 `Decision.batch(firstCall, secondCall)`。

`ExecutionMode` 位于 `online.putl.harness.runtime.tool`。原有工具默认 `SINGLE`，每轮上限和并发度默认均为 1。可批量但须依次执行的工具用 `SERIAL`。需要前一步结果的调用放入下一轮。多会话写入由[业务服务原子校验版本和必要依赖](docs/design-0.3.1.md#6-工作区乐观并发)，冲突时可返回 `Tool.Result.conflict(safeMessage)`。

## 构建和运行

安装 JDK 17 或更高版本和 Maven，在仓库根目录执行。示例使用本地模型替身，无需外部服务。

```powershell
mvn clean verify
java -cp target/classes examples/Coding.java
java -cp target/classes examples/Approval.java
java -cp target/classes examples/Proposal.java
java -cp target/classes examples/Writing.java
```

| 示例 | 可以验证的行为 |
| --- | --- |
| [交互式文档工作区](examples/workspace/README.md) | 多选章节、检索标题、处理同名候选并从回答逐项回到原文 |
| [双会话写入](examples/workspace/README.md#两个会话同时提交) | 同版本并发提交只有一项生效，按业务键核验回执 |
| [编程](examples/Coding.java) | 打开项目，读取订单与税务模块，按访问范围切换规则和技能 |
| [审批](examples/Approval.java) | 审批期间切换草稿，拒绝旧写入，按新目标重新申请 |
| [跨请求确认](examples/Proposal.java) | 两轮内读稿并创建提案，64,000 字符的私有计划只交给工具，宿主取得待确认引用 |
| [写作](examples/Writing.java) | 在同一工作区定义上分别运行单人写作和作者、编辑交接 |
| [流式输出](examples/streaming/Streaming.java) | 分段返回模型文本，缺少结束标记时报告失败 |
| [独立 Maven 消费端](examples/inspection/src/main/java/online/putl/example/Inspection.java) | 打开本地样本目录，按项目规则验收工具计算的结果 |

## 用于其他项目

本地验证 0.3.1 时，先在仓库根目录执行 `mvn install`，再在消费端的 `pom.xml` 中加入依赖。已发布版本的接入见 [0.2.1 补丁说明](docs/release-0.2.1.md)。

```xml
<dependency>
  <groupId>online.putl</groupId>
  <artifactId>suiyi-harness</artifactId>
  <version>0.3.1</version>
</dependency>
```

在 `examples/inspection` 目录执行以下命令，验证独立消费端能解析依赖并运行。

```powershell
mvn package
$jar = "$HOME/.m2/repository/online/putl/suiyi-harness/0.3.1/suiyi-harness-0.3.1.jar"
java -cp "target/classes;$jar" online.putl.example.Inspection
java -cp "target/classes;$jar" online.putl.example.SharedWorkspace
java -cp "target/classes;$jar" online.putl.example.ConfirmedUpdate
```

`Inspection` 输出 `Batch duration: 90 seconds (2 turns)`。`SharedWorkspace` 分别回到 North v7 和 South v4。[ConfirmedUpdate](examples/inspection/src/main/java/online/putl/example/ConfirmedUpdate.java) 验证取消后核对回执、重复确认仅写入一次。
