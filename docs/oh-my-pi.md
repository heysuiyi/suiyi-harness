# 对照 oh-my-pi 的运行时设计建议

[设计首页](README.md) · [多轮契约](loop.md) · [类型化接入](typed-runtime.md) · [角色交接](collaboration.md)

**优先让宿主能核对一项成果依据了哪个版本、模型实际收到了哪些材料、哪些动作已经执行。** 这三件事直接影响单 Agent 的正确性，也决定多个角色能否可靠地交接。

评估基线为 2026-12-12 的 suiyi-harness `0eabc74` 和 [oh-my-pi `d1666eedaa`](https://github.com/can1357/oh-my-pi/tree/d1666eedaad53f4ef7c332a536ae989bdd70c93b)。下文用 OMP 指代 oh-my-pi。对照源码固定在该提交。下表包含第二阶段及后续流式接入，列出已实现的策略和剩余边界，公开接口见[目录与依赖](structure.md)。

## 接入进度

| 进度 | 解决的问题 | 接入位置 | 当前边界 |
| --- | --- | --- | --- |
| 已实现 | 输入过期、阶段沿用旧结果 | [checkedArtifact 与 publishes](collaboration.md) | 宿主指定匹配条件和必交键，默认仍允许空提交 |
| 已实现 | 摘录缺少关键依据 | [分页](typed-runtime.md#按版本分段读取)、[正文证据与验收](typed-runtime.md#核对本轮可见的正文) | 仅跟踪工具实际返回和请求选入的片段。原文存档仍由宿主管理 |
| 可选 | 旧页挤占输入预算 | [omittingCoveredReads](loop.md#省略被覆盖的读取) | 只对显式指定的读取工具启用，保留宿主原始记录 |
| 已实现 | 工具中断后缺少执行记录 | [AgentLoop.observing](loop.md#核对工具是否已经执行) | 按实际派发记录结果，外部操作的核对与重试由宿主决定 |
| 可选 | 撤权后仍会发送已读内容 | [authorizingRequests](loop.md#撤权后的历史) | 工具授权只约束新调用。宿主决定何时停止发送历史 |
| 可选 | 更换调用 ID 反复读取 | [stoppingOnRepetition](loop.md#停止连续重复读取) | 仅比较连续的成功结果，轮询工具可不加入 |
| 可选 | 请求超窗、阶段耗时失控 | [withRequestBudget](loop.md#发出请求前预留输出空间)、[Deadline](collaboration.md#在多个阶段共享截止时间) | 宿主计量协议并配合取消 |
| 可选 | 角色适用的规则不同 | [withRoleRules](loop.md#按角色加载项目规则) | 附加可信文件按角色筛选，公共规范始终适用 |
| 已实现 | 等待完整答复期间无法查看进度 | [模型增量和工具进度](streaming.md) | 按运行显式接收，只有完整决策能触发工具派发或提案验收 |
| 并行前验证 | 多个角色校验同一资源 | `orchestration` | 先预检，再并行只读，统一验收与提交 |

OMP 的 [agent 循环](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/agent/src/agent-loop.ts#L1638-L1663) 提供请求与动作的执行时机，[coding-agent 会话](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/coding-agent/src/session/agent-session.ts#L3089-L3104) 接入具体策略。Harness 可沿用这个分工。`ActionLoop` 保持只管轮次、延迟执行、动作键和停止条件，模型协议留在 `ModelClient`，资源规则由宿主提供。已有类型化任务无需转成字符串工具调用。

## 默认行为验证

用 JDK 21 按 Java 17 编译评估基线，以临时确定性客户端调用公开接口。下表记录未启用新增能力时的行为。具体任务可按上表选择更严格的输入和验收条件。

| 场景与复现条件 | 实际结果 | 设计含义 |
| --- | --- | --- |
| 多轮每块成本为 1，预算为 5，无环境附加值和工具，`result`、`feedback` 都可选 | 五个必需块占满预算，两个成果均被省略，有写权限的角色仍能覆盖结果 | 读权限只界定可访问范围。更新任务还需检查本次输入 |
| 开始运行前已有新版结果和旧版反馈，运行期间无人并发写入 | 按旧反馈更新返回 `COMPLETED` | 工作区版本检查无法识别反馈与结果的依赖关系 |
| 工作区已有结果，发布阶段返回空变更 | 默认两个阶段都完成，下游角色读到旧结果。增加必交键检查后首阶段 `REJECTED`，下一阶段未启动 | 指定哪些阶段必须交付新成果 |
| 工具在处理器内计数一次后抛出 `CancellationException` | `CANCELLED`，处理器进入 1 次，观察数为 0 | 缺少返回记录无法证明工具未运行 |
| 每轮换调用 ID，工具名、参数与返回值相同，轮次上限 3 | 处理器执行 3 次，最终 `TURN_LIMIT` | 调用 ID 去重和识别无进展是两项策略 |
| 默认保留全文，字符预算 600，第一次工具输出 20,014 个字符 | `CONTEXT_LIMIT`，只请求一次模型，原始观察仍有 20,014 个字符 | 入模摘录、原文取回与宿主内存限制需分别处理 |

## 1. 明确交付条件，记录评审依据

OMP 的 [任务结果判定](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/coding-agent/src/task/executor.ts#L3042-L3067) 区分结构化交付、最终报告和中途进度。[迟到结果处理](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/coding-agent/src/task/yield-driver.ts#L49-L58) 还会判断新证据是否让此前的交付失效。Harness 可将这个思路用于[串行工作流](../src/main/java/online/putl/harness/orchestration/Workflow.java)中最容易出错的地方，先确认本阶段交付了什么，再启动下一阶段。

### 仅在提交前核对本轮输入

若结果和反馈能完整放入上下文，宿主可以从可信评审记录取得当时的结果和反馈，配置 `ContextAssembler.artifact("result", 10, true)` 和 `artifact("feedback", 9, true)`。两块都传入原文，来源名由宿主固定。将返回的循环绑定到更新阶段。

```java
static AgentLoop updateStage(AgentLoop processor, String checkedResult, String feedback) {
    return processor.requiring((request, finish) -> {
        var data = request.messages().stream()
                .filter(b -> b.kind() == ContextAssembler.Kind.DATA)
                .toList();
        return data.stream().anyMatch(b -> b.source().equals("result") && b.text().equals(checkedResult))
                && data.stream().anyMatch(b -> b.source().equals("feedback") && b.text().equals(feedback))
                && !finish.changes().getOrDefault("result", "").isBlank();
    });
}
```

该示例在提交前检查输入是否与校验时一致，以及本轮是否提交非空结果。它允许内容相同的重新提交。若要求结果发生变化，可再检查新旧内容的差异。首次发布可以只检查必交键，只读调查仍允许零变更完成。

`requiring` 在模型返回 `Finish` 后才运行。若过期反馈不能发给模型，优先使用[请求前的输入检查](collaboration.md#判断反馈是否仍然有效)，并在提交前调用 `requiring(CompletionChecks.publishes("result"))`。调用工具时仍需在 `Tool.authorize` 和实际写入处独立复核。

### 从短文本推广到资源版本

- 对每份反馈保存目标资源标识、业务修订号和证据引用。写入反馈也会递增 [Workspace](../src/main/java/online/putl/harness/Workspace.java) 的全局版本，因此该版本不能代替资源修订号。
- 宿主在调用 [ReviewLoop](../src/main/java/online/putl/harness/orchestration/ReviewLoop.java) 前固定输入基线。预检未通过只反馈问题，评审退回才把候选和意见一起送回。输入变化后结束本次返工，重新读取和评审。通过前不发布候选。
- 内存工作区继续在提交时检查版本。跨进程发布由宿主在写入处做条件更新，例如要求 `result.revision == reviewedRevision`。单独的 `requiring` 检查与外部写入之间仍可能发生并发修改。

**验收场景**　目标资源从版本 A 更新到版本 B 后，基于 A 的反馈不能直接用于更新 B。即使目标内容未变，若校验依赖的配置发生变化，宿主也应核对配置版本并重新校验。

## 2. 让长输出可取回，让证据范围可核对

OMP 对三个问题分别建模。[输出采集](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/coding-agent/src/tools/streaming-output.ts#L49-L110) 区分预览截断、存档也被截断和存档失败。[已展示行记录](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/coding-agent/src/edit/store.ts#L19-L50) 排除列被裁掉的行，[编辑前校验](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/crates/edit/src/modes/hashline/patcher.rs#L931-L977) 能拒绝以未展示行为依据的修改。[历史筛选](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/agent/src/compaction/pruning.ts#L360-L412) 结合成功状态和[完整读取判定](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/coding-agent/src/tools/read-supersede.ts#L4-L15) 识别可替代的旧结果。

[TextEvidence](../src/main/java/online/putl/harness/runtime/observation/TextEvidence.java) 从宿主提供的读取结果生成，记录来源、版本、表示形式和区间。模型提交的引用只用于查找，不能证明其已收到正文，也不能授予读取或写入权限。

| 信息 | 生产方与用途 |
| --- | --- |
| 资源标识、版本、表示形式 | 宿主确定。源文件、摘要和渲染预览分别处理 |
| 实际展示范围、是否完整 | 采集时记录可取回范围，摘录和预算筛选后再记录本次请求包含的范围。首尾摘录可有两段，中间部分不能计入 |
| 原文引用与保留状态 | 宿主负责保存、过期及访问控制。区分完整可取回、仅存样本、存储失败。没有可用存档时不返回引用 |
| 运行、角色、调用与轮次 | 运行库关联本次请求。对外日志只保留脱敏标识和状态，完整证据留在宿主 |

**内存文本可以直接分页。** 宿主提供当前快照、授权函数和单页上限，显式注册 [SnapshotReader](typed-runtime.md#按版本分段读取)。读取工具接受相对路径、预期版本和起点，每次续读重新授权。按实际 `end` 继续，版本不符时返回 `CHANGED` 且不带正文。区间使用 UTF-16，不能把 [ObservationRenderer](../src/main/java/online/putl/harness/runtime/memory/ObservationRenderer.java) 的 Unicode 码点数当作偏移量。首次读取仍需计算整份内容的摘要，长文本分块编码，后续同一快照复用版本。

**大输出在产生时限制。** 现有 `Tool.Handler` 返回完整字符串，[TurnInputs](../src/main/java/online/putl/harness/TurnInputs.java) 在下一次请求前才做摘录。数十 MB 的日志应由宿主边采集边限量、保存原文或样本，再返回短结果。此时 `RunResult` 保留的是工具实际返回的短结果，原文生命周期由宿主管理。

**按覆盖关系筛选历史。** 启用 `omittingCoveredReads` 后，预算选择从最新必需观察开始。每条实际选入且未经改写的单段读取按工具、资源、版本和表示形式登记范围。只有一个已选区间覆盖旧区间时，才同时省略旧调用和结果。预算不足的新长页不会挤掉仍可放下的旧短页。详见 [TurnInputsTest](../src/test/java/online/putl/harness/TurnInputsTest.java)。

**验收场景**　[中段证据测试](../src/test/java/online/putl/harness/workflow/EvidenceContractTest.java) 把唯一错误放在长文本中段。首尾预览缺失该段时，即使提案声称找到了错误也返回 `REJECTED`。同版取回后允许发布，换版续读返回 `CHANGED` 且验收失败。[撤权测试](../src/test/java/online/putl/harness/runtime/tool/SnapshotReaderTest.java) 验证授权检查和取消均能阻止第二次模型请求。

## 3. 区分动作是否执行和运行如何结束

OMP 区分[尚未执行和已经进入处理器的中断](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/agent/src/agent-loop.ts#L4305-L4344)，[重试判定](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/coding-agent/src/session/turn-recovery.ts#L1809-L1879) 要求有明确证据证明相关调用没有运行。Harness 每轮只消费一个完整决策。流式传输中未完成的调用不会进入历史或触发派发。

内置运行时在 [ToolRegistry](../src/main/java/online/putl/harness/runtime/tool/ToolRegistry.java) 实际调用处理器的边界记录事实，在 [AgentLoop](../src/main/java/online/putl/harness/core/AgentLoop.java) 汇总结束原因。宿主通过 [observing](loop.md#核对工具是否已经执行) 监听[生命周期事件](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/agent/src/types.ts#L1300-L1332)。

| 执行事实 | 典型情况 | 宿主如何处理 |
| --- | --- | --- |
| 未进入处理器 | 工具不可用、缺参、资源拒绝、执行前取消 | 保留原因，重新决策时再次授权 |
| 已进入，结果不确定 | 写入后超时、处理中断、处理器抛异常 | 先按业务操作号核对外部状态，禁止盲目重放 |
| 正常返回 | 工具完成，随后取消或版本冲突 | 保留观察，禁止提交过期提案。工具的业务成功由宿主另行判断 |

诊断事件通过运行标识和轮次关联工具，不记录调用 ID、参数或正文。结束事件只发一次，监听器抛错不能改变运行结果。需要持久审计时，宿主在业务写入处保存幂等键和回执，不能依赖可丢失的监听事件。保留当前无自动重试的默认行为。

**验收场景**　模拟处理器产生副作用后抛出取消异常。运行返回 `CANCELLED`，外部计数恰好增加一次，执行记录为结果不确定。执行前拒绝时计数为零。成功返回后再取消，原观察仍在且工作区无新提交。

## 4. 按需启用单 Agent 策略

| 触发条件 | 借鉴的机制 | Harness 的接入与验收 |
| --- | --- | --- |
| 模型换调用 ID 重复同一读取 | [连续重复检测与轮询豁免](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/ai/src/utils/tool-call-loop-guard.ts#L132-L208) | 保留调用 ID 硬去重。阈值设为 2 时，指定工具连续两次成功返回同一结果后，第三次同参数调用在派发前停止。[重复检测测试](../src/test/java/online/putl/harness/core/RepetitionGuardTest.java) 覆盖翻页、换版本、原始输出发生变化和轮询豁免 |
| 组装成功但实际请求超窗，或阶段耗时失控 | [请求发出前检查](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/agent/src/agent-loop.ts#L1638-L1663)、[预留输出空间](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/agent/src/output-budget.ts#L78-L102)、[固定内容超限时停止压缩](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/coding-agent/src/session/session-maintenance.ts#L5461-L5489) | [请求预算测试](../src/test/java/online/putl/harness/core/RequestBudgetTest.java) 验证预留输出后仍放得下才增加轨迹。固定必需块超限直接停止。[截止时间测试](../src/test/java/online/putl/harness/core/DeadlineTest.java) 验证阶段共用时限且先前提交保留 |
| 项目规范很多，不同角色适用范围不同 | [角色过滤与规则分类](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/coding-agent/src/capability/rule-buckets.ts#L54-L91) | [项目规则测试](../src/test/java/online/putl/harness/runtime/environment/ProjectEnvironmentTest.java) 验证按角色筛选后才读文件，根目录到工作目录共用字节上限。非空指令必选，可选资料经工具授权读取 |

## 5. 将流式预览和最终结果分开

OMP 的[模型事件](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/ai/src/types.ts#L2176-L2199)区分文本片段、工具参数片段和终态，循环在[最终消息可执行性检查](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/agent/src/agent-loop.ts#L2704-L2724)后才准备派发工具。[工具进度](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/agent/src/agent-loop.ts#L4039-L4064)独立于最终结果。Harness 沿用这个顺序，把协议解码、终止原因和参数拼接留给宿主适配器。

[StreamingModelClient](../src/main/java/online/putl/harness/client/StreamingModelClient.java) 只输出可展示的文本，正常结束时返回一个完整决策。`Tool.StreamingHandler` 单独报告进度，返回的正式观察进入后续上下文。两类增量均发给 [runStreaming](streaming.md) 的接收器。运行库不保留预览副本，不推测执行工具。

[中断回归用例](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/agent/test/agent-loop.test.ts#L3462-L3484)表明即使收到完整调用也要在派发前核对截止时间。本库在片段交付前后及最终决策后检查取消，网关负责[释放上游资源](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/agent/src/agent-loop.ts#L2613-L2659)。[离线示例](../examples/streaming/Streaming.java) 演示了逐段交付和提前断流。

## 后续设计

| 触发条件 | 借鉴的机制 | 宿主职责与待验证方案 |
| --- | --- | --- |
| 写入需要人确认，或用户运行中改变要求 | [按操作和目标审批](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/coding-agent/src/tools/approval.ts#L188-L206)、[改令与后续任务](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/agent/src/types.ts#L386-L495) | 宿主将批准绑定到主体、目标、版本、动作及参数，任一变化重新核验。当前可取消旧运行后带补充信息重开，追加任务单独运行。`Ask` 只是请求澄清，不能代表已获批准 |
| 串行评审耗时过长 | [批量预检](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/coding-agent/src/task/index.ts#L1209-L1237)、[有限并发与有序回收](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/coding-agent/src/task/parallel.ts#L84-L126) | 在独立编排层先检查角色、权限上限、产出依赖与最低轮次，静态错误一次返回且零调用。固定同版输入，预分总轮次，仅给无副作用的工具。按原顺序汇总成败，取消后停止派发并等待在途任务结束。必要评审缺失或版本变化时不发布 |

并行验证时，两个只读角色分别检查同一资源的不同约束并返回反馈，宿主在同一版本上统一验收和提交。直接并行写入同一 `Workspace` 的两个键仍可能冲突。保留现有串行工作流的失败语义，已完成阶段不随之后的失败回滚。

## 取舍与验证

- **保留单 JAR 和 JDK 17。** 模型网关、协议适配、凭证轮换、具体存储、渲染器和审批界面由宿主提供。终端交互、Rust 编辑引擎、插件扫描和本地目录约定不进入通用库。
- **先做可复验的短流程。** 先用上面的六组场景固定行为，再比较新增策略。暂缓整段会话回放、自动重试、推测执行、主子递归派工和自主团队调度。
- **比较同一任务的收益。** 固定模型、输入版本与总预算，分别记录错误发布数、重复执行次数、可核对证据的结论数、模型请求次数和总耗时。先保证旧版误写、越权读取和不确定写入的自动重放均为零，再决定是否扩大并行与压缩范围。

可复用的本库测试入口有 [AgentLoopTest](../src/test/java/online/putl/harness/core/AgentLoopTest.java)、[TurnInputsTest](../src/test/java/online/putl/harness/TurnInputsTest.java)、[TextSnapshotTest](../src/test/java/online/putl/harness/runtime/workspace/TextSnapshotTest.java)、[WorkflowTest](../src/test/java/online/putl/harness/orchestration/WorkflowTest.java) 和 [RuntimeIntegrationTest](../src/test/java/online/putl/harness/workflow/RuntimeIntegrationTest.java)。OMP 中可对照[裁剪后编辑](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/coding-agent/test/read-edit-seen-lines.test.ts#L134-L190)、[历史替代](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/agent/test/supersede-prune.test.ts#L193-L296)、[请求前阻止调用](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/agent/test/agent-loop.test.ts#L2500-L2581) 和[任务预检](https://github.com/can1357/oh-my-pi/blob/d1666eedaad53f4ef7c332a536ae989bdd70c93b/packages/coding-agent/test/task/task-preflight.test.ts#L65-L86)的行为用例。
