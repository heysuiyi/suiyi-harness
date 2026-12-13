# suiyi-harness

面向 Java 17 的通用 Agent 运行库，运行时无第三方依赖。每轮依据角色、环境、项目规范和工具反馈重建输入，支持只读调查、成果更新与按顺序交接任务。模型渠道由宿主接入。

[0.1.0 版本说明](docs/release-0.1.0.md) · [设计与边界](docs/README.md) · [V2 工作区与会话](docs/harness-v2.md) · [目录结构](docs/structure.md) · [多轮运行](docs/loop.md) · [已有任务接入](docs/typed-runtime.md) · [单轮接口](docs/runtime.md) · [多角色协作](docs/collaboration.md)

## 从源码试用 V2

当前源码使用开发版本 `0.2.0-SNAPSHOT`，新增入口在 `online.putl.harness.v2`。已发布的 `0.1.0` 保留原有 API。已有 `ModelClient` 和 `Tool` 可以直接复用。

```java
var reader = Harness.builder().model(modelClient).tool(readArticleTool).build();
var result = reader.run("帮我总结这篇文章");
System.out.println(result.message());
```

需要根据用户选择绑定资源时，复用同一份定义，在 `harness.open(...)` 时打开独立会话。参见[工作区定义与使用](docs/harness-v2.md)。下面的示例都采用本地确定性模型，无需密钥。

| 示例 | 观察重点 |
| --- | --- |
| [编程](examples/v2/Coding.java) | 从订单模块切换到税务模块，保留项目根规则，更新局部规则和技能摘要 |
| [审批](examples/v2/Approval.java) | 等待审批时切换草稿，旧请求被拦截，确认新目标后重新申请 |
| [写作](examples/v2/Writing.java) | 同一工作区定义分别用于单人写作和作者、编辑交接 |

```powershell
mvn verify
java -cp target/classes examples/v2/Coding.java
java -cp target/classes examples/v2/Approval.java
java -cp target/classes examples/v2/Writing.java
```

其他项目需要试用 V2 时，在本仓库执行 `mvn install`，依赖版本填 `0.2.0-SNAPSHOT`。

## Maven 依赖

已发布的稳定版使用下列坐标。使用 JDK 17+ 和 Maven 3.9。下游项目通过 Maven settings 配置有读取权限的 Nexus 聚合仓库 `maven-public`，启用 releases 即可。

```xml
<dependency>
  <groupId>online.putl</groupId>
  <artifactId>suiyi-harness</artifactId>
  <version>0.1.0</version>
</dependency>
```

## 先跑一次只读检查

[独立示例](examples/inspection/src/main/java/online/putl/example/Inspection.java) 按上面的坐标依赖稳定版。模型决策用本地函数实现，无需模型密钥。已配置私服且使用默认 Maven 本地仓库时，在项目根目录执行以下 PowerShell 命令。

```powershell
Push-Location examples/inspection
try {
    mvn -U clean compile
    $jar = "$HOME/.m2/repository/online/putl/suiyi-harness/0.1.0/suiyi-harness-0.1.0.jar"
    java -cp "target/classes;$jar" online.putl.example.Inspection
} finally {
    Pop-Location
}
```

第一轮调用只读工具，第二轮根据观察返回结果。宿主按独立示例的[验收规则](examples/inspection/sample/CHECK.md) 检查答复。成功时输出结果和轮数，未通过验收时返回 `REJECTED`。

## 试用流式输出

[流式示例](examples/streaming/Streaming.java) 从标准输入逐条读取 UTF-8 文本事件，无需密钥或网络。先在项目根目录构建，再运行以下 PowerShell 命令。

```powershell
mvn verify
$jar = "target/suiyi-harness-0.2.0-SNAPSHOT.jar"
@("data: Hello", "", "data:  world", "", "data: [DONE]", "") | java -cp $jar examples/streaming/Streaming.java
```

