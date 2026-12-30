# 文档工作区示例

试着在右侧选一节，发出「摘录这里」，再切换到另一章，点击第一条回答下的来源。页面会重新打开第一次读取的那个版本、那个位置。手机上点「工作区」可以打开同一份目录。

示例使用本仓库的设计文档和接入说明，演示如何让用户和 Agent 操作同一个对象。它使用 `0.4.0-SNAPSHOT` 的 `HarnessOptions` 设置上限，用 `WorkspaceModule` 分别注册检索、读取和事件订阅。模型由本地规则模拟，运行时无需密钥或外部服务。

## 启动

安装 JDK 17+ 和 Maven。在仓库根目录用 PowerShell 执行以下命令。第一个命令把本仓库当前版本安装到本地 Maven 仓库。

```powershell
mvn install
mvn -f examples/workspace/pom.xml package
java -cp "examples/workspace/target/classes;target/suiyi-harness-0.4.0-SNAPSHOT.jar" online.putl.example.workspace.WorkspaceExample
```

打开终端打印的本机地址。服务仅监听 `127.0.0.1`，默认分配空闲端口。在类名后加 `8080` 可以指定端口。按 `Ctrl+C` 停止服务。macOS 和 Linux 的 classpath 分隔符用 `:`。

## 试用与验收

| 操作 | 应看到的结果 |
| --- | --- |
| 浏览目录、筛选文件并预览章节 | 只访问宿主的目录和预览接口，尚未调用模型 |
| 点击目录右上方「多选」，依次选择三个章节，点「摘录所选章节」 | 2 轮完成，按选取顺序展示三段摘录和三个来源。逐一点击可回到对应章节 |
| 点 `摘录「用户视角」` 或选中该节后输入 `摘录这里` | 直接读取，2 轮完成。点击来源回到 `design-0.3.0.md` 第 9 行 |
| 保持原选区，输入 `查找 核心抽象` | 输入框隐藏原选区，先按标题检索再读取，3 轮完成 |
| 输入 `查找 模块装配` | 返回 0.4.0 设计文档第 6 节的摘录和来源 |
| 输入 `查找 工作区` | 显示多个候选，等待选择。点任一项后才读取对应章节 |
| 输入 `查找 没有这个章节` | 提示更换关键词，没有来源链接 |
| 切换预览，再点击历史回答的来源 | 打开该回答实际读取的章节，位置和版本可以核对 |

「轮」表示一次模型决策。检索只比对二级标题，支持直接输入关键词，或以「查找」「搜索」「找一下」开头。右侧筛选还可以匹配文件名。摘录优先取前两行普通正文，最多截取 420 个 Unicode 码点，预览可以阅读整节。

## 开发者从哪里改

| 入口 | 本例负责的事 | 接入业务时的替换点 |
| --- | --- | --- |
| [Manual.java](src/main/java/online/putl/example/workspace/Manual.java) | 用文件名、文档版本和标题行号构造 `ResourceRef`。`discover` 返回授权标题，`resolve` 校验精确位置与版本 | 对接自己的数据源，在发现、解析和实际读取时检查身份和权限 |
| [Guide.java](src/main/java/online/putl/example/workspace/Guide.java) | 打开工作区，注册 `find` 和 `read`。明确选择的章节由 `TaskRequest.references` 传入，最多 8 节，最多并发读取 4 节，检索从空选区开始。`ResourceEvent` 给宿主提供候选引用 | 按业务定义工具、模型和验收条件。当前验收要求每个目标都有一条读取来源，回答与实际摘录一致 |
| [WorkspaceExample.java](src/main/java/online/putl/example/workspace/WorkspaceExample.java) | 浏览和来源回跳都经 `UserResources` 校验。浏览器只拿到宿主的临时章节键和展示数据 | 从已验证的登录态确定访问范围，为每个用户隔离工作区句柄 |
| [app.js](src/main/resources/web/app.js) | 控制输入框选区、目录、候选和来源回跳 | 将选区和引用映射到自己的页面组件，保持用户能看清本次提交的对象 |

可以从 [GuideTest](src/test/java/online/putl/example/workspace/GuideTest.java) 阅读任务如何运行，再看 [WorkspaceExampleTest](src/test/java/online/putl/example/workspace/WorkspaceExampleTest.java) 验证接口如何过滤信息。运行 `mvn -f examples/workspace/pom.xml test` 可单独复测。

## 接入时发现的问题

- **合法检索被拒绝。** 候选只含标题，发送校验拿到完整说明，曾触发 `DENIED`。框架现只核对实际提供的字段，省略的说明不会被填回请求。名称、类型或已提供的说明发生变化仍会阻止发送。
- **多行内容被截断。** 旧示例手动取反馈的最后一行，还固定搜索 South。现在从任务取词，通过 `ModelRequest.sourceText(callId)` 获取完整、带可信来源的读取正文。
- **用户难以区分目标。** 同一文件内的同名标题要展示行号。选择候选时要同步更新选区和已打开的预览。来源始终从 `RunResult.citations()` 取得，不从回答文本解析。

## 两个会话同时提交

编译后在仓库根目录运行独立的内存写入示例。它不修改仓库文件或浏览器中的文档。

```powershell
java -cp "examples/workspace/target/classes;target/suiyi-harness-0.4.0-SNAPSHOT.jar" online.putl.example.workspace.ConcurrentEdits
```

[ConcurrentEdits](src/main/java/online/putl/example/workspace/ConcurrentEdits.java) 让两个会话在通过授权后同时提交标题和正文。两者共享文章版本，因此只有一个 `COMPLETED` 并收到 v2 回执，另一个是 `CONFLICT`。业务存储在提交的短临界区核对目标、规则版本和命令内容。更换无关背景不影响提交。重复确认使用同一份回执。示例只保障本进程内的一致性，生产接入需在持久化边界保证条件写入和幂等。

若客户端没有收到提交响应，可先用 `store.receipt(actor, key)` 只读核对原回执，避免重发命令。未查到可见回执时仍需向业务系统确认最终状态。测试同时覆盖并发确认、变更内容不匹配及另一主体尝试读取回执。

## 示例边界

- 这是单用户、只读的本机演示。每次发送创建单独会话，聊天记录只在页面内保留。规则模型仅支持检索和摘录，无法回答任意自然语言问题。
- [pom.xml](pom.xml) 在构建时从 [docs](../../docs/) 收录五份 Markdown。修改文档后需重新打包、重启并刷新页面。服务重启后旧页面中的临时章节键失效。
- 示例只处理单页目录，最多 `ResourceQuery.MAX_LIMIT` 个章节，当前上限为 100。更大的数据源需要实现游标翻页。目录通过 `UserResources.resolveAll` 解析，内存提供者按索引查找。接入远程数据源时可覆盖 `ResourceProvider.resolveAll`，在同一个检查点内合并查询。
- 示例使用固定的授权范围。真实登录、动态撤权、历史版本存储和跨请求记忆需要宿主实现。更完整的契约见[共享工作区设计](../../docs/design-0.3.0.md)。
