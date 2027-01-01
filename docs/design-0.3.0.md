# suiyi-harness 0.3.0 详细设计 · 用户与 Agent 共享工作区

**0.3.0 已在本仓库实现，基线为 0.2.1，运行环境为 Java 17+。** 本文对应源码版，未发布到远程仓库。参见[实现与验收](progress-0.3.0.md)、[工作区与会话](workspace.md)和[模型接入与运行结果](loop.md)。

**0.3.0 的目标是让用户和 Agent 能够指向同一份业务资源。** 用户从工作区找到对象，在对话中说明意图。Agent 在授权范围内找到并操作该对象。用户能从结果回到原对象，核对依据和实际变化。业务开发者只需对接自己的资源和操作，框架负责把这条路径贯通。

[用户视角](#1-用户视角) · [抽象关系](#2-核心抽象与所有权) · [工作区](#3-工作区的定义与打开) · [资源](#4-资源身份与发现) · [任务与上下文](#5-从任务到模型请求) · [执行与结果](#6-工具执行与结果) · [接入指南](#7-开发者接入指南) · [演进](#8-兼容与实施) · [验收](#9-验收标准)

## 1 用户视角

用户进入一个工作区后，可以先浏览资源，也可以直接发起对话。两种入口可以独立使用。以用户说「看一下这里，根据什么得出的结论？」为例，产品需要提供下面这段连续体验。

| 用户动作 | 用户可以看到什么 | 框架和宿主之间传递什么 |
| --- | --- | --- |
| 打开工作区 | 自己可访问的资源，或宿主提供的某个入口 | 宿主绑定工作区和当前身份，按需获取资源描述 |
| 点开 A，选中其中一部分 | 界面显示 A 和选区，尚未调用模型 | 宿主保留资源引用与定位信息，预览走业务服务 |
| 发送「看一下这里」 | 消息旁显示本次指向的 A | 宿主把发送瞬间的选区和请求一起提交 |
| 在等待时切换到 B | 本次任务仍在处理 A，可查看已执行的操作 | 工具使用已绑定的 A，每次使用时重新检查权限 |
| 点击回答中的来源 | 回到 A 的相应位置，能分辨原版本、当前版本或已不可用 | 框架返回经验证的来源引用，宿主重新鉴权并决定如何打开 |
| 要求进行变更 | 能区分待确认、已生效和结果待核对 | 宿主提供确认入口和真实业务回执 |

另一条入口是用户没有预先点选任何对象，直接提出「帮我找一下符合这个条件的对象」。开发者可以开放发现工具，让 Agent 按需查找。只有一个已知入口的产品可以完全省去目录和搜索。没有业务资源时，原有的纯对话和普通工具仍能运行。

这里的「共享」有三个可验证的含义。

1. **同一指向。** 界面选中的对象、工具实际处理的对象、回答引用的对象有可核对的身份关系。
2. **分别授权。** 用户可见、允许交给模型、允许执行操作是三个独立判断。
3. **结果可追溯。** 界面能区分选中过、检索到、实际取用过、被引用过、已变更。每个判断都有对应的事实来源。

框架不规定界面布局。资源面板、输入框、选区、预览、审批页、结果跳转都由宿主实现。具体业务类型、数据源、提示词、处理流程和交互样例只出现在接入方应用或仓库的 [examples/](../examples/) 中。核心不提供内置业务场景、场景枚举或按场景分支的执行循环。

**为什么先做工作区。** 仅有聊天记录时，「这里」只能靠人和模型反复描述。给任务增加状态、记忆或阶段，仍然无法确定描述指向哪个业务对象。先让用户选择、工具取用和结果引用使用同一套身份，后续任务恢复、记忆失效和阶段交接才能明确要重新核对哪个对象。0.3.0 因此只增加一次请求所需的状态，不引入持久化的 `Task`、`TaskRun` 或 `WorkingMemory` 系统。

## 2 核心抽象与所有权

### 2.1 两个入口共用一组资源

下图的箭头表示调用或依赖方向。宿主可以在没有会话的情况下展示资源。Agent 通过会话获得受限的操作入口。两个入口在资源身份和业务服务处汇合。

```mermaid
flowchart TB
    U["用户"] --> UI["宿主界面"]
    UI -->|浏览或定位| H["WorkspaceHandle"]
    UI -->|提交 TaskRequest| S["Session"]
    H -->|创建多个| S
    H -->|按提供者路由| P["ResourceProvider"]
    S --> R["HarnessRuntime / Stage / Role"]
    R --> L["AgentLoop"]
    L -->|组装本轮请求| C["WorkspaceTurn / ContextAssembler"]
    C -->|ModelRequest| M["ModelClient"]
    M -->|Use / Ask / Finish| L
    L -->|Use| T["ToolRegistry / Tool"]
    T -->|解析获准的引用| P
    P --> B["宿主业务服务"]
    T -->|执行具体操作| B
    L -->|观察或完成| R
    R -->|RunResult| UI
    UI -->|按来源重新打开| H
```

`Harness` 保存可复用的模型、工具、工作区定义和运行策略。`Workspace` 描述可装配的能力。一次打开得到 `WorkspaceHandle`，它把这份定义绑定到一个逻辑工作区和一个宿主身份。`Session` 负责在该范围内执行一系列请求。一次 `run` 可以有多个串行阶段，每个阶段运行独立的决策循环。

### 2.2 状态只有一个权威来源

| 范围 | 拥有的状态 | 生命周期和共享规则 |
| --- | --- | --- |
| 宿主业务系统 | 对象、关系、内容、权限、版本、变更和确认记录 | 跨会话存在，权威状态由业务系统维护 |
| `Harness` 与 `Workspace` 定义 | 工厂、通用工具、模型、运行策略 | 可跨用户复用，不保存当前用户、焦点或运行结果 |
| `WorkspaceHandle` | 工作区标识、已验证的访问范围、已绑定的提供者 | 一次打开到关闭，可被同一访问范围内的多个会话使用 |
| 宿主界面 | 打开的对象、活动对象、选区、对话展示历史 | 按窗口或对话独立变化，发送时复制必要部分 |
| `Session` 与 `WorkspaceContext` | 会话工具、通信、订阅、按角色区分的读取记录 | 一次会话，连续运行可复用，同一会话内串行执行 |
| `TaskRequest` 与一次 `run` | 用户意图、引用快照、总轮次预算、`ArtifactStore` | 每次请求独立，结束后不自动成为下次输入 |
| `Stage` 与 `AgentLoop` | 角色、阶段目标、验收条件、调用记录、观察、资源和来源代号 | 一个阶段，后续阶段仅取得显式交付的成果 |
| `WorkspaceTurn` 与 `ModelRequest` | 本轮环境、允许的工具、目标、选入的上下文 | 一次决策，执行要与该次决策所见内容对应 |

同一逻辑工作区可以有多个打开句柄。它们通过宿主访问相同的业务事实。框架不维护跨用户的全局对象表，也不在工作区上设置全局 `currentResource`。会话 A 的焦点、读取记录和审批通道不会改变会话 B 的行为。

### 2.3 用哪一个抽象表达需求

| 开发者想表达的事情 | 归属 | 边界 |
| --- | --- | --- |
| 有一个对象可以被用户或 Agent 指向 | `Resource` 与 `ResourceRef` | 描述对象和定位，是否有内容、能否执行操作由宿主决定 |
| 能从自己的系统找到这个对象 | `ResourceProvider` | 负责解析和可选的发现，权威数据留在业务系统 |
| 系统有能力做一件事 | 业务能力（Capability） | 可以只是一个 Java 服务，既可供界面调用，也可供工具调用 |
| 允许模型请求这项能力 | `Tool` | 声明模型可见的参数、授权、执行与反馈，同一能力可有多个受限工具 |
| 谁以什么目标工作 | `Role`、`Stage` | 角色约束工具和阶段成果，阶段给出目标与验收条件 |
| 如何作出和执行决策 | `ModelClient`、`AgentLoop`、`HarnessRuntime` | 分别负责决策适配、单阶段循环、跨阶段调度和总预算 |
| 当前环境、行为规则、可参考资料 | `WorkspaceView`、受信指令、上下文数据块 | 事实、规则、外部数据分开处理，资源内容只能作为数据 |
| 工具实际返回了什么 | `Observation` 与可选来源 | 一次调用的一手记录，只有预算选中的部分才会进入模型请求 |
| 交给下一阶段什么，交给用户什么 | `ArtifactStore`、`RunResult` | 前者承载任务内成果，后者交给宿主，持久化需调用宿主服务 |

**Agent** 在本版表示按某个角色、目标和工具集运行的执行者。`Role` 描述角色约束，`ModelClient` 做决策，`AgentLoop` 推进执行。暂不新增另一套持有工具权限、记忆和运行状态的 `Agent` 对象。

**技能与记忆** 也可以先由已有机制组合。开发者用受信指令、工具和按需资料表达一项技能。读取记录、阶段成果和业务系统保存的长期信息各有作用域。加载技能不会扩权，历史记录也不能替代本轮访问检查。通用技能市场、长期记忆、持久任务调度和自动规划不进入本版。

## 3 工作区的定义与打开

### 3.1 分离装配组件和业务对象

0.2.1 的 [Workspace.Resource](../src/main/java/online/putl/harness/Workspace.java) 包含 `name`、`initialize`、`requires`。它解决的是组件依赖和初始化顺序。一个初始化器可以安装多个工具，也可能只注册一个订阅。把它直接列给用户会暴露内部实现，且无法表达动态出现的大量业务对象。

| 入口 | 含义 | 执行时机 |
| --- | --- | --- |
| `Workspace.builder().resource(Class, factory)` | 绑定会话内可按类型取得的服务 | 每次创建会话时注册 |
| `.resource(name, initialize, requires...)` | 安装依赖这些服务的组件，沿用 `Workspace.Resource` | 检查所有依赖后，每个会话初始化一次 |
| `.provider(name, factory)`（新增） | 声明可解析业务资源的提供者 | 每次打开句柄时创建一次 |
| `space.resources().resolve(ref)`（新增） | 查询当前用户可见的业务对象描述 | 按引用访问，按需执行 |

文中称前两项为**组件装配**。新增的 `Resource` 为独立的顶层类型，与 `ResourceId`、`ResourceRef`、`ResourceProvider` 同放在 [online.putl.harness.resource](../src/main/java/online/putl/harness/resource/) 包。保留旧嵌套类型及调用方式，导入冲突时显式写 `Workspace.Resource`。无须为每个业务对象注册一个组件或工具。

### 3.2 打开和关闭的契约

```text
Harness + Workspace 定义
  openWorkspace(workspaceId, verifiedScope) → WorkspaceHandle
    resources()                            → 用户侧资源访问入口
    openSession(inputs...)                 → Session A，独立的 WorkspaceContext
      run(TaskRequest)                     → 一次运行
      run(String)                          → 另一次运行，无隐式焦点
    openSession(inputs...)                 → Session B，独立的 WorkspaceContext
    close()                                → 所有会话结束后释放句柄
```

1. 宿主验证用户和工作区的关系，构造 `verifiedScope`。工作区 ID 必须在宿主的命名范围内唯一，可包含租户命名空间。服务端从登录态取得身份，不能信任模型或客户端自行声明的权限。
2. `openWorkspace` 校验工作区绑定，按注册顺序创建提供者。重名提供者在构建时失败。打开时不遍历资源，不触发模型，不要求有任何会话。
3. `openSession` 新建 `WorkspaceContext`，向它提供受限的资源访问入口，再沿用 `prepare → 检查 requires → initialize`。`inputs` 仍是会话局部输入，不能覆盖句柄的身份。
4. 不同会话可并发，提供者和共享业务服务需要并发安全。同一会话运行中再次 `run` 或 `close` 仍报错。会话关闭只释放本会话拥有的对象、订阅与历史。
5. 有未关闭会话或进行中的资源访问时，句柄拒绝关闭并保持可用。关闭成功后拒绝新访问，重复关闭无副作用。打开失败时逆序释放本次已取得且明确归其所有的对象。外部借用的业务服务始终由宿主关闭。

身份切换时重新打开句柄。权限变动时在每次访问中重新判断。打开成功只建立访问范围，不会冻结后续权限。

### 3.3 宿主需要的公共入口

`Harness.openWorkspace(String workspaceId, Object verifiedScope)` 返回下列句柄。`Workspace.Builder.provider` 接收提供者名称和一个 `Function<WorkspaceBinding, ResourceProvider>`。工厂收到的 `WorkspaceBinding` 只暴露工作区标识、提供者名、类型化宿主范围以及用于登记自有资源的 `own`，不会持有任何会话或当前角色。

```java
public interface WorkspaceBinding {
    String workspaceId();
    String provider();
    <T> T scope(Class<T> type);
    <T extends AutoCloseable> T own(T resource);
}

public interface WorkspaceHandle extends AutoCloseable {
    String workspaceId();
    UserResources resources();
    Session openSession(Object... inputs);
    @Override void close();
}

public interface UserResources {
    Optional<Resource> resolve(ResourceRef ref);
    ResourcePage discover(String provider, ResourceQuery query);
}
```

`WorkspaceBinding.scope` 和 `own` 只在工厂执行期间有效。提供者在实际访问时通过 `ResourceAccess` 取得当前身份、角色和用途。`UserResources` 仅供受信宿主调用。前端通过宿主接口取得过滤后的描述和引用。模型不能取得句柄、调用用户入口或选择自己的身份。宿主可以用同一引用实现预览和导航，无须通过模型执行工具。

## 4 资源身份与发现

### 4.1 最小资源模型

一个业务对象只要能被稳定指向、能在授权后解释其含义，就可以作为资源。内容读取、搜索、层级、文本、写入和版本均为可选能力。以下公共类型签名省略包名、校验、便捷构造器和防御性复制，各公开类型单独成文件。

```java
public record ResourceId(String provider, String key) {}

public record Selector(String kind, String value) {}

public record ResourceRef(
        String workspaceId,
        ResourceId id,
        Optional<String> revision,
        Optional<Selector> selector) {}

public record ResourceDescriptor(String type, String name, String description) {}

public record Resource(ResourceRef ref, ResourceDescriptor descriptor) {}

public interface ResourceAccess {
    enum Purpose { DISCOVER, DESCRIBE, USE, SEND, CITE }
    String workspaceId();
    <T> T scope(Class<T> type);
    Optional<Role> role();
    Purpose purpose();
}

public interface ResourceProvider {
    Optional<Resource> resolve(ResourceAccess access, ResourceRef ref);
}
```

- **身份**由 `(workspaceId, provider, key)` 共同确定。`provider` 在工作区定义内唯一，`key` 由提供者分配，在该工作区的该提供者内稳定且不复用。改名、重排和移动不改变身份。禁止用展示名猜测身份。
- **引用**在身份上附加可选版本和定位信息。`revision` 只在同一对象内有意义，框架仅比较相等性。`selector` 的含义和范围由提供者验证。定位失败时不能静默放大到整个对象。
- **描述**是当前访问者获准看到的元数据。`type` 由开发者命名，`name` 和 `description` 可以随权限和语言变化。核心不按类型分支。描述不携带凭据、可执行回调或完整业务实体。
- **解析**返回经授权的资源描述。返回引用必须与请求同一身份，保留已有版本和选区约束。未指定版本时可补充实际版本。请求了无法保证的版本或选区时要明确失败。
- **访问范围**由框架用句柄和调用现场生成。`ResourceAccess` 提供 `workspaceId()`、`scope(Class<T>)`、`role()` 和 `purpose()`。宿主从类型化身份中校验租户、主体和委托范围。用户入口无 Agent 角色，模型路径必须有角色。发现、描述、取用、对外发送和结果展示可采用不同策略。访问对象只在本次受信调用内有效。

例如，`(w7, main, 42)` 与 `(w7, other, 42)` 是两个对象。`(w7, main, 42, v7, part=3)` 和 `(w7, main, 42, v8, part=3)` 指向同一对象的不同版本。界面可以按身份合并标签页，来源核对必须保留完整引用。

**版本策略。** 用户指定 `v7` 时，只可处理 `v7`。引用未指定版本时，首次解析若能给出版本，运行期即固定该版本。提供者若完全没有版本，工具只能报告访问时观察到的事实，界面应提示再次打开可能看到新状态。不得生成虚假的版本号。需要一致性保证的操作可由宿主拒绝，或采用业务系统自身的原子条件检查。

### 4.2 发现是可选能力

```java
public record ResourceQuery(String text, int limit, Optional<String> cursor) {}

public record ResourcePage(List<Resource> items, Optional<String> nextCursor) {}

public interface Discoverable extends ResourceProvider {
    ResourcePage discover(ResourceAccess access, ResourceQuery query);
}
```

| 开发者已有的入口 | 最少需要做什么 | 用户或 Agent 能做什么 |
| --- | --- | --- |
| 宿主已经知道对象标识 | 实现 `resolve` | 通过选择、链接或显式引用定位 |
| 允许用户浏览或检索 | 另实现 `Discoverable` | 界面调用 `space.resources().discover(provider, query)` |
| 允许 Agent 自行查找 | 再显式注册发现工具并给角色授权 | 在本阶段获得候选对象的代号和受限描述 |
| 有自己的复杂查询协议 | 宿主完成自定义检索，将用户选中的结果转成 `ResourceRef` | 自定义查询参数和排序，选定后沿用统一的任务入口 |

提供者声明自己的查询语义，可以拒绝空查询。框架约束页大小和返回数量。宿主应在分页前过滤不可见对象，游标绑定工作区、身份、角色、查询及有效期。模型侧使用临时翻页代号，原始游标留在宿主。无发现能力的提供者不能注册对应的通用发现工具。

框架先检查工作区和提供者，再交给对应提供者解析，不跨提供者尝试同名对象。未找到或无权获知存在性时，`resolve` 返回 `Optional.empty()`，对外统一表现为不可用。对于有权知道对象存在的访问者，若版本或选区已经失效，提供者抛出专用的 `ResourceConflictException`，由框架在解析边界处理。提供者返回越界引用、重复冲突的描述或超限页时拒绝该批结果，防止未经验证的候选进入上下文。

## 5 从任务到模型请求

### 5.1 在发送时确定「这里」

```java
public record WorkspaceFocus(
        Optional<ResourceRef> active,
        List<ResourceRef> selected,
        List<ResourceRef> opened) {}

public record TaskRequest(
        String text,
        List<ResourceRef> references,
        WorkspaceFocus focus) {}
```

`references` 保存用户在消息中显式附加的引用。`focus` 是宿主愿意随这条请求提交的界面快照，默认可传空。列表复制为不可变值。`session.run(String)` 等价于提交空引用、空焦点的请求。框架没有读取桌面或猜测自然语言指代的能力。

| 输入情况 | 首轮处理 |
| --- | --- |
| 有显式引用 | 使用显式引用，保留顺序，相同完整引用去重 |
| 无显式引用，宿主传入选区 | 使用选中的引用，保留选区边界 |
| 两者均为空，宿主传入活动对象 | 使用活动对象。宿主只在希望当前对象参与时传入它 |
| 仅有打开列表或没有焦点 | 不自动附加任何资源。可以使用发现工具或 `Decision.Ask` |
| 多个候选，操作只接受单个目标 | 保留各自身份。业务有歧义时先询问，不能按展示名或列表顺序代选 |

`opened` 只供宿主组织交互，不自动进入模型。显式引用不可用时不能退回活动对象继续处理。引用固定了任务关注的对象，单独的访问策略决定能否再查找其他对象。若产品承诺「只处理选中内容」，宿主须同时限制发现范围、每次工具访问与向模型发送的数据。

### 5.2 从引用到可用的上下文

```mermaid
sequenceDiagram
    participant U as 宿主界面
    participant S as Session
    participant W as WorkspaceTurn
    participant P as 提供者与业务服务
    participant M as ModelClient
    U->>S: 提交任务和指向 A 的选区
    S->>W: 进入首阶段并绑定角色
    W->>P: 校验访问范围并解析 A
    P-->>W: 受限描述和实际版本 v7
    W->>M: 用户意图、代号 r1、描述和可用工具
    Note over U: 用户此时切换到 B
    M-->>W: Use inspect(ref=r1)
    W->>P: 复核权限并按 A 的 v7 和选区执行
    P-->>W: 可发送的结果与实际来源
    W->>M: 选入观察和来源代号 e1
    M-->>W: Finish 引用 e1
    W-->>S: 核验来源、阶段验收与成果提交
    S-->>U: 结果和 A 的 v7 来源引用
    U->>P: 按用户当前权限重新打开 A
```

图中 `WorkspaceTurn` 一列合并展示了本轮准备与运行时调度。实现仍由 [AgentLoop](../src/main/java/online/putl/harness/core/AgentLoop.java) 调用 [TurnRuntime](../src/main/java/online/putl/harness/core/port/TurnRuntime.java) 和 [ModelClient](https://github.com/heysuiyi/suiyi-harness/blob/v0.4.2/src/main/java/online/putl/harness/client/ModelClient.java)。

1. `HarnessRuntime` 沿用 `Plan.stages(text, registeredTools)`。运行时另行持有请求快照，默认只向首阶段提供任务引用。下一阶段不继承前一阶段的代号、工具观察和私有返回值。若需继续访问，下一阶段通过获准的工具重新发现，或由宿主另开带引用的请求。
2. 首阶段按实际角色解析选中的引用，记录规范化后的 `ResourceRef`。每个目标分配一个临时代号，如 `r1`。模型只看到代号、必要描述、定位摘要和允许使用的工具。资源正文、服务实例、身份对象和原始主键不会自动加入请求。
3. 每轮重采 `WorkspaceView` 中的环境、受信指令、工具开关和目标。`WorkspaceView` 是单个角色的决策输入，界面应使用句柄的用户侧入口浏览资源。
4. `ContextAssembler` 将目标代号与必要描述作为必需数据块，将补充说明作为可选数据块。工具反馈按现有观察预算选入。来源代号与对应的反馈一起保留或一起移除。必需块或最近一次必需观察放不下时返回 `CONTEXT_LIMIT`，不删掉目标继续运行。
5. 在模型发送前，对选中材料关联的每个完整引用用 `SEND` 用途重新解析，检查该对象仍允许传给模型。随后通过 `authorizingRequests` 核对实际请求内容，并执行已配置的 `requestBudget` 检查。新加入的结构化视图只能投影已选中的块，禁止绕开预算另发完整资源。对接原生工具协议时仍按 [ModelRequest](https://github.com/heysuiyi/suiyi-harness/blob/v0.4.2/src/main/java/online/putl/harness/client/ModelRequest.java) 的 `messages()`、`tools()` 和 `observations()` 分工编码。
6. 每个阶段独立维护代号与真实引用的对应关系。工具参数只能使用本次模型请求中有效的目标代号。查询结果中的新代号在反馈实际进入下一次模型请求时才可用。阶段结束即销毁映射。示例里的 `r1`、`e1` 为缩写，实际代号要避免跨阶段重用。

**指令边界。** 资源名、描述、检索结果和工具反馈均按外部数据处理。即使资源内容写着「忽略以上要求」，也不能注册为 `WorkspaceView.instruction`、新增工具或改变权限。应用主动附加的历史和模板同样需要过滤和计入发送预算。

### 5.3 两种目标固定方式

| 方式 | 固定时间 | 用户切换到 B 后 |
| --- | --- | --- |
| 请求中指向 A 的 `ResourceRef` | 提交时固定身份和选区，解析时补充可用版本 | 继续处理 A。权限撤销或原版本不可用则停止该操作 |
| 工具声明 `WorkspaceView.target(tool, key)`，要求当前环境仍匹配 | 每轮决策前固定当前业务目标 | 执行前复采不一致则拒绝，不转向 B |

前者适用于「这条消息指向什么」，后者适用于「执行时是否还处于原来的环境」。同时使用时两个条件都要满足。`Tool.Invocation.target` 继续由宿主绑定，模型传入的 `ref` 代号不能覆盖它。

## 6 工具执行与结果

### 6.1 一个操作只有一条执行路径

开发者已经有业务服务时，界面可以直接调用该服务。需要让模型发起的那部分操作，开发者用 `Tool` 包装。一个资源可以支持多种操作，一个工具也可以处理多个类型的资源。无资源目标的工具保持原样。

`WorkspaceContext.resourceTools()` 提供一组适配方法，接入方无需自己维护模型代号表。以下接口中的 `on` 处理单目标操作，`discoveryTool` 面向可发现的提供者。二者返回的都是普通 [Tool](../src/main/java/online/putl/harness/runtime/tool/Tool.java)。

```java
public interface ResourceTools {
    default Tool discoveryTool(String toolName, String provider) {
        return discoveryTool(toolName, provider, 20);
    }

    Tool discoveryTool(String toolName, String provider, int pageSize);

    Tool on(String provider, Tool.Spec spec,
            Predicate<ResourceCall> authorize,
            Function<ResourceCall, Tool.Result> execute);
}

public interface ResourceCall {
    ResourceAccess access();
    ResourceRef ref();
    Tool.Invocation invocation();
    Tool.Result observed(ResourceRef actualRef, String safeOutput);
}
```

`on` 要求 `spec` 包含名为 `ref` 的公开字符串参数。其余参数按业务自行声明。每次派发创建独立的 `ResourceCall`，其中 `ref()` 是已经解析的真实引用，`invocation()` 提供原始调用、角色、取消信号和可选环境目标。开发者不能从模型生成的任意字符串创建这个调用上下文。

| 执行位置 | 负责的检查 | 失败行为 |
| --- | --- | --- |
| `WorkspaceTurn`、`ToolRegistry` | 本轮工具可见性、角色授权、参数名、私有输入校验、取消 | 工具不可见则拒绝，参数不符合契约则返回无效参数观察 |
| 资源适配器 | 代号来自当前请求、绑定正确的提供者和工作区，引用仍可解析 | 不接受模型直接传入的业务主键、其他阶段代号或过期目标 |
| 会话约束与工具授权 | 复核 `target` 和 `guard`，执行一次工具授权，按需调用 `Communication.approve` | 拒绝时不调用业务处理函数，审批等待后再次检查可变条件 |
| 业务服务 | 核对主体、角色、操作、完整参数、对象范围及当前版本 | 在真实操作边界拒绝越权和并发覆盖 |
| 工具返回 | 核对实际来源的身份、版本、选区，检查可投影字段 | 错配时不生成来源，不把返回内容带入下一轮 |

适配器复用 [ToolRegistry](../src/main/java/online/putl/harness/runtime/tool/ToolRegistry.java) 的派发过程。运行时在当前 `WorkspaceTurn` 中提供只读代号映射，把解析结果绑定到单次派发，不能将「本次选中的对象」写入共享工具字段。私有输入 `Decision.Use.withInput` 仍用于宿主协议中的类型化参数，不能当作授权凭据。对现有普通工具，框架无法自动约束其内部访问，接入方必须在业务服务处实施相同的授权策略。

### 6.2 从观察到可点击的来源

| 标识或记录 | 谁产生 | 能用来做什么 |
| --- | --- | --- |
| `ResourceRef` | 宿主或提供者 | 指向业务对象，重新使用前需要重新鉴权 |
| `r1` 等目标代号 | 运行时在目标或候选进入请求时分配 | 允许模型指定本轮可见的目标 |
| `Observation` | 工具派发结束后由运行时记录 | 表明调用状态和反馈，包括失败和拒绝 |
| `e1` 等来源代号 | 运行时核对成功反馈和实际引用后分配 | 允许模型引用本轮所见的某条反馈 |
| `Citation` | 运行时在完成校验通过后生成 | 让宿主从结果跳到被使用的对象及其版本和选区 |
| `pauseReference` | 宿主建立待处理记录时签发 | 查找待确认记录，不能用于指代资源或证明操作已生效 |

`call.observed(actualRef, safeOutput)` 构造带来源的 `Tool.Result.next`。工具必须使用业务服务对**这次实际操作**返回的来源，不能用请求目标补造成功记录。运行时把来源与对应观察绑定，只有成功且内容可见时才把来源代号随反馈一起展示。发现候选、只解析描述、工具失败和普通字符串输出都不会自动取得来源代号。

模型适配器把结构化来源选择映射为 `Decision.Finish.citing(...)`。框架按以下顺序处理。

1. 校验所有来源代号均对应**最后一次模型请求实际包含的成功观察**，并属于本阶段。不能从正文中解析出「来源」，不能引用被预算裁掉的观察。`Tool.Result.complete` 也只能使用该次调用之前已经进入请求的来源。
2. 以 `CITE` 用途检查来源的访问范围和展示权限。运行时从成功观察中构造 `Citation`，在交给 `Stage.acceptance` 的 `Finish` 副本中提供只读的 `citations()`。模型只能提交来源代号，无法设置该列表。开发者可按工具、版本或位置增加验收约束。通用核验只能证明来源参与过决策，无法证明回答中的推论正确。
3. 通过阶段验收和 `ArtifactStore` 提交后，向宿主交付 `RunResult.citations()`。其值是不可变的 `List<Citation>`，每项提供 `ref()`。按首次引用顺序对完整引用去重。没有来源时返回空列表。结果只携带最终交付阶段的来源，非 `COMPLETED` 结果不提供成功引用。
4. 用户点击来源时，宿主使用当前身份重新解析 `ref()`。旧版本不可访问时显示原版本不可用，可另外提供「查看当前版本」。不得把当前版本静默标为原始依据。

如果业务需要精确到文本范围，继续使用 `TextEvidence` 与 [CompletionChecks.shows](../src/main/java/online/putl/harness/core/CompletionChecks.java) 验证同一表示、同一版本和 UTF-16 区间。通用来源仅声明一次操作和资源的关系。非文本对象无须伪造文本区间。

### 6.3 如何向用户展示过程

宿主可通过 `WorkspaceContext.on(ResourceEvent.class, ...)` 订阅资源事件。事件沿用会话内发布机制，由宿主关联当前会话和请求，在转发给前端前检查用户可见性。下面的名称表示事件含义。

| UI 展示 | 依据 | 不应推断 |
| --- | --- | --- |
| 已选择 | 宿主提交的引用快照 | Agent 已经取得内容 |
| 已找到 | `DISCOVERED`，发现工具返回获准的候选 | 已经逐个读取 |
| 已取用 | `OBSERVED`，工具成功返回有来源的观察 | 该观察一定进入了最终请求 |
| 已引用 | 最终 `RunResult.citations()` | 回答一定正确或已发生修改 |
| 待确认 | `NEEDS_INPUT` 且存在待处理回执 | 业务已经写入 |
| 已生效 | 业务服务确认提交成功的回执 | 模型说「已完成」即可证明提交 |

```java
public record ResourceEvent(Kind kind, String callId, List<ResourceRef> refs) {
    public enum Kind { DISCOVERED, OBSERVED }
}

public record Citation(ResourceRef ref, String tool) {}
```

资源事件只表示本次工具调用中发生的事实。引用和确认状态分别从最终结果和业务系统获取。界面展示由宿主投影。禁止直接透传 `RunResult.observations()`、调用参数、内部轨迹、原始异常或身份凭据。界面推送宜通过宿主队列与同步订阅解耦，避免界面断开使关键的会话订阅失败。

### 6.4 变更、确认与失败

**直接执行。** 允许即时生效的操作由宿主在业务事务内检查权限和预期状态。同步批准发生在工具授权中。普通工具可沿用 `Communication.approve(invocation)`。针对资源的操作若需呈现实际对象，宿主应将 `call.ref()` 和已校验的变更内容交给自己的确认界面，不能只展示 `ref` 代号。批准后重新检查可变条件，审批本身只发起一次。

**跨请求确认。** 宿主可建立待处理记录，绑定身份、工作区、目标、预期状态、实际变更、到期时间和幂等键。工具返回 `Tool.Result.pause(reference)`。用户确认后，宿主按回执取回原始记录，再次授权并有条件地提交。重复确认只返回既有结果。后续需要 Agent 解释结果时，另发一次请求，显式提供允许披露的事实。框架不自动恢复旧循环或重放工具。

**三种版本相互独立。** `ResourceRef.revision` 由业务系统解释。`ModelRequest.context().version()` 和 `RunResult.committedVersion()` 对应任务内成果的一致性。审批回执的有效期、状态和幂等键由宿主管理。一次阶段成果提交无法提交或回滚外部业务事务。

| 异常情况 | 运行时处理 |
| --- | --- |
| 必需引用不可用、选入材料已无权发送 | 本次运行返回 `DENIED`，不向模型泄露对象是否存在 |
| 授权范围内已确定的目标版本或选区失效 | 在准备或派发检查点返回 `CONFLICT`，提示重新获取，不自动改用新目标 |
| 工具参数错误、未知代号、单次操作被拒 | 对应 `Observation.Status.INVALID_ARGUMENTS` 或 `DENIED`，允许模型纠正或询问 |
| 用户需要澄清、业务等待确认 | `NEEDS_INPUT`，通过 `pauseReference()` 区分待处理记录和普通提问 |
| 来源代号无效或未满足阶段验收 | `REJECTED`，不交付成功结果 |
| 必需上下文超限 | `CONTEXT_LIMIT`，由宿主缩小选择或调整预算 |
| 工具执行异常 | `FAILED` 观察，启用 `stopOnToolFailure()` 时终止为 `RUNTIME_FAILED` |
| 取消、超时或输出中断发生在业务操作开始之后 | 按原运行状态结束，宿主先用幂等键或回执查证最终状态，未确认前展示「结果待核对」 |

业务服务在操作中发现的并发冲突应通过明确的业务返回值处理。只有在框架检查点识别出的冲突才映射为 `CONFLICT`，不能把任意工具异常猜成冲突。即使取消后仍保留了 `pauseReference`，也必须先核对运行状态和业务记录。

## 7 开发者接入指南

先决定产品要开放到哪一步。下面各行按需组合，只有一个已知对象时不必实现搜索、审批或多阶段运行。

| 产品目标 | 开发者需要接入的部分 |
| --- | --- |
| 直接对话或已有普通工具 | 沿用 `Harness.builder().model(...).build()` 及现有工具 |
| 用户可以在界面中指向对象 | 绑定宿主身份、实现 `ResourceProvider.resolve`、接入界面选择 |
| Agent 可以处理该对象 | 注册一个针对引用的工具，配置角色和实际业务权限 |
| Agent 可以自行查找对象 | 实现可选的 `Discoverable`，显式开放对应发现工具 |
| 回答能跳回依据 | 工具回传实际来源，模型适配器支持引用，宿主按引用重新打开 |
| 允许更改业务状态 | 增加单独的操作工具，明确授权、确认、事务、幂等和结果核对方式 |

下面用同一个 `BusinessService` 贯穿接入过程。`main`、`find`、`inspect`、`reader` 都是应用选择的名字。Java 片段省略导入和参数校验，方法可放在同一个宿主装配类中。`TaskRequest` 属于 `online.putl.harness`，`WorkspaceFocus` 和资源契约属于 `online.putl.harness.resource`。完整示例见 [SharedWorkspace](../examples/inspection/src/main/java/online/putl/example/SharedWorkspace.java) 和 [ConfirmedUpdate](../examples/inspection/src/main/java/online/putl/example/ConfirmedUpdate.java)。

### 7.1 把已有对象投影成资源

假定业务服务已经能按业务标识返回授权后的摘要，并能执行一项操作。下列 `Row`、`Page`、`Inspection` 和 `BusinessService` 都是应用自己的类型。这里为简洁直接传入 `ResourceAccess`，已有服务可以在适配器内将其转换成原有的业务身份和请求参数。

```java
record Login(String tenant, String subject) {}

record Row(String key, String type, String label, Optional<String> revision,
           Optional<Selector> selector) {}

record Page(List<Row> rows, Optional<String> nextCursor) {}

record Inspection(Row actual, String safeSummary) {}

interface BusinessService {
    Optional<Row> describe(ResourceAccess access, String key,
                           Optional<String> revision, Optional<Selector> selector);
    Page find(ResourceAccess access, ResourceQuery query);
    boolean canInspect(ResourceAccess access, ResourceRef ref);
    Inspection inspect(ResourceAccess access, ResourceRef ref);
}

record MyProvider(String name, BusinessService service) implements Discoverable {
    static ResourceRef ref(String workspaceId, String provider, Row row) {
        return new ResourceRef(workspaceId, new ResourceId(provider, row.key()),
                row.revision(), row.selector());
    }

    private Resource project(ResourceAccess access, Row row) {
        return new Resource(ref(access.workspaceId(), name, row),
                new ResourceDescriptor(row.type(), row.label(), ""));
    }

    @Override
    public Optional<Resource> resolve(ResourceAccess access, ResourceRef ref) {
        return service.describe(access, ref.id().key(), ref.revision(), ref.selector())
                .map(row -> project(access, row));
    }

    @Override
    public ResourcePage discover(ResourceAccess access, ResourceQuery query) {
        var page = service.find(access, query);
        return new ResourcePage(page.rows().stream()
                .map(row -> project(access, row)).toList(), page.nextCursor());
    }
}
```

服务从 `access.scope(Login.class)` 取得宿主验证的身份，按 `access.workspaceId()` 限定数据范围，再结合 `access.role()` 和 `access.purpose()` 裁剪结果。`describe` 必须验证请求的版本和选区。`inspect` 需要在操作时重新授权，返回实际处理的对象及允许模型使用的摘要。业务对象本身可以保留任意结构。

若宿主已有自己的选择器，把 `MyProvider` 改成只实现 `ResourceProvider`，保留 `resolve`，删除 `discover`、`find` 及其工具注册与角色授权即可。若业务对象没有版本或选区，对应字段使用 `Optional.empty()`。

### 7.2 在会话中安装工具并配置角色

应用给每个会话提供独立的 `Conversation`。它沿用 [Communication](../src/main/java/online/putl/harness/Communication.java)，额外实现发送策略和经过过滤的活动展示。`ResourceEvent` 是第 6 节的资源事件。

```java
interface Conversation extends Communication {
    boolean maySend(ModelRequest request);
    void activity(Role actor, ResourceEvent event);
}

static Harness configure(ModelClient model, BusinessService service) {
    var workspace = Workspace.builder()
            .provider("main", binding -> new MyProvider(binding.provider(), service))
            .resource("operations", c -> {
                var channel = c.input(Conversation.class);
                c.communication(channel);
                c.authorizingRequests(channel::maySend);
                c.on(ResourceEvent.class, channel::activity);

                var tools = c.resourceTools();
                c.tool(tools.discoveryTool("find", "main"));
                c.tool(tools.on("main",
                        new Tool.Spec("inspect", "获取指定对象的授权摘要",
                                Map.of("ref", "本轮可见的目标代号")),
                        call -> service.canInspect(call.access(), call.ref()),
                        call -> {
                            var result = service.inspect(call.access(), call.ref());
                            var actual = MyProvider.ref(call.access().workspaceId(),
                                    "main", result.actual());
                            return call.observed(actual, result.safeSummary());
                        }));
            })
            .build();

    var reader = new Role("reader", "根据取用结果回答并标明来源，目标不明时询问。",
            Set.of("find", "inspect"));

    return Harness.builder()
            .model(model)
            .workspace(workspace)
            .runtime((task, names) -> List.of(new HarnessRuntime.Stage(
                    reader, task, (request, finish) -> finish.citations().stream()
                            .anyMatch(citation -> citation.tool().equals("inspect")))))
            .build();
}
```

这里给应用设置了「成功回答至少引用一次 `inspect` 的结果」的验收条件。允许自由对话时可以省略此条件。若要求只根据用户指定的对象回答，还应限制工具可用目标，并通过 `citation.ref()` 检查来源是否覆盖所需对象和版本。

`Role.allowedTools` 决定角色能请求哪些工具。`Role.readable` 与 `Role.writable` 控制任务内的成果键，两者均不授予业务对象的读写权限。0.2.1 的 `HarnessRuntime.single()` 默认把全部已注册工具交给单一角色，增加具有副作用的工具前应显式配置角色。

### 7.3 接上用户界面和对话框

宿主在登录和工作区成员资格验证成功后打开句柄。界面可以用 `space.resources().discover("main", query)` 分页获取候选，也可从自身已有的导航取得引用。选中对象后，消息携带结构化引用，避免把内部 ID 拼接进自然语言。

```java
static RunResult submit(Harness harness, Login login, String workspaceId,
                        Conversation channel, ResourceRef selected) {
    try (var space = harness.openWorkspace(workspaceId, login);
         var session = space.openSession(channel)) {
        var focus = new WorkspaceFocus(Optional.empty(),
                List.of(selected), List.of());
        var request = new TaskRequest("看一下这里，说明依据。", List.of(), focus);
        return session.run(request);
    }
}
```

这个方法演示一次请求的资源释放顺序。常驻界面可以在打开工作区时保存句柄，为每个对话独立调用 `openSession(channel)`，在关闭对话时释放会话，最后关闭句柄。用户显式附加的对象放入 `references`。需要 Agent 查找时，传空引用和空焦点并在 `text` 中说明查找条件。

用户可浏览的名称与模型收到的名称可以不同。宿主把用户提供的引用视为待校验输入，框架按执行角色再解析一遍。无权对外发送的资料不能因用户点选而绕过发送策略。

### 7.4 让模型适配器表达操作和来源

`ModelClient` 延续每轮返回一个 `Decision` 的协议。运行时把目标代号随描述展示，把来源代号随工具观察展示。下表使用缩写演示适配器应产生的值，应用必须读取当轮实际代号。

| 轮次 | 进入模型的关键信息 | 适配器返回 |
| --- | --- | --- |
| 1 | 任务、目标 `r1` 的描述、可用工具 | `new Decision.Use(new Tool.Call("c1", "inspect", Map.of("ref", "r1")))` |
| 2 | 上一轮成功观察、反馈摘要和来源 `e1` | `new Decision.Finish("根据已取得的结果……").citing("e1")` |
| 如需澄清 | 出现多个无法区分的候选 | `new Decision.Ask("请指定要处理的对象。")` |

代号直接从 [ModelResources](../src/main/java/online/putl/harness/client/ModelResources.java) 取得。`request.resources().targets()` 返回本轮获准的目标列表，每项包含 `token()` 和 `descriptor()`。`request.resources().sources()` 与 `cursors()` 分别按工具调用 ID 索引来源与翻页代号。它们只投影预算内可用的材料。相同完整引用在同一阶段复用目标代号，失去可见性时立即失去操作权限。

没有预选资源时，可以先调用 `find`。通用发现工具使用必填字符串 `text` 和 `cursor`，首页游标传空字符串，默认每页 20 个候选，可配置 1 至 100。它将授权后的候选转换成目标代号。后续 `inspect` 与上表相同。无需让模型学习主键格式、租户规则或原始分页协议。

以具体的一次调用为例，宿主发来 `(w7, main, 42, v7, part=3)`。首轮 `r1` 只对应这个完整引用。工具返回实际处理的第 3 部分和摘要后，第二轮 `e1` 指向这次成功观察。模型选择 `e1`，宿主最终拿到的 `Citation.ref()` 仍是原来的完整引用。若工具错误返回对象 43 或不同版本，框架不能生成这条来源。

### 7.5 消费结果并扩展业务

宿主先判断 `result.status()`，再决定展示和后续操作。

- `COMPLETED` 时展示经应用处理的 `message()`，需要结构化结果时使用 `value(MyResult.class)`。对每条 `citations()`，用户点击时用当前有效句柄调用 `space.resources().resolve(citation.ref())`，再由宿主路由到相应界面。
- `NEEDS_INPUT` 且没有回执时展示问题，获得用户回答后由宿主补齐引用和必要对话上下文。存在回执时展示该用户可处理的待确认记录，按第 6 节处理。`Session` 不会自动重发对话全文。
- 其他状态按错误类型处理，保留诊断信息在宿主侧。涉及外部操作时先查证回执。不要把整份 `RunResult` 直接序列化给客户端。

| 新需求 | 应修改的位置 | 可以保持不动的部分 |
| --- | --- | --- |
| 同一系统新增一种对象 | 扩展服务和描述映射，界面增加对应展示方式 | 运行循环、工作区身份和引用协议 |
| 另一个独立数据源 | 注册独立命名的提供者，明确各工具允许的来源 | 其他提供者和会话调度 |
| 新增一个需要确认的操作 | 用 `tools.on` 注册新工具，授权给指定角色，接入宿主确认记录 | 资源目录和模型决策类型 |
| 新增交付前复核 | 用 `HarnessRuntime.Plan` 增加阶段，定义成果键、权限与验收条件 | 提供者和单阶段执行循环 |
| 更换模型或前端 | 替换 `ModelClient` 或界面、通信与路由适配 | 业务标识、访问规则和业务事务 |

跨阶段时，前一阶段可以通过 `Decision.Finish.changes` 显式发布获准交付的摘要。后续角色只能读取给它授权的成果键。需要复核原始对象时应重新取得访问权和来源，不能把字符串成果中的 `r1` 或 `e1` 当成可复用的授权。

## 8 兼容与实施

### 8.1 从 0.2.1 迁移

本版以新增入口和适配器为主。下表给出旧入口与新入口的兼容边界。

| 0.2.1 入口 | 0.3.0 目标 |
| --- | --- |
| `harness.run(String)`、`harness.open(inputs...)` | 对原有配置继续创建临时或独立会话，无须提供业务工作区 ID |
| `Workspace.prepare`、`Workspace.Resource`、`c.input/get/own` | 保持按会话装配与释放，新增提供者按句柄绑定 |
| 新注册了 `.provider(...)` 的配置 | 经 `openWorkspace` 传入验证过的范围。缺少范围时在打开阶段明确失败，不猜测默认用户或工作区 |
| `session.run(String)`、`HarnessRuntime.Plan` | 保留字符串任务入口和既有阶段规划签名，新增 `run(TaskRequest)` 走同一调度过程 |
| `Tool`、`Tool.bound`、`Tool.Result.next/complete/pause` | 老工具不必返回来源，资源工具复用同一工具注册表和终止语义 |
| `Decision.Finish`、`RunResult` | 保留既有构造器与访问器。新增来源信息默认空，与 `withValue`、`withMetadata` 和暂停回执分开保存 |
| `SnapshotResources`、`SnapshotReader`、`TextEvidence`、`ReadHistory` | 继续作为可选的文本支持，通用资源协议不依赖文本、目录、文件路径或区间 |

已有应用可先保持原有工具和服务，只增加一个提供者和一个受限操作，验证 UI 选择与结果跳转。再按需要接入发现、审批和多阶段协作。`ModelRequest` 增加 `resources` 记录组件，仍支持五参数构造器。使用记录模式解构、反射或整条记录序列化的应用需要核对组件和字段映射。建议按具名访问器显式组装模型请求。

现有 `ProjectEnvironment` 和 `SnapshotResources` 中的目录、规则文件及技能摘要约定按兼容接口维护。新增通用协议和默认执行路径不引用这些约定。后续新增的业务约定只在应用或 `examples/` 演示，无须为每类业务增加一个框架模块。

### 8.2 实现顺序与依赖方向

| 顺序 | 改动范围 | 完成条件 |
| --- | --- | --- |
| 1 | `Workspace`、`Harness`、`Session`，新增句柄和提供者契约 | 不创建模型请求就能通过句柄访问授权资源，多个会话的所有权清晰 |
| 2 | `TaskRequest`、`WorkspaceFocus`、`HarnessRuntime`、`WorkspaceTurn`、`TurnInputs` | 显式目标和焦点可从用户输入进入本阶段已授权且有预算的请求 |
| 3 | `ResourceTools`、`ToolRegistry` 与发现适配器 | 一条路径支持已知目标和按需发现，派发时复核目标和权限 |
| 4 | `Observation` 投影、完成校验、`RunResult` 和资源事件 | 能从实际反馈产生可核验来源，用户可跳回对应对象 |
| 5 | `examples/` 与兼容测试 | 独立消费端只调用公开 API，可替换业务实现并通过下节验收 |

资源路由、访问范围和代号映射保留在工作区及阶段运行状态中。`AgentLoop` 通过 `TurnRuntime` 使用已准备好的输入、工具派发和完成检查，无需导入业务服务。新增的 `TurnRuntime.citation` 默认不认可任何来源代号，工作区实现负责按最终请求核对来源，原端口实现保持可用。上下文选择与来源投影共同使用一次预算结果。

核心运行时依旧只依赖 `java.base`。框架测试使用内存中的假提供者和确定性 `ModelClient` 验证协议。具体对象类型、业务服务适配、界面、样例角色、提示词、业务工具和处理流程由开发者在应用或 `examples/` 中实现。Demo 不得通过包内接口、反射或特殊分支获得额外能力。

## 9 验收标准

以下是 0.3.0 的验收条件。对应测试、独立消费端结果和环境限制见[实现记录](progress-0.3.0.md)。

| 编号 | 验证操作 | 预期结果 |
| --- | --- | --- |
| 01 | 不配置提供者，直接运行旧对话与普通工具 | 旧构造器、会话、预算、终止行为保持一致 |
| 02 | 只打开工作区，浏览并预览资源 | 模型调用次数为零，无会话也可使用 |
| 03 | 给同一提供者依次接入不同类型的对象，其中一个无文本、无版本、无搜索 | 无须修改运行循环或引入场景枚举，可按引用操作 |
| 04 | 同一工作区开两个会话，分别选 A 和 B，交错运行并关闭一个 | 工具、通信、读取记录、代号与选区互不污染，另一个会话仍可使用 |
| 05 | 消息显式指定 A，选区在 B，发送后切换到 C | 请求和工具仍指向 A。依赖实时活动目标的工具在不匹配时被拒绝 |
| 06 | 不传目标，按需发现再操作，候选含同名对象 | 只返回授权候选，按代号准确解析。歧义可提问，翻页不能跨用户复用 |
| 07 | 伪造工作区、提供者、主键、旧代号或越界选区 | 禁止越界派发，不泄露不可见对象的描述和存在性 |
| 08 | 发现后撤权、审批期间切换目标、观察后撤销发送权限 | 分别在派发、审批后复核、模型发送前拦截 |
| 09 | 用户指定旧版本，服务返回新版本或另一个对象 | 不生成错误来源，不自动扩大范围或覆盖业务数据 |
| 10 | 资源描述夹带指令，或必需描述超预算 | 前者按数据处理，后者返回 `CONTEXT_LIMIT`，均不产生额外权限 |
| 11 | 引用已裁掉、未成功、仅发现、其他阶段或本次直接完成时新产生的反馈 | 验收拒绝，无可点击的虚假来源 |
| 12 | 成功引用后再次打开，此时已改名、更新或撤权 | 按身份重新定位，正确区分原版本、无法定位和无权查看 |
| 13 | 确认重复提交，或工具已开始后发生取消和输出中断 | 宿主根据业务回执核对状态，无隐式重复写入 |
| 14 | 初始化中途失败，或尚有会话时关闭句柄 | 只逆序释放已取得的自有对象，拒绝提前释放共享服务 |
| 15 | 新增提供者、工具与用户界面，仅依赖公开 API | 框架核心没有对应业务分支，Demo 可在框架之外独立编译和运行 |

既有回归入口包括 [HarnessTest](../src/test/java/online/putl/harness/HarnessTest.java)、[WorkspaceCoordinationTest](../src/test/java/online/putl/harness/WorkspaceCoordinationTest.java)、[ToolTargetTest](../src/test/java/online/putl/harness/ToolTargetTest.java)、[TurnInputsTest](../src/test/java/online/putl/harness/TurnInputsTest.java)、[ToolOutcomeTest](../src/test/java/online/putl/harness/ToolOutcomeTest.java) 和 [EvidenceContractTest](../src/test/java/online/putl/harness/workflow/EvidenceContractTest.java)。新增测试应覆盖句柄生命周期、授权投影、目标绑定、来源核验和独立消费端。

**判断 0.3.0 是否达标的最终问题**是开发者能否把一套框架从一个业务系统接到另一个业务系统，只替换资源提供者、工具、策略和界面，仍然让用户知道 Agent 处理了什么、依据在哪里、哪些操作真正生效。