每个事件由一行 `data: ` 和一个空行组成。示例先打印两条 `MODEL` 增量，收到结束标记并通过验收后打印 `COMPLETED Hello world`。省略结束标记时返回 `MODEL_FAILED`。也可以只执行 `java -cp $jar examples/streaming/Streaming.java`，逐条输入并观察输出。

## 选择入口

| 场景 | API |
| --- | --- |
| 查看角色能读到哪些基础材料 | AgentRuntime.prepare |
| 已有业务循环，只需组装上下文并提交一次变更 | AgentRuntime.run |
| 已有结构化模型任务，需要轮次与动作去重 | ActionLoop.run |
| 生成候选并按预检或评审意见返工 | ReviewLoop.run |
| 在工具反馈驱动下多次请求模型 | AgentRuntime.agent(...).run(task, maxTurns) |
| 实时接收模型文本和工具进度 | [StreamingModelClient、AgentLoop.runStreaming 与 Workflow.runStreaming](docs/streaming.md) |
| 在调用模型前核验必需输入 | [ContextAssembler.checkedArtifact](docs/collaboration.md#判断反馈是否仍然有效) |
| 在成果写入前验证业务条件或必交键 | [AgentLoop.requiring 与 CompletionChecks.publishes](docs/collaboration.md) |
| 按版本分段读取宿主提供的文本 | [TextSnapshot.readPage 与 SnapshotReader.tool](docs/typed-runtime.md#按版本分段读取) |
| 验收最终请求包含的正文区间 | [TextEvidence 与 CompletionChecks.shows](docs/typed-runtime.md#核对本轮可见的正文) |
| 省略同版重复读取，保留原始历史 | [ContextAssembler.omittingCoveredReads](docs/loop.md#省略被覆盖的读取) |
| 复核历史发送权限，预留输出空间 | [authorizingRequests](docs/loop.md#撤权后的历史)、[withRequestBudget](docs/loop.md#发出请求前预留输出空间) |
| 阻止连续无变化的工具调用 | [AgentLoop.stoppingOnRepetition](docs/loop.md#停止连续重复读取) |
| 按角色选择受信任的附加规则 | [ProjectEnvironment.withRoleRules](docs/loop.md#按角色加载项目规则) |
| 核对工具是否执行和运行结束原因 | [AgentLoop.observing](docs/loop.md#核对工具是否已经执行) |
| 串行交接并共享时间上限 | [Workflow.run 与 Deadline](docs/collaboration.md#在多个阶段共享截止时间) |

### 最小单轮示例

```java
import online.putl.harness.*;
import java.util.*;

class Demo {
    public static void main(String[] args) {
        var space = new Workspace("处理输入", "按权限提交", Map.of("input", "value"));
        var processor = new Role("processor", "生成结果", Set.of("input", "result"), Set.of("result"));
        var assembler = new ContextAssembler(4000, b -> b.text().length(),
                List.of(ContextAssembler.artifact("input", 10, true)));
        var runtime = new AgentRuntime(space, assembler);
        var turn = runtime.run(processor, "将输入复制到结果", context -> {
            var input = context.blocks().stream().filter(b -> b.source().equals("input"))
                    .findFirst().orElseThrow();
            return Map.of("result", input.text());
        });
        System.out.println(turn.committedVersion());
    }
}
```

## 构建与 Nexus

在项目根目录执行 `mvn clean verify` 构建和测试。发布前同步库版本、示例依赖及文档中的坐标和 JAR 路径。

发布新的正式版时，在本机 `settings.xml` 配置 `putl-nexus` 的凭证，将 `NEXUS_RELEASE_URL` 设为 `maven-releases` 的写入地址。先确认版本未被占用，已发布的正式版不再覆盖。

```powershell
mvn clean deploy "-DaltReleaseDeploymentRepository=putl-nexus::$env:NEXUS_RELEASE_URL"
```

发布后在独立的本地缓存中通过 `maven-public` 拉取 POM 和 JAR，核对 JAR 的 SHA-256 并运行两个示例。开发快照使用带 `-SNAPSHOT` 后缀的新版本和 `maven-snapshots` 写入地址，下游需显式启用 snapshots。
