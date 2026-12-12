# suiyi-harness

面向 Java 17 的通用 Agent 运行库，运行时无第三方依赖。每轮依据角色、环境、项目规范和工具反馈重建输入，支持只读调查、成果更新与按顺序交接任务。模型渠道由宿主接入。

[设计与边界](docs/README.md) · [目录结构](docs/structure.md) · [多轮运行](docs/loop.md) · [已有任务接入](docs/typed-runtime.md) · [单轮接口](docs/runtime.md) · [多角色协作](docs/collaboration.md)

## Maven 依赖

```xml
<dependency>
  <groupId>online.putl</groupId>
  <artifactId>suiyi-harness</artifactId>
  <version>0.1.0-SNAPSHOT</version>
</dependency>
```

## 先跑一次只读检查

[独立示例](examples/inspection/src/main/java/online/putl/example/Inspection.java) 按上面的坐标依赖本库。模型决策用本地函数实现，无需密钥。使用默认 Maven 本地仓库时，在项目根目录执行以下 PowerShell 命令。

```powershell
mvn clean install
Push-Location examples/inspection
try {
    mvn clean compile
    $jar = "$HOME/.m2/repository/online/putl/suiyi-harness/0.1.0-SNAPSHOT/suiyi-harness-0.1.0-SNAPSHOT.jar"
    java -cp "target/classes;$jar" online.putl.example.Inspection
} finally {
    Pop-Location
}
```

第一轮读取 [工序样本](examples/inspection/sample/steps.csv)，第二轮计算总时长。提交前由宿主按 [项目规则](examples/inspection/sample/CHECK.md) 验收。默认输出为 `Batch duration: 90 seconds (2 turns)`，数值不符时以 REJECTED 结束。

## 选择入口

| 场景 | API |
| --- | --- |
| 查看角色能读到哪些基础材料 | AgentRuntime.prepare |
| 已有业务循环，只需组装上下文并提交一次变更 | AgentRuntime.run |
| 已有结构化模型任务，需要轮次与动作去重 | ActionLoop.run |
| 生成候选并按预检或评审意见返工 | ReviewLoop.run |
| 在工具反馈驱动下多次请求模型 | AgentRuntime.agent(...).run(task, maxTurns) |
| 在成果写入前验证业务条件 | AgentLoop.requiring |
| 让不同角色按顺序协作 | Workflow.run(totalTurns) |

### 最小单轮示例

```java
import online.putl.harness.*;
import java.util.*;

class Demo {
    public static void main(String[] args) {
        var space = new Workspace("介绍缓存", "保留出处", Map.of("outline", "过期策略"));
        var writer = new Role("writer", "按大纲写作", Set.of("outline", "draft"), Set.of("draft"));
        var assembler = new ContextAssembler(4000, b -> b.text().length(),
                List.of(ContextAssembler.artifact("outline", 10, true)));
        var runtime = new AgentRuntime(space, assembler);
        var turn = runtime.run(writer, "生成初稿", context -> {
            // 替换为现有渠道调用，解析并校验输出。此处使用固定示例。
            return Map.of("draft", "设置过期时间可以限制旧数据的存活时间。");
        });
        System.out.println(turn.committedVersion());
    }
}
```

## 构建与 Nexus

使用 JDK 17+ 和 Maven 3.9。执行 `mvn clean verify` 构建，`mvn install` 供本机项目使用。

发布时在本机 settings.xml 配置对应 server 凭证，把 NEXUS_SNAPSHOT_URL 设为可写的 snapshots 仓库地址。下面的 putl-nexus 为 server ID，按实际部署权限调整。

```powershell
mvn clean deploy "-DaltDeploymentRepository=putl-nexus::$env:NEXUS_SNAPSHOT_URL"
```

下游项目需在 Maven settings 或 POM 启用包含该快照库的仓库并允许 snapshots，执行 `mvn -U verify`。正式版先去掉版本的 -SNAPSHOT 后缀，改用 releases 写入地址并同步更新依赖版本。
