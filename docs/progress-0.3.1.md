# suiyi-harness 0.3.1 实现与验收

[详细设计](design-0.3.1.md) · [设计首页](README.md)

## 基线

起始提交 `6f922e1`，JDK 21 按 Java 17 目标编译。`mvn --offline verify` 基线共 181 项，180 项通过，1 项因 Windows 账户无符号链接权限跳过。已保留 0.3.0 JAR 及使用它编译的独立消费端用于回归。

## 完成功能

### 按轮组织工具观察

单项沿用原来源名，多项反馈使用轮次和原始位置。预算检查按整批取舍，未选中的读取不会淘汰旧证据。`TurnInputsTest` 覆盖整批超限、历史整组省略和按原序回传。

### 批量决策与调用预算

新增 `Decision.Batch`、`Decision.batch` 和三种注册模式。按整批检查重复 ID、独占工具和预算，允许每项携带私有输入并只记录一次用量。`maxCallsPerTurn` 默认 1，`maxToolCalls` 默认等于总轮次，所有阶段共用。当前先按序派发。`BatchDecisionTest` 与重复检测、私有输入和多阶段测试共 22 项通过。

### 按检查点批量解析与授权

`ResourceProvider.resolveAll` 保留旧提供者的逐项回退，用户侧 `UserResources.resolveAll` 和模型侧按用途分别批查。`BulkResolutionTest` 实测每轮最多 8 项时，1、3、10、30 个资源的逐项解析次数是 6、18、70、270，批量实现为 6、10、25、67。两次 `USE` 仍逐项检查。全量 191 项，190 通过，1 跳过。

### 业务条件冲突与拒绝

新增 `Tool.Result.conflict`、`denied` 和跨阶段 `maxConflictReplans`。明确冲突按批计数，不重放写入。下一轮仍复核发送权限。`ToolConflictTest` 在两会话通过预检后同步放行，业务原子比较只提交一次，另一次收到冲突。包含审批和引用的 23 项测试通过。
