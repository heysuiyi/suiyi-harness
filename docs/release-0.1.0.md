# suiyi-harness 0.1.0

2026-12-13 · 首个正式版 · Java 17+ · [安装和示例](../README.md#maven-依赖) · [设计与边界](README.md)

Maven 坐标为 `online.putl:suiyi-harness:0.1.0`，对应 Git 标签 `v0.1.0`。通过 Nexus 的 `maven-public` 获取单个 JAR。运行时仅依赖 `java.base`。

## 首版能力

| 入口 | 交付范围 |
| --- | --- |
| [单轮执行](runtime.md)与[多轮循环](loop.md) | 角色权限、规则加载、输入预算、工作区版本、工具执行、输入轨迹和执行事件 |
| [结构化任务与正文证据](typed-runtime.md) | 动作去重、候选复验、按版本分页、正文范围验收、按覆盖关系省略历史 |
| [串行工作流](collaboration.md) | 阶段验收、成果交接、总轮次及共享截止时间。已完成的阶段独立保留提交 |
| [流式输出](streaming.md) | 按运行和阶段接收模型预览与工具进度。只有完整决策可以派发工具或提交成果 |

模型适配、外部存储和业务授权由宿主提供。工作区保存在内存中，取消采用协作方式。自主调度、并行评审、跨进程事务和运行中会话恢复留待后续评估。

## 从开发快照升级

- [工具授权期间发生版本变化](../src/test/java/online/putl/harness/core/RunEventTest.java#L83)时，内置运行时在进入处理器前返回 `CONFLICT`，事件为 `NOT_STARTED`。外部写入仍需在目标系统中核对版本和幂等性。
- [单轮输入组装期间发生变更](../src/test/java/online/putl/harness/AgentRuntimeTest.java#L57)时，调用 Actor 前抛出 `ConcurrentModificationException`。重新获取当前输入后再决定是否执行。
- [文本版本计算](../src/test/java/online/putl/harness/runtime/workspace/TextSnapshotTest.java#L28)采用严格 UTF-8 编码。首次读取或生成规则引用时，未配对的 UTF-16 代理项会触发 `IllegalArgumentException`。
- `Observation` 保留五参构造器，新增的 `evidence` 会影响记录解构、反射序列化及相等性。穷举 `RunResult.Status` 的代码需处理 `NO_PROGRESS`。详见[下游升级检查](loop.md#下游升级检查)。

## 宿主接入注意事项

**撤权后的历史。** 撤销工具许可会阻止新调用。已读取的正文默认仍可进入后续请求。若授权也覆盖历史内容，按[发送权限检查](loop.md#撤权后的历史)配置 `authorizingRequests` 或绑定取消信号，拒绝时分别返回 `DENIED` 或 `CANCELLED`。[跨轮测试](../src/test/java/online/putl/harness/runtime/tool/SnapshotReaderTest.java#L132)验证两种方式都能阻止第二次模型请求，宿主仍能核查原始观察。

**工作流取消。** 建议在取消回调中返回 `true`。这样普通和流式工作流均返回 `CANCELLED`，并保留已完成阶段的结果。若回调在[阶段之间](../src/main/java/online/putl/harness/orchestration/Workflow.java#L69)直接抛出 `CancellationException`，异常会传给调用方，无法取得 `Workflow.Result`。两种情况均保留先前提交。

**流式输出。** 模型文本和工具进度仅供预览。适配器需要核实终止原因，最终发布和交接以完整决策及验收结果为准。

## 版本验证

| 检查 | 实测结果 |
| --- | --- |
| 干净构建与回拉验证 | `mvn clean verify` 通过。Java 17 和 21 各发现 96 项，95 通过、0 失败、0 错误、1 跳过。对回拉 JAR 重跑结果一致 |
| [符号链接测试](../src/test/java/online/putl/harness/runtime/environment/ProjectEnvironmentTest.java#L116) | Windows 账户无创建符号链接的权限。用临时 Jimfs 作为 JUnit 临时目录，原测试在模拟 Unix 和 Windows 文件系统上均通过。原生符号链接行为仍待核实，项目未增加依赖 |
| 产物与分发 | 83 个 class 的主版本均为 61，`jdeps` 只列出 `java.base`。从本地文件仓库重新解析 `0.1.0` 的 POM 和 JAR，JAR 的 SHA-256 与构建产物一致 |
| [只读示例](../examples/inspection/src/main/java/online/putl/example/Inspection.java) | 两个运行时均输出 `Batch duration: 90 seconds (2 turns)`。按旧版编译的示例也能直接运行。修改临时样本使总时长不符后得到 `REJECTED` |
| [流式示例](../examples/streaming/Streaming.java) | 正常结束得到 `COMPLETED Hello world`，缺失终止标记得到 `MODEL_FAILED`，空答复得到 `REJECTED` |
| Unicode 分页与证据映射 | 每个运行时额外检查 500 组文本、12,464 页和 15,257 个保留片段，摘要、分页拼接及片段对应的原文一致 |

编译使用 Maven 3.9.11 和 JDK 21 的 `--release 17`。示例使用本地确定性客户端，无需连接真实模型网关。
