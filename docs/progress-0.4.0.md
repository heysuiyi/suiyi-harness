# suiyi-harness 0.4.0 实现与验收

[设计与验收标准](design-0.4.0.md#9-验收标准) · [配置](design-0.4.0.md#5-强类型配置) · [工作区迁移](design-0.4.0.md#83-迁移已有工作区) · [复核方法](#复核方法)

[0.4.0 正式版](release-0.4.0.md) 的 Maven 坐标为 `online.putl:suiyi-harness:0.4.0`。从 `0ccff23` 的 0.3.1 代码开始验证，保留原 JAR 和用它编译的消费端用于对照。

## 接入变化

- **配置**　[HarnessOptions](../src/main/java/online/putl/harness/config/HarnessOptions.java) 按字段合并显式值。`Harness.Builder` 的实例方法始终优先。用 `harness.resolvedOptions()` 检查推导后的上限、工具失败策略和诊断级别。原有纯问答和逐项配置写法继续可用。
- **模块**　[WorkspaceModule](../src/main/java/online/putl/harness/module/WorkspaceModule.java) 在 `install` 处展开。能力工厂、初始化器、权限和释放仍由原工作区管理。[Inspection](../examples/inspection/src/main/java/online/putl/example/Inspection.java) 用同一目录能力加载规则和工具。[Guide](../examples/workspace/src/main/java/online/putl/example/workspace/Guide.java) 分别安装检索、读取、事件订阅。
- **模型**　[TurnBudget](../src/main/java/online/putl/harness/client/TurnBudget.java) 来自本次运行的实际额度。模型窗口估算器与普通或流式适配器使用同一份快照。[接入方式](loop.md#读取本轮剩余额度)保留旧的函数式接口、`ModelRequest` 组件和现有 `@turn` 文本。

## 逐项验收

下表编号对应[设计第 9 节](design-0.4.0.md#9-验收标准)。四组新增测试分别覆盖[配置](../src/test/java/online/putl/harness/HarnessOptionsTest.java)、[额度](../src/test/java/online/putl/harness/TurnBudgetTest.java)、[模块](../src/test/java/online/putl/harness/WorkspaceModuleTest.java)和[写作组合](../src/test/java/online/putl/harness/WritingModulesTest.java)。写作组合用内存服务模拟宿主的授权、选稿、外发与审批。

| 编号 | 验证入口 | 观察到的行为 |
| --- | --- | --- |
| 01 | 配置 | 旧入口和空配置均在调用线程用一轮完成问答，工具列表为空，提示与轨迹相同 |
| 02 | 配置 | 实例的 4 轮优先，未填总数时总计 4 项，显式 12 项时仍为 12 |
| 03 | 配置、额度 | 零次冲突重决策合法，无效单值与请求窗口在设置时被拒绝 |
| 04 | 配置 | 同一构建器先后产生的两个实例并发运行，分别得到轮次耗尽和正常完成 |
| 05 | 模块 | 平铺与嵌套安装、先后声明能力均保留可见工具、输入和初始化顺序 |
| 06 | 模块 | 静态工具、提供者、安装递归在装配期检查，动态重名在会话打开时检查 |
| 07 | 模块 | 缺少依赖或重复绑定时未运行初始化器，自有资源逆序关闭 |
| 08 | 模块 | 初始化错误保留为主异常，清理错误被附加，其余资源继续释放，共享服务未关闭 |
| 09 | 写作组合 | 同一个定义同时打开两个会话，读取内容、进度和审批引用各自独立 |
| 10 | 模块 | 交换允许与拒绝条件的顺序，守卫仍拦截处理器，外发检查仍拦截模型 |
| 11 | 配置、[批次取消](../src/test/java/online/putl/harness/BatchCancellationTest.java) | 拒绝、守卫异常、工具失败各自保留原语义。`STOP` 停止新派发并等待已启动项退出 |
| 12 | 配置、[业务通知](../src/test/java/online/putl/harness/WorkspaceCoordinationTest.java) | 过滤逐项诊断不改变两阶段用量、轨迹或结果。诊断异常被隔离，业务通知失败使会话失效 |
| 13 | 写作组合、[工具结果](../src/test/java/online/putl/harness/ToolOutcomeTest.java) | 两轮读稿后暂停，改版或撤权后确认不写入。晚取消保留回执，状态为 `CANCELLED` |
| 14 | 额度 | 并发峰值为 2，完成顺序为 b、c、a，观察顺序为 a、b、c。余量 1 时再请求两项，均未执行 |
| 15 | 写作组合 | 作者和评审分别还剩 2、1 轮。评审只能看到获准成果与摘要，拒绝后没有成功值 |
| 16 | [兼容性复核](#兼容性复核) | 旧二进制和新编译的示例均能运行，核心依赖只有 `java.base` |
| 17 | 配置 | 空配置不清除已有值，实例覆盖与重复分组设置的最终结果和实际失败处理一致 |
| 18 | 写作组合 | 初始无权时隐藏并拒绝读取。读后撤回读取权、撤回外发权、改选或失效均阻止第二次发送 |
| 19 | 写作组合、模块 | 无检索、无稿件或无提案服务时其余能力可用。检索后仅能续答，错误工具名在模型调用前失败 |
| 20 | 模块 | 通信工厂无论先后都只审批一次，晚绑定不能改变已捕获的默认通道，重复工厂冲突 |
| 21 | 模块 | 重复安装保留重复初始化与通知，位置取后值，事实、指令、目标和数据源分别按规则检查 |
| 22 | 模块 | 串行同批完成后交付证据。独占混批被拒绝，分轮时禁用规则在下一轮生效 |
| 23 | 额度 | 实例将总数收紧到 2，普通与流式客户端均与估算器共享快照。超额批次的 3 项调用均未进入授权或派发 |
| 24 | 额度 | 跨阶段共享余额，省略旧观察不返还额度，零工具余额可完成，同会话新运行重置 |
| 25 | 模块 | 提取旧工作区后，静态工具和提供者保留，两个会话分别绑定输入，关闭后再释放句柄自有资源 |

## 复核方法

使用 JDK 21、Maven 3.9.11 和 Java 17 编译目标。在独立目录从源码离线构建，先安装核心再构建两个消费端。常规复测可在仓库根目录执行以下命令。

```powershell
mvn install
mvn -f examples/inspection/pom.xml verify
mvn -f examples/workspace/pom.xml verify
jdeps --print-module-deps target/suiyi-harness-0.4.0.jar
```

- 基线 216 项，215 项通过。0.4.0 新增 27 项，合计 243 项，242 项通过，0 失败，0 错误。两次均因 Windows 账户缺少创建符号链接的权限跳过 `ProjectEnvironmentTest.rejectsSymbolicLinksForBothDirectoriesAndRules`。
- 工作区示例 9 项全部通过，覆盖 6 份内置文档的章节摘录和回跳，以及对“模块装配”的检索。Inspection 工程没有单元测试，另按[独立示例命令](../README.md#构建和运行)运行三个入口。

## 兼容性复核

1. 用 0.3.1 编译消费端。依次运行旧字节码配旧 JAR、旧字节码配新 JAR、重新编译配新 JAR。`Inspection`、`SharedWorkspace`、`ConfirmedUpdate` 和编程、审批、提案、写作、流式示例的输出分别一致。并发编辑每次均一次成功、一次冲突，获胜会话可变。[设计附录](design-0.4.0.md#附录-在-031-上验证组合)的旧字节码在两版均通过 8 项检查。
2. 独立验证 `new Harness.Builder()`、两种 `ModelRequest` 构造方法以及普通与流式 lambda。用独立类加载器对照新旧 JAR 的公开及受保护类型、构造器、字段、方法和记录组件，旧版 821 项均保留。`javap` 报告主版本 61，`jdeps` 只列出 `java.base`。
3. 用本地已编译的 Chat Book 消费端替换类路径中的核心 JAR。`ChatAgentContractTest`、`DraftReviewStagesTest`、`ProjectReadContractTest`、`ProjectReadLoopTest` 和 `ProjectResourceReaderTest` 共 67 项，在两版上分别全部通过。此次验证覆盖旧接入的兼容性，未修改 Chat Book 源码，也未连接生产模型、外部检索或审批服务。
