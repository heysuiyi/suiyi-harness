# 持续会话与历史

默认的 `harness.conversation()` 为每个新会话创建独立的内存存储。应用可以保留 `ConversationStore.memory()` 实例，在同一进程内重新打开。需要跨进程恢复时，为已核验的用户、工作区和会话选定独立文件。

```java
Path file = Path.of("private", "draft-42.jsonl");
var store = ConversationStore.jsonl(file);
try (var chat = harness.conversation(store)) {
    chat.prompt("给开头拟两个标题").onText(System.out::print).result();
    chat.prompt("保留第二个").result();
}

// 另一个进程可以使用同一文件，重新绑定工作区后继续。
try (var chat = harness.conversation(ConversationStore.jsonl(file))) {
    var previous = chat.messages();
    chat.prompt("把这个标题压缩到十个字").result();
}
```

上例假设工作区无需业务资源提供方，且前两次任务都已完成。已配置资源提供方的应用通过 [Workspace](workspace.md) 重新取得授权范围，再用工作区句柄打开会话。日志里的资源引用、工具调用和历史审批都不授予当前访问权限。

## 单独开始新任务

```java
try (var chat = harness.conversation(store)) {
    chat.prompt(TaskRequest.independent("给新故事拟一个大纲"))
        .followUp("把结尾改成开放式").result();
    chat.prompt("沿用这个结尾，精简第二幕").result();
}
```

第一条独立任务消息在当前分支建立边界。后续追问和重开会话都从这个边界开始选择历史，不会重新带入此前的摘要、问答或资源焦点。分支回到边界之前的节点时，仍能按那条路径的授权范围使用原有记录。原始消息始终保留。

同一次调用可以包含多轮问答。工作区回放时将每个追问与实际对应的回答配对。若追问中途等待审批，恢复点会记录本阶段的起始位置，从而在重启后保留原始任务和追问的先后顺序。

## 从同一个回答尝试两个方向

```java
try (var chat = harness.conversation(store)) {
    chat.prompt("给出故事大纲").result();
    String outline = store.load().leafId().orElseThrow();

    chat.prompt("从人物视角写开头").result();
    String character = store.load().leafId().orElseThrow();

    chat.branch(outline);
    chat.prompt("从环境描写开始").result();
    chat.branch(character);
    chat.compact("已确定三幕大纲，主人公在暴雨中抵达码头。", 1);
    chat.prompt("接着写下一段").result();
}
```

`branch(id)` 将当前叶节点移到指定记录。下一次追加从这个节点继续，旧分支保留。建议保存已完成任务的 `leafId()`，这样会保留同一次提交附带的元数据。切换分支不会撤销工具在外部系统中产生的更改，也不会重复执行工具。

`compact(summary, keepLastPrompts)` 由应用提供摘要。当前任务使用分支内最新一次摘要，并按用户消息边界保留最近 N 轮，0 表示只保留摘要及之后追加的消息。再次压缩时，应用应将同一任务先前摘要中的必要信息合并到新摘要。提高保留轮数不会自动展开已压缩的前缀，也不会越过独立任务边界。压缩不会删除磁盘内容。摘要只应覆盖当前任务被替换的内容，并按这些内容的授权范围处理。

| 读取方式 | 内容 |
|---|---|
| `chat.entries()` 或 `store.load().entries()` | 按写入顺序排列的所有分支，包括消息、应用数据和摘要 |
| `store.load().branch()` | 从根节点到当前叶节点的记录 |
| `chat.messages()` | 当前路径的原始消息，包括已压缩内容和失败尝试 |
| `store.load().projection()` | 当前摘要、保留消息、跳过的原始消息数及投影中的审批回执位置 |

投影是历史候选。最终模型输入还受当前工作区授权、轮次完整性和预算限制。应用决定向用户展示哪些消息。不要直接暴露存储快照。

## 审批与恢复

等待审批时释放写锁。宿主核对并完成外部操作后，调用 `chat.recordToolResults(reference, outcomes)` 写入完整结果，再通过 `chat.resume(reference).result()` 继续。二者可以跨进程。相同引用和结果可以重复回填，冲突结果会被拒绝。尚有恢复点时禁止切换分支和压缩。跨分支保留审批引用以防重复使用，但只有当前路径上实际存在的结果节点能作为该路径的回执。

会话提交只覆盖历史、恢复点和回执。外部写入和会话提交之间发生故障时，宿主需要使用业务幂等键或查询外部交易状态确认结果。

## 应用数据与自定义存储

```java
try (var writer = store.acquire()) {
    var before = store.load();
    var data = JsonObject.of(Map.of("title", "雨夜"));
    writer.commit(before.version(), ConversationStore.Change.custom("book.title", data));
}
```

`Custom` 保存私有 JSON 数据，不会自动变成模型消息。通过 `Change(messages, continuation, receipt, extra)` 可以在同一次提交中将自定义记录追加在消息之后。独立提交 `Change.custom(...)` 不会清空已有恢复点。

实现 [ConversationStore](../src/main/java/online/putl/harness/ConversationStore.java) 时，为每个会话提供独占的提交句柄，竞争时立即失败。检查预期版本，使用 `before.next(change)` 计算新快照，并以版本为条件原子写入。保存全部节点、当前叶节点、版本、恢复点和回执。支持事务的应用可以只追加新增节点，同时更新其余状态。写锁要覆盖一次完整调用，进程退出后可释放。

## 文件格式与故障边界

每行 UTF-8 JSON 表示一次提交，包含格式版本、递增版本、新节点、选定叶节点、恢复点及新增回执。一次提交可能包含多条消息，也可能只移动叶节点。文件内保留原始内容块、工具参数与结果、用量和供应商签名。类型通过封闭的标签集合恢复。

文件实现适用于支持文件锁的本地文件系统。写入方独占同目录的 `.lock` 文件，每次追加完整行后强制刷盘。保留锁文件，避免其他进程另建锁。未以换行结束的尾部视为中断写入，读取时忽略，下一个写入方在持锁后截断。已换行的记录解析失败、版本跳跃或父节点错误时停止恢复。若写入异常，重新读取确认提交状态后再决定后续操作。

文件采用明文，可能包含图片、私有文本和工具输出。目录和文件名由宿主控制，妥善设置访问权限、备份与保留期限。不要将外部上传文件作为可信日志使用。跨主机部署或长历史需要索引时，可实现数据库存储。
