# 终端编程助手

在项目目录中读文件、查代码、创建文件、精确替换文本或运行命令。默认使用支持工具调用和流式输出的 Chat Completions 模型。可用 `--demo` 离线走完同一条会话与工具执行链。

## 先试一次

在仓库根目录使用 JDK 17+ 和 Maven 执行以下命令。第一步安装本地 `suiyi-harness`，第二步运行示例测试并构建包含 Spring Context、Harness 和 Jackson 的独立 jar。

```sh
mvn install
mvn -f examples/coding-assistant/pom.xml verify
java -jar examples/coding-assistant/target/coding-assistant.jar --demo --root examples/coding-assistant -p "ls"
java -jar examples/coding-assistant/target/coding-assistant.jar --demo --root examples/coding-assistant -p "find *Test.java"
java -jar examples/coding-assistant/target/coding-assistant.jar --demo --root examples/coding-assistant -p "skill review"
```

应看到目录列表、匹配的测试文件和 `Skill activated`。标准输出只包含回答，提示、会话 ID 和工具进度写入标准错误。交互终端还会显示当前模型、调用次数及服务报告的 token 用量。没有报告的用量会省略或标为 `?`。`-p` 或输入重定向时隐藏写入、编辑和命令工具。省略 `--root` 时使用当前目录。

## 交互与恢复

在信任的本地项目中启动交互终端。也可以先在空目录试用写入。

```sh
java -jar examples/coding-assistant/target/coding-assistant.jar --demo --root examples/coding-assistant
```

离线模型依据下面的简短指令生成一次工具请求，再把真实工具结果作为回答流式输出。逐行输入，遇到写入、修改或执行命令的预览，检查内容并单独输入 `yes` 才会执行。回车或其他输入均拒绝本次操作。

| 输入 | 行为 |
| --- | --- |
| `ls` 或 `ls src` | 列出当前目录或指定子目录 |
| `read pom.xml` | 读取文件开头 |
| `grep Confirmation` | 递归搜索区分大小写的字面文本 |
| `find *Test.java` | 递归查找文件，支持文件名或相对路径通配符 `*`、`?`、`**/` |
| `skill review` | 执行 `load_skill` 激活当前项目的审查技能 |
| `write sample.txt \| hello` | 在已有目录创建新文件，已存在时拒绝 |
| `edit sample.txt \| hello \| hi` | 精确替换唯一匹配，确认后再次比对文件内容 |
| `shell echo hello` | 在项目根目录启动系统命令 |

离线指令中的分隔符两侧各有一个空格。其他自然语言输入默认列出根目录。接入真实模型后直接描述任务。

读文件和查询工具若返回 `[truncated, next offset=200]`，保持路径和查询不变，在离线指令末尾附上 `--offset 200`。例如 `grep public --offset 200` 跳过前 200 条匹配。`ls`、`grep`、`find` 按结果条数分页，每页最多 200 条。`read` 按 UTF-16 位置分页，使用它返回的实际偏移量。项目内容在翻页时发生变化可能影响查询顺序。遇到扫描上限时应缩小起始目录。

| 会话命令 | 行为 |
| --- | --- |
| `/help`、`/exit` | 查看帮助、退出 |
| `/new`、`/sessions`、`/resume ID` | 新建会话、列出已保存的会话、切换到指定会话 |
| `/history`、`/tree` | 查看当前分支的记录与工具状态，或按树形展示回答 ID 与分支。星号标记当前回答 |
| `/branch ID` | 从指定回答继续，保留其他分支。磁盘文件和已执行的命令不会回滚 |
| `/compact 摘要内容` | 用手写摘要和最近一次对话构造后续上下文，完整日志仍保留 |

也可以在下一次启动时传入 `--resume ID`。将命令中的 `ID` 换成启动时打印的会话 ID，保持项目根目录、端点和模型名一致。按 Ctrl+C 退出时会请求取消当前调用并尝试停止运行中的命令。

```sh
java -jar examples/coding-assistant/target/coding-assistant.jar --demo --root examples/coding-assistant --resume ID -p "read pom.xml"
```

## 使用模型服务

在启动进程前通过环境变量注入凭据，避免把密钥写入参数、源码或项目文件。去掉 `--demo` 并执行下列命令。

```sh
java -jar examples/coding-assistant/target/coding-assistant.jar --model gpt-4.1-mini --root examples/coding-assistant -p "检查确认写入后文件发生变化时如何处理，列出文件和方法。"
java -jar examples/coding-assistant/target/coding-assistant.jar --root examples/coding-assistant
```

