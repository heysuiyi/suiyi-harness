# suiyi-harness 0.4.2

2027-01-01 · Java 17+ · [上一版 0.4.1](release-0.4.1.md)

在仓库根目录运行 `mvn install`，然后在业务项目中引用 `online.putl:suiyi-harness:0.4.2`。核心运行时只依赖 `java.base`。完整依赖声明见[接入指南](../README.md#用于其他项目)。

## 按任务选择审批模式

```java
var edit = Tool.bound(editSpec, Edit.class, Edit::valid, access::canEdit, articles::edit);
var writer = Harness.builder().model(model).workspace(workspace)
        .standardApprovals()
        .tool(edit, ExecutionMode.SERIAL, ReviewSpec.of(RiskLevel.NORMAL)
                .allowInputHandoff().material(Edit::reviewMaterial))
        .build();

try (var session = writer.open(input)) {
    return session.newRun(task).approvalMode(verifiedModeId).run();
}
```

应用核验用户选择，并在工作区中绑定当前用户的通信渠道。省略选择时，内置默认模式 `manual` 对普通与高风险操作请求确认。用户选择 `full-access` 后，允许范围内的工具跳过审核和待办，实际执行仍须满足权限与版本条件。开发者可通过 `approvalMode` 注册[独立审核助手](../examples/agents/README.md#同一批改稿三种审批模式)。

每个 `newRun(task)` 对象只能启动一次。现有 `session.run(task)` 每次都是新任务。一次任务内，模型可根据工具反馈修正条件并重新调用，业务服务负责核验写入结果和幂等性。

## 从 0.4.1 升级

**工具工厂有不兼容变更，请迁移后重新编译所有调用方。** 直接替换旧 JAR 可能导致链接错误。

| 原用法 | 0.4.2 用法 |
| --- | --- |
| `new Tool(spec, authorize, handler)` | `Tool.of(spec, authorize, handler)` |
| `new Tool(spec, authorize, handler, mode)` | `Tool.of(spec, authorize, handler).withMode(mode)` |
| `Tool.responding(spec, authorize, responder)` | `Tool.of(spec, authorize, responder)` |
| `Tool.bound(spec, Edit.class, valid, authorize, handler)` | 保留原工厂，返回 `Tool<Edit>`。调用时仍需 `withInput(edit)` |
| `Tool`、`List<Tool>` | 局部变量优先使用 `var`，普通工具为 `Tool<Void>`，混合工具集合用 `List<Tool<?>>` |

`Tool` 现在是私有构造的不可变类，保留四个访问器和按字段比较的行为。依赖 record 反射的代码需要调整。若业务方法同时有单参数和双参数重载，用 `i -> service.run(i)` 或 `(i, p) -> service.run(i, p)` 明确指定执行方法。

## 接入审批时核对

- 未启用审批目录的入口沿用原执行流程。启用后为每个工具登记风险，移除同一动作原有的交互式确认，保留业务权限检查。
- `material` 只生成送审内容。`allowInputHandoff()` 单独授权受信宿主取得待确认的原命令。试用过开发版 `ReviewSpec.bound` 的项目可按上例迁移，命令类型只在 `Tool.bound` 声明一次。
- 批内任一项等待确认时，整批尚未执行。宿主通过 `Communication.deferTools` 保存待办，收到 `NEEDS_INPUT` 并核对引用后展示清单。确认时按原命令复核用户、目标和版本。

参见[设计文档](design-0.4.2.md)、[模型执行协议](loop.md#执行前审批)和[验证记录](progress-0.4.2.md)。
