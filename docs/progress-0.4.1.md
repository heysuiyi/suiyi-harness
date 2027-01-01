# 0.4.1 正式版实现与验收

本次复核以 [0.4.0 正式版](release-0.4.0.md) 为基线。构建版本为 [0.4.1](release-0.4.1.md)。按[设计文档的 35 项验收标准](design-0.4.1.md#9-验收标准)分别检查核心、业务示例和兼容性。

## 实现范围

| 验收编号 | 可复核的入口 | 验证的行为 |
| --- | --- | --- |
| 01–04、23、34 | [身份测试](../src/test/java/online/putl/harness/agent/AgentDefinitionTest.java)、[资源测试](../src/test/java/online/putl/harness/agent/SkillTest.java)、[运行时测试](https://github.com/heysuiyi/suiyi-harness/blob/v0.4.1/src/test/java/online/putl/harness/HarnessRuntimeTest.java) | 注解和直接构造绑定同一类身份。手写计划和 Agent 声明互斥。旧入口继续使用原有角色、模型和执行循环 |
| 06–08、12–14、29、32 | [会话技能测试](../src/test/java/online/putl/harness/SessionSkillsTest.java)、[工作区模块测试](../src/test/java/online/putl/harness/WorkspaceModuleTest.java) | 会话初始化完成后核对工具依赖。整组校验初始选择。按安装顺序组装，任务退出时清空。同名快照文件保持为数据 |
| 09–12、31、33、35 | [加载工具测试](../src/test/java/online/putl/harness/SkillLoaderTest.java) | `load_skill` 需显式安装，依赖齐备才列入目录。普通工具额度、独占执行、重复调用、指令预算与外发限制均生效 |
| 15、25、28–30 | [技能装配测试](../src/test/java/online/putl/harness/WorkspaceSkillTest.java)、[共享模块示例测试](../examples/agents/src/test/java/online/putl/example/agents/SharedModulesTest.java) | 同一模块跨构建器复用，重复声明按规则报错。模型切换保持对话身份，审稿和写作的稿件、提案能力分别绑定 |
| 05、26–27 | [选区测试](../examples/agents/src/test/java/online/putl/example/agents/SelectionTest.java) | 选择本身零次调用，预览只发送选区，应用时核对位置、版本和编辑权。零工具模块拦截误加的写工具 |
| 16–22 | [提案测试](../examples/agents/src/test/java/online/putl/example/agents/ProposalTest.java)、[审批输入与验收](../examples/agents/src/test/java/online/putl/example/agents/ApprovalAgentTest.java)、[代审测试](../examples/agents/src/test/java/online/putl/example/agents/AssistedTest.java) | 三种审批方式、结构化意见、委托范围、取消和撤权、并发审核、迟到结果及重复确认的原版本回执 |
| 24 | [构建与兼容性](#构建与兼容性) | 旧二进制、重编译示例和核心依赖 |

**验证边界。** [普通 Java 示例](../examples/agents/README.md) 用确定性模型与内存提案服务验证应用调用顺序。对话和选区通过方法调用模拟，发布、删除等操作没有注册工具。示例不包含浏览器界面、实际网关或跨进程事务。Spring 和 Chat Book 迁移仍属于[应用接入设计](design-0.4.1.md#82-用-chat-book-验证迁移)。

## 构建与兼容性

开发环境使用 Maven 3.9.11 和 JDK 21，编译目标为 Java 17。在仓库根目录执行以下命令即可复测。

```powershell
mvn install
mvn -f examples/agents/pom.xml verify
mvn -f examples/workspace/pom.xml verify
mvn -f examples/inspection/pom.xml verify
jdeps --print-module-deps target/suiyi-harness-0.4.1.jar
```

- 从 Git 导出的独立源码目录中，核心 269 项有 268 项通过。与基线相同，Windows 账户没有创建符号链接的权限，`ProjectEnvironmentTest.rejectsSymbolicLinksForBothDirectoriesAndRules` 跳过。Agent 示例 18 项和文档工作区 10 项全部通过。
- 运行 [WritingExample](../examples/agents/src/main/java/online/putl/example/agents/WritingExample.java)、并发编辑和三个 Inspection 入口。并发编辑得到一次成功与一次冲突。Inspection 工程没有单元测试。
- 对照 0.4.0 与 0.4.1 的 JAR，公开或受保护的类型、成员及记录结构从 957 项增加到 986 项，旧版 957 项全部保留。`javap` 显示主版本 61，`jdeps` 只列出 `java.base`。
- 编程、写作、审批、提案、流式示例，以及 `Inspection`、`SharedWorkspace`、`ConfirmedUpdate` 共 8 个入口，分别以旧字节码搭配旧 JAR、旧字节码搭配新 JAR、重新编译搭配新 JAR 运行，三组输出一致。