- 默认端点为 `https://api.openai.com/v1/chat/completions`，读取 `OPENAI_API_KEY`。启动时 `--model` 优先于环境变量 `OPENAI_MODEL`，默认 `gpt-4.1-mini`。选择模型不会切换服务地址或凭据。
- 自定义服务使用 `CODING_ENDPOINT` 指定完整的 `/chat/completions` 地址。仅支持 HTTPS 或回环地址的 HTTP。自定义端点只读取 `CODING_API_KEY`，本地免鉴权服务可留空。仍用 `OPENAI_MODEL` 选择模型。
- 需要兼容流式 Chat Completions、工具调用和 `stream_options.include_usage`。测试用本机 HTTP 服务模拟 SSE，验证技能激活、读文件、回传结果和流式正文。

## 项目技能

启动时发现根目录下的 `.pi/skills/<id>/SKILL.md`。参见[随示例提供的审查技能](.pi/skills/review/SKILL.md)。文件头支持 `name`、单行 `description` 和可选的 `requires-tools: [read, grep]`。名称须与目录一致，使用小写字母开头，后接小写字母、数字或短横线。只扫描一级技能目录，最多检查 256 项、注册 32 个技能，描述最多 512 字符，正文最多 12,000 字符。

**项目技能和根目录指令一样受信任。** 请先审查仓库。应用在本地读取并校验技能，模型先看到符合当前工具权限的名称和描述。调用 `load_skill` 后，Harness 才把技能正文注入当前任务后续请求。技能不授予额外工具权限，写入和命令仍要单独确认。普通文件工具无法访问 `.pi`。

## 同一轮的多项操作

真实模型可在一次响应中提出多项独立操作。每轮最多 8 次工具调用，每个任务最多 24 轮、48 次调用。Harness 在调度前先审查整批请求。读操作自动放行，写文件、精确编辑和命令逐项预览并等待确认。拒绝一项不会取消其他已核准的操作。请把相互依赖的操作分到不同轮次，例如先读到文件，再修改其内容。

同一组读取、列目录和查找最多并行 4 项。文件修改和命令串行执行，工具结果按原请求顺序返回。加载技能需单独一轮。每次编辑保留审批时的文件内容，执行前再次核对。即使同一批中两个编辑都获批准，第一项写入导致第二项的文件内容变化时，第二项也会报告冲突。命令超时或退出码非零时，模型和终端均会看到失败状态。详见[批量调用验收测试](src/test/java/online/putl/example/coding/ToolBatchTest.java)。

## 数据与权限边界

- 启动时将项目根目录的 `AGENTS.md` 作为可信指令加载，最多取开头 12,000 个字符。文件工具要求相对路径和 `/`，拒绝父路径、隐藏路径、链接和部分敏感文件名。只处理不超过 256 KiB 的 UTF-8 文本。目录和搜索最多检查约 5,000 项，递归搜索跳过常见构建目录，内容搜索约限 32 MiB。返回文本约限 12,000 个字符。
- **命令拥有当前用户的系统权限。** Windows 运行 `cmd.exe`，其他系统运行 `/bin/sh`。项目根目录只是工作目录，命令可访问其他目录和网络。执行前请检查整条命令及其调用的脚本。命令关闭标准输入，仅传递路径和少量运行环境变量。合并输出最多保留 12,000 字节，超时 30 秒，取消和超时会尝试终止子进程。独立后台进程可能继续运行。
- 提示词、项目指令、工具结果、命令输出和历史内容可能发送到配置的模型服务。示例拦截当前 API 密钥和部分常见凭据格式，无法识别所有敏感信息。请自行隔离含密钥的文件和不可信仓库。路径校验与提交前复核也无法抵御恶意进程并发替换文件。
- 原始会话明文保存到 `~/.suiyi-harness/coding/<项目与端点及模型标识>/<会话 ID>.jsonl`，旁边的 `.lock` 文件用于协调写入。离线和在线历史分开。共享计算机上请保护好用户目录。恢复历史不会重新执行过去的工具调用。

## 代码入口

[Spring 配置](src/main/java/online/putl/example/coding/CodingAssistant.java) 通过 `@Bean` 和构造注入装配模型、工作区、确认策略与 Harness。[工具注册](src/main/java/online/putl/example/coding/CodingTools.java) 声明执行模式和 `ReviewSpec`，把待核准操作的预览交给框架。[终端策略](src/main/java/online/putl/example/coding/Confirmation.java) 实现 `Approval`，逐项返回允许或拒绝。[会话界面](src/main/java/online/putl/example/coding/Chat.java) 使用 `conversation(store)` 和 `prompt(...).onText(...).onEvent(...).result()`，持久化及模型循环由 Harness 完成。
