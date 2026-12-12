# suiyi-harness

Java 17 单 JAR，运行时无第三方依赖。面向通用 Agent 的 Runtime 原型。当前支持按角色组装上下文和单轮成果提交，模型通信、身份认证和调度由宿主负责。

[Harness 抽取设计](docs/README.md) · [目录结构](docs/structure.md) · [Runtime 目标设计](docs/runtime-design.md) · [当前单轮实现](docs/runtime.md) · [多角色写作](docs/collaboration.md)

## 使用

```xml
<dependency>
  <groupId>online.putl</groupId>
  <artifactId>suiyi-harness</artifactId>
  <version>0.1.0-SNAPSHOT</version>
</dependency>
```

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

## 单轮执行边界

1. 宿主选择可信 Role 和任务。Workspace 保存目标、全局规范和命名成果。目标与规范对所有角色公开。
2. Contributor 仅收到可读成果快照，按需选取数据。项目规范、角色说明、目标和任务固定在前，必需数据优先，其余按优先级降序排列。同优先级保持注册顺序。来源名必须唯一，预留 project、role、goal、task。
3. 必需项超额或缺失时停止调用，选填块超额则整块跳过，来源记入 omitted。示例按 UTF-16 长度估算，生产环境可注入模型计数函数，预留协议和输出预算。
4. Actor 接收 Context，返回需要替换的成果。请保留 INSTRUCTION、TASK、DATA 的边界，外部内容按数据处理。不要把完整 Workspace 传给模型。权限仅约束框架读写，不能隔离宿主回调自己的 I/O。
5. 所有变更一次提交。整个工作区共享版本，冲突时抛出 ConcurrentModificationException，由宿主重新准备上下文并决定是否重试。外部副作用无法回滚。snapshot() 供宿主持久化，new Workspace(snapshot) 恢复。多进程场景需另行实现存储层版本检查。

## 多角色协作

[可运行的交接测试](src/test/java/online/putl/harness/AgentRuntimeTest.java) 演示编者写 outline、作者写 draft、审稿人写 review、作者读取 draft 与 review 修订。每个角色独立选择上下文，共享成果。当前由宿主显式安排顺序，未实现自主派工和工具循环。

接入 Chat Book 时，可以将 NotebookSummary 中的受众和风格约束、WritingPlan、当前稿件分别投影为数据块。历史反馈建议附带稿件版本，过期时由 Contributor 排除。PPT 可以按页使用 slide/1 等成果键，仅装入当前页和相关设计规范。

## 构建与 Nexus

使用 JDK 17+ 和 Maven 3.9。执行 `mvn clean verify` 构建，`mvn install` 供本机项目使用。

发布时在本机 settings.xml 配置对应 server 凭证，把 NEXUS_SNAPSHOT_URL 设为可写的 snapshots 仓库地址。下面的 putl-nexus 为 server ID，按实际部署权限调整。

```powershell
mvn clean deploy "-DaltDeploymentRepository=putl-nexus::$env:NEXUS_SNAPSHOT_URL"
```

下游项目需在 Maven settings 或 POM 启用包含该快照库的仓库并允许 snapshots，执行 `mvn -U verify`。正式版先去掉版本的 -SNAPSHOT 后缀，改用 releases 写入地址并同步更新依赖版本。
