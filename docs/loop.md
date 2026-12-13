# 多轮运行与模型接入

[设计首页](README.md) · [单轮接口](runtime.md) · [串行工作流](collaboration.md)

## 运行一项任务

宿主创建 Workspace 和 ContextAssembler 后，将身份、环境、工具注册表及模型客户端交给 AgentRuntime.agent。每次调用返回的 AgentLoop.run 都会新建独立的观察记录、调用 ID 集合和输入轨迹。[完整可执行示例](../examples/inspection/src/main/java/online/putl/example/Inspection.java) 使用确定性客户端，接入真实网关时只需替换 ModelClient 的实现并配置相应的工具和规则。

```mermaid
sequenceDiagram
    participant H as 宿主
    participant L as AgentLoop
    participant R as RuntimeBinding
    participant M as ModelClient
    participant T as ToolRegistry
    H->>L: run(task, maxTurns, cancelled)
    loop 每轮一个决策
        L->>R: 刷新环境与角色视图，按预算组装输入
        R-->>L: ModelRequest
        L->>L: 复核发送权限和请求预算，通过后记录输入轨迹
        L->>M: decide(request)
        alt Use
            M-->>L: 调用 ID、工具名、参数
            L->>L: 检查调用 ID 和可选的重复策略
            L->>R: 检查版本
            R->>T: 校验工具、参数、资源权限和取消信号
            T-->>L: Observation
        else Ask
            M-->>L: 待澄清的问题
            L-->>H: NEEDS_INPUT
        else Finish
            M-->>L: 答复与变更提案
            L->>R: 验收通过后按版本提交
            L-->>H: COMPLETED
        end
    end
```

## 每轮模型能看到什么

1. 读取角色有权访问的工作区快照。项目目标和全局规则对全部角色可见。工具由 AgentProfile 的许可和宿主实际注册取交集。
2. 逐轮调用 `Environment.inspect(role)`。ProjectEnvironment 只读取明确指定的规则文件，按项目根到当前目录的顺序加载，使用累计 UTF-8 字节限额。相对工作目录以项目根为基准。仅对可信项目启用，宿主应控制规则内容和目录写入权限。路径检查无法防止并发替换目录。
3. 依次加入 project、适用的局部规范、role、goal、task。角色权限在程序中独立校验。环境事实、普通文件、成果和工具返回均作为 DATA，不要把这些内容提升为系统指令。
4. 加入轮次和可写键、位置、环境事实、可见工具以及最新观察。这些块必须放得下。历史观察和其他可选资料竞争剩余预算，历史观察的优先级为产生它的轮次。Contributor 不能使用以 @ 开头的内部来源名。
5. 选择完成后，结构化观察按时间顺序返回。InputTrace 只记录输入版本、来源、成本和省略项，不复制正文。来源名仍可能包含敏感路径，记录日志前要检查。

### 按角色加载项目规则

```java
var environment = new ProjectEnvironment(root, directory, "RULES", 16_384)
        .withRoleRules("REVIEW_RULES", role -> role.id().equals("reviewer"));
```

运行时把绑定的角色传给 `Environment.inspect(role)`。每轮先筛选规则文件名，再按根目录到工作目录的顺序读取。每层先读公共文件，再按注册顺序读适用的附加文件。未匹配的文件不会被打开。所有匹配文件共享字节上限，缺失的文件仍可跳过，读到的非空规则均为必需指令。配置附加规则后手动预览也需传入角色。

