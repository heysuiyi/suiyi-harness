# suiyi-harness 0.3.0 实现记录

[详细设计](design-0.3.0.md) · [文档首页](README.md)

本次从 `v0.2.1` 开始，每个功能和对应的测试、记录一起提交。文末对照设计稿第 9 节逐项验收。版本发布和远程推送不在本次变更范围内。

## 基线

实现前执行 `mvn --offline verify`，145 项测试中 144 项通过，1 项跳过。保留 Java 17 编译目标和仅依赖 `java.base` 的运行时。

## 已完成功能

### 01 资源契约和请求快照

定义资源标识、可选版本与选区、授权用途、提供者、工具和结果契约。`TaskRequest` 在发送时复制列表，按显式引用、选区、活动对象的顺序取目标，后台标签不参与。Maven 项目版本已切至 `0.3.0`。`ResourceContractTest` 验证身份、快照和分页边界。

### 02 工作区句柄和用户资源入口

`openWorkspace` 绑定已验证身份，按句柄创建提供者。用户可独立解析和分页发现资源。多个会话独立装配，共享句柄在访问或会话存续时拒绝提前关闭。`WorkspaceHandleTest` 覆盖无模型浏览、命名空间、并发关闭、部分失败回收和异常页。

### 03 任务目标与预算

`Session.run(TaskRequest)` 只向首阶段提供目标，按角色解析并固定版本。模型通过 `ModelRequest.resources().targets()` 获取代号与预算内描述，每轮复核发送权限。`TaskTargetsTest` 验证优先级、跨阶段隔离、无效范围、撤权、版本冲突和可选描述裁剪。

### 04 资源操作与发现

`WorkspaceContext.resourceTools()` 创建普通工具。`on` 只接收本轮获准的目标，审批前后复核身份和范围。`discoveryTool` 隔离查询和翻页代号。成功取用和发现通过 `ResourceEvent` 反馈，`ResourceToolsTest` 验证授权、错误来源、同名候选和跨用户隔离。

### 05 来源核验与最终交付

`Decision.Finish.citing` 选择来源，运行时仅对最后一次请求实际包含的成功反馈复核展示权限。阶段验收读取 `finish.citations()`，只有验收和成果提交都通过后才交付 `RunResult.citations()`。`ResourceCitationTest` 覆盖伪造、预算裁剪、跨阶段重放、直接完成及撤权。

### 06 独立消费端

`examples/inspection` 依赖本次构建的 0.3.0 JAR。新增 `SharedWorkspace` 控制台示例，用两个会话分别处理用户点选和模型发现的目标，再按来源打开原版本。独立 Maven 打包与运行通过，原有 `Inspection` 仍输出 90 秒。

### 07 业务回执与幂等确认示例

独立消费端 `ConfirmedUpdate` 演示由宿主保存提案、重新确认身份和预期版本、按回执幂等提交。示例验证工具开始后取消只核对待处理记录，两次确认只产生一次写入。业务数据仅在示例进程内保存。
