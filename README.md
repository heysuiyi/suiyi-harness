# suiyi-harness

**0.2.1** · Java 17+ · [补丁说明与迁移](docs/release-0.2.1.md)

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

用户选择项目或对话后再绑定资源时，用 `workspace(...)` 配置工作区，通过 `open(...)` 创建会话。同一份定义可以同时打开多个工作区域。

```java
var coding = Harness.builder().model(modelClient).workspace(codingWorkspace).build();
try (var session = coding.open(projectPath)) {
    var result = session.run("这个项目是做什么的？");
    System.out.println(result.message());
}
```

[工作区与会话](docs/workspace.md) 介绍从首次打开项目到读取、审批和切换工作区域的完整过程。[模型接入与运行结果](docs/loop.md) 说明请求、停止状态和工具副作用。[设计与源码](docs/README.md) 说明各组件的分工。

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
| [编程](examples/Coding.java) | 打开项目，读取订单与税务模块，按访问范围切换规则和技能 |
| [审批](examples/Approval.java) | 审批期间切换草稿，拒绝旧写入，按新目标重新申请 |
| [跨请求确认](examples/Proposal.java) | 两轮内读稿并创建提案，64,000 字符的私有计划只交给工具，宿主取得待确认引用 |
| [写作](examples/Writing.java) | 在同一工作区定义上分别运行单人写作和作者、编辑交接 |
| [流式输出](examples/streaming/Streaming.java) | 分段返回模型文本，缺少结束标记时报告失败 |
| [独立 Maven 消费端](examples/inspection/src/main/java/online/putl/example/Inspection.java) | 打开本地样本目录，按项目规则验收工具计算的结果 |

## 用于其他项目

本地试用补丁时，先在仓库根目录执行 `mvn install`。正式发布后也可以通过有读取权限的 Nexus 聚合仓库 `maven-public` 获取。在消费端的 `pom.xml` 中加入依赖。

```xml
<dependency>
  <groupId>online.putl</groupId>
  <artifactId>suiyi-harness</artifactId>
  <version>0.2.1</version>
</dependency>
```

在 `examples/inspection` 目录执行以下命令，验证独立消费端能解析依赖并运行。

```powershell
mvn package
$jar = "$HOME/.m2/repository/online/putl/suiyi-harness/0.2.1/suiyi-harness-0.2.1.jar"
java -cp "target/classes;$jar" online.putl.example.Inspection
```

预期输出为 `Batch duration: 90 seconds (2 turns)`。