只注册宿主信任的文件。可选参考资料可用 [SnapshotReader](typed-runtime.md#按版本分段读取) 授权读取，作为普通数据。规则内容不能修改工具许可或工作区读写权限。

### 撤权后的历史

工具目录和 `Tool.authorize` 只限制新调用。工具不可用时，先前获准的观察默认仍可进入下一次请求。若授权覆盖整次运行，可传入 `agent.run(task, maxTurns, () -> !granted.get())`，撤权后停止运行并返回 `CANCELLED`。

在 `0.2.0-SNAPSHOT` 中，`ToolRegistry` 会在 `Tool.authorize` 通过后再次检查工具可用性和 `guarding(...)` 注册的目标权限。可用性和目标检查需要支持重复调用。交互审批放在 `Tool.authorize` 中，每次派发只询问一次。参见 [V2 开关、授权与写入](harness-v2.md#开关授权与写入)。

若需逐项判断能否发送，在 `agent.authorizingRequests(request -> request.observations().stream().allMatch(this::mayDisclose))` 中按当前身份、资源和版本核验本轮选入的观察。宿主提供 `mayDisclose`，也可同时检查其他输入。所有检查依次通过才调用模型。拒绝时返回 `DENIED`，本轮不增加轨迹，已完成的原始观察仍交给宿主。检查无法收回先前已发送的内容，适配器还应在实际传输前核实权限。

### 长输出与记忆

默认完整保留工具结果。对于长日志，可以在构造 AgentRuntime 时传入第三个参数 `ObservationRenderer.excerpt(4000, 800)`。最近一次成功输出保留首尾合计 4000 个 Unicode 码点，更早的每条最多保留 800 个，并在中间标明省略数量。标记和其他元数据仍需通过最终预算检查。结构化内容建议用自定义 ObservationRenderer 提取关键字段，避免截断 JSON。

模型只能看到投影且通过预算的观察。RunResult.observations() 包含本次运行的原始记录和调用参数，供宿主核查。摘录不会限制宿主内存占用，工具本身应限制读取量。没有跨运行自动记忆，长期资料由宿主通过 Contributor 按需加载。

### 省略被覆盖的读取

在创建运行时前，使用 `var compact = assembler.omittingCoveredReads(Set.of("read"))` 取得新的组装器。只指定返回值可被同版正文替代的只读工具。若还需保留每次调用的其他信息或副作用回执，应沿用默认组装器。

同一工具的两次成功读取都须包含单段[正文证据](typed-runtime.md#核对本轮可见的正文)，并且本轮投影未改写。较新的读取已选入预算，资源、版本、表示形式相同，且单个新区间包含旧区间时，才会连同旧调用一起省略。多页不拼接推断，失败、摘录和预算超限的读取不能替代旧页。最新观察仍是必需项。省略项记入 `InputTrace.omitted()`，释放的预算继续分给后续候选。

## 接入渠道

[ModelClient](../src/main/java/online/putl/harness/client/ModelClient.java) 每轮同步返回一个完整决策。需要提前展示模型文本或工具进度时，可用 [StreamingModelClient 与 runStreaming](streaming.md)。两种入口的请求都是自包含的，适配器无需自行累积历史。选择其中一种映射方式即可。

| 渠道能力 | 传输内容 |
| --- | --- |
| 支持原生工具 | 将 messages() 映射为分层消息，tools() 映射为工具声明，observations() 映射为按时间排列的调用及结果，保留调用 ID |
| 文本输入 | 按 context().blocks() 的类型与来源渲染，保留轮次标识，解析返回的单个动作 |

原生工具投影已计入 context，重复发送会浪费预算。measure 是宿主提供的计量函数，生产环境还需预留消息包装、协议和输出的开销。当前参数为具名必填字符串，一轮只接受一次调用。需要多调用、厂商签名或不透明响应 ID 的协议须由适配器自行处理。

- **Use** 请求工具。调用 ID 在一次运行内必须唯一。未开放的工具与未知工具均返回 DENIED 观察，参数名不匹配返回 INVALID_ARGUMENTS，执行异常返回 FAILED。模型可以在下一轮据此调整。工具授权回调必须验证资源范围及参数值。
- **Ask** 结束本次运行并把问题交给宿主。后续由宿主带上补充信息开启新运行。
- **Finish** 携带答复及可选变更。无变更时工作区版本不递增。通过 requiring 添加的验收条件全部满足后才会尝试写入，工作区再次检查角色权限和版本。

### 发出请求前预留输出空间

`agent.withRequestBudget(8192, 1024, adapter::estimateInput)` 为输出预留 1024 个单位。宿主按渠道实际编码方式估算整次输入，包含消息包装和工具声明。原生工具渠道分别计算 `messages()`、`tools()`、`observations()`，纯文本渠道按渲染后的块计算。不要再叠加 `context().cost()`。这些估值不代表实际账单。

本例允许的输入上限为 7168。先按块预算组装并授权，之后才做请求估算。超限直接返回 `CONTEXT_LIMIT`，不会增加输入轨迹、调用模型或重试压缩。估算为负时返回 `RUNTIME_FAILED`。多次配置的限制需全部满足。输出上限由适配器传给模型。

## 停止连续重复读取

对于结果稳定的读取，可设置 `agent.stoppingOnRepetition(2, Set.of("read"))`。同一工具连续两次调用参数相同、原始返回正文和证据一致且均为 `SUCCESS` 时，第三次同参数调用在派发前返回 `NO_PROGRESS`。这次决策计入模型请求次数，不产生工具事件和观察。仍允许模型直接完成、提问或换用其他操作。复用调用 ID 始终优先返回 `DUPLICATE_CALL`。

默认关闭。阈值至少为 2，重复配置会替换上一策略。参数按键值精确比较，保留路径、版本和分页位置。检查使用本次运行的完整记录，不受摘录和历史筛选影响。不要将轮询、写入或可能随外部状态改变的操作列入集合。未绑定版本的相同参数无法预知下一次读取是否会变化。

## 返回状态与重试

| RunResult.status() | 宿主处理 |
| --- | --- |
| COMPLETED | 使用 message 和 committedVersion。只读任务也有完成时的版本 |
| NEEDS_INPUT | 向用户展示问题，补齐信息 |
| REJECTED、DENIED | 检查验收规则或操作权限，不发布未通过的成果 |
| TURN_LIMIT、CONTEXT_LIMIT | 检查轮数或必要资料成本。最后一轮若为工具调用，该工具可能已执行 |
| CONFLICT | 工作区版本已变化，或 [checkedArtifact](collaboration.md#判断反馈是否仍然有效) 的输入条件已失效。重新读取并核实已有副作用 |
| DUPLICATE_CALL | 客户端复用了调用 ID，重复动作已阻止 |
| NO_PROGRESS | 已启用重复检测，连续相同的成功读取触发停止。检查任务和已有证据 |
| CANCELLED | 调用方取消、线程中断或回调报告取消 |
| MODEL_FAILED、RUNTIME_FAILED | 检查网关或宿主回调，使用脱敏的宿主诊断日志定位原因 |

RunResult.trace() 记录实际尝试的模型请求。准备输入失败的轮次不会增加轨迹。多轮运行失败时保留已完成的工具交换，无自动重放。外部 I/O 与工作区提交无法组成原子事务，操作可能已生效但没有返回结果。写工具需单独设计幂等和状态核对。

取消通过 BooleanSupplier 和线程中断协作实现。长耗时 ModelClient 和 Tool.Handler 需要主动检查 cancelled 并配置网络超时。工作区版本只覆盖此内存实例，不能检测外部文件、数据库或远程资源的版本变化。

### 下游升级检查

`Observation` 保留原五参构造器和访问器，新增的 `evidence` 会参与记录相等性、哈希和默认字符串输出。使用记录模式解构或反射序列化时应检查字段变化。请显式映射渠道需要的调用和文本，避免发送整条记录中的宿主元数据。对 `RunResult.Status` 做穷举匹配的调用方需补上 `NO_PROGRESS`。

## 核对工具是否已经执行

工具可能在外部操作生效后抛出取消异常。此时 `RunResult` 没有这次观察，宿主可以通过 [RunEvent](../src/main/java/online/putl/harness/observability/RunEvent.java) 判断是否需要核对外部状态。

```java
var events = new ArrayList<RunEvent>();
var result = agent.observing(events::add).run("核验输入", 4);
```

每次有效的 `run` 先发出 `Started`，返回结果时发出一次 `Finished`。后者记录最终状态、模型调用次数和运行耗时。通过调用 ID 去重并进入执行端口的每次尝试都会产生一个 `ToolFinished`，即使被拒绝或取消也会记录。重复 ID 在派发前被拦截，不产生第二条工具事件。

| ToolFinished.outcome() | 内置运行时的含义 |
| --- | --- |
| NOT_STARTED | 未进入工具处理器，例如授权被拒绝或执行前已取消 |
| RETURNED | 工具正常返回。之后的取消或冲突仍会阻止工作区提交，外部业务结果由宿主核对 |
| UNCERTAIN | 处理器已开始但没有可用的返回值。先检查操作回执，避免重复执行 |

`observationStatus()` 单独表示工具交换的状态，取消导致没有观察时为空。授权回调和处理器抛异常都可能得到 `FAILED`，可通过上表区分。自定义 [TurnRuntime](../src/main/java/online/putl/harness/core/port/TurnRuntime.java) 若只实现旧版 `execute`，非成功结果保守记为 `UNCERTAIN`。需要精确区分时，覆盖带 `Tool.Attempt` 的重载，在处理器入口调用 `markStarted()`。

事件用运行 UUID 与轮次关联，不含工具名、调用 ID、参数、输出或异常正文。耗时单位为纳秒。监听器同步运行，重复调用 `observing` 会替换上一监听器。监听器抛出的 `RuntimeException` 不改变运行结果。多个运行共享监听器时由宿主保证线程安全。事件用于诊断，持久化审计和幂等仍需由宿主实现。
