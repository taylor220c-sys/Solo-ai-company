# 第 3 阶段单 Agent 配置与流式对话设计

**推荐方案已确认，已实现。** 管理员为团队配置 Agent。用户选择一个 Agent 新建私人会话，发送文字，逐步看到回复，可以停止生成、重新打开历史。每轮只发起一次逻辑模型调用。本阶段不接知识库、工具、工作流或附件，不增加依赖、服务或模块依赖关系。

## 1. 已确认的选择

| 问题 | 采用方案与代价 | 备选方案与代价 |
|---|---|---|
| 修改 Agent 后能否继续旧会话 | 模型或系统提示词变更时递增内容版本，旧会话只读。多维护一个版本号，避免将旧历史自动发送给新目标 | 任何编辑都使旧会话只读。少一个版本号，但改名、停用后恢复也要用户重开会话 |
| 怎样保存消息 | 一轮一行，用户输入、助手回复和本轮状态一起读写。共四表，适合本阶段固定一问一答 | 独立消息表，另存执行状态。共五表，能分别分页每条消息，多一组关联、排序和一致性检查 |
| 怎样把回复发给浏览器 | 单次 POST 返回服务器推送的事件流（SSE），用 `fetch` 读取并中止。需测试分块解析和断线处理 | POST 建立执行，GET 订阅。浏览器可用 `EventSource`，服务端需处理订阅前缓存、重连和重复订阅。GET 仍不得触发执行 |
| 何时保存回复 | 在内存中按长度上限累积，正常结束、失败、超时或发现断线时一次提交。进程突然终止可能丢失未提交的回复 | 定时另存部分回复，减少崩溃时的损失。增加写入、定时任务和与结束提交的并发处理 |

### 使用规则

- 管理员选用[已有连接下的聊天模型](model.md#3-网页接口)，填写名称、系统提示词，保存后启用。可编辑和停用，不提供删除。保存、恢复、建会话、发送前只做本地校验，不额外发测试请求。停用不受模型失效阻碍。
- 每次实际编辑递增 `version`，用于拒绝覆盖别人的修改。只有更换模型 ID 或改变提示词原文时同时递增 `revision`。会话固定 Agent ID 和 `revision`，修改后再改回也不复用旧版本。沿用[模型标识约定](model.md#5-flyway-v3)，换供应商或部署须新建配置，正常轮换凭据不改变对话目标。
- 修改或停用 Agent 阻止后续使用旧配置，已开始的执行使用自己的快照。停用期间历史仍可读。恢复且内容版本未变可以继续。模型或连接不可用时明确提示，不切换模型。界面在发送前说明，本次输入及部分历史会交给所选 Agent 的模型服务。
- 沿用[个人内容权限](platform.md#1-谁可以做什么)。管理员也只能看自己的会话和执行结果。所有者取自服务端。普通用户不能读取管理配置。系统提示词可能被模型复述，禁止填写密钥。正文不进 URL、日志、指标标签或浏览器持久存储，页面按纯文本显示，退出时中止本页请求并清空内容。

## 2. 数据库结构

[Flyway V4](../backend/src/main/resources/db/migration/V4__agent_conversation.sql) 新增下列四表。每表都有 `id uuid` 主键和 `created_at timestamptz`。除标明可空的字段外均非空。两种版本为非负 `bigint`，初始为 0。所有读写均归所属模块，只有下列两处模块内外键。

| 所属表 | 业务列 | 约束与查询 |
|---|---|---|
| `agent_config` | `name varchar(64), model_id uuid, system_prompt text, enabled boolean, version, revision` | 名称去首尾空白后唯一，区分大小写。名称、提示词非空白。按 ID 和旧 version 更新。管理列表只查摘要 |
| `agent_run` | `agent_id uuid, owner_id uuid, revision, model_id uuid, system_prompt text` 和执行列 | `agent_id` 外键指向 `agent_config`。保存实际使用的提示词与模型引用，不复制对话正文、密钥或供应商响应。按执行 ID 更新，不预建历史列表索引 |
| `conversation_session` | `owner_id uuid, agent_id uuid, revision, agent_name varchar(64), last_turn_no bigint` | 保存创建时的名称供历史显示。末轮号初始 0，非负。索引 `(owner_id, created_at DESC, id DESC)` |
| `conversation_turn` | `conversation_id uuid, turn_no bigint, client_request_id uuid, user_text text`，下述执行列，以及可空的 `assistant_text text` | `conversation_id` 外键指向会话。轮号从 1 开始。`(conversation_id, turn_no)`、`(conversation_id, client_request_id)` 分别唯一。仅对 `status='RUNNING'` 的行设 `conversation_id` 唯一索引 |

- 两张执行表都含 `status text, remote_unknown boolean`，以及可空 `finished_at timestamptz, duration_ms bigint, error_code integer`。仅 `agent_run` 另存可空 `input_tokens bigint, output_tokens bigint`。耗时、用量非负，未知用量保留空值。`RUNNING` 时结束时间为空，结束时必填。终态限定为 `SUCCEEDED, FAILED, CANCELLED, TIMED_OUT, INTERRUPTED`。成功时无错误码且对话回复非空白，其他终态有错误码。`remote_unknown` 初始为假，无法确认远端执行结果时才设为真。没有收到文字时回复为 `null`。
- 服务端生成的 `turnId` 同时用作本轮 Agent 执行的主键。通过校验但尚未进入 Agent 就断开的轮次可没有 Agent 记录。两表没有相互外键。Agent 记录生成结果，对话表保存正文和用户可见状态。生成成功后、对话提交前若发现断开，二者状态可以不同。对话提交成功后即使结束事件未送达也不改写。模型模块继续独立管理每次尝试及其请求号。
- 会话和轮次都用[游标分页](database-performance.md#4-分页实现)。按本人和 `(created_at,id)` 倒序读会话，下一页取[严格小于上页末项](https://www.postgresql.org/docs/18/functions-comparisons.html)的记录。按本人会话和 `turn_no` 倒序读整轮，下一页取比末轮号小的记录，复用唯一索引。时间相同也按轮号先问后答。新插入项刷新首页可见。会话列表不加载正文，轮次详情只读所选会话当页，不逐条查 Agent。
- 轮次的[部分唯一索引](https://www.postgresql.org/docs/18/indexes-partial.html)同时支持查找遗留运行项。`agent_run` 为重启核对建仅含运行项的 ID 索引。Agent 不删除或改主键，当前无按 Agent 查执行的入口，暂不单建外键索引。沿用 [V3](../backend/src/main/resources/db/migration/V3__model_management.sql) 的运行账号授权方式，只授予必要查询、插入及列级更新权。限于配置可编辑列、版本、末轮号、回复及执行结果。禁止修改归属、快照、原问题或删除记录。

## 3. 浏览器接口

新增 11 个接口，统一前缀 `/api/v1`。仅已完成首次改密的有效登录用户可用。前五项仅管理员，其余按本人授权。扩展[安全过滤器](../backend/src/main/java/local/agent/platform/SecurityConfiguration.java)的逐项匹配及强制改密检查，服务层再次授权。写请求携带 `X-CSRF-TOKEN`，请求体为 JSON。除流式成功响应外沿用[现有 JSON 和分页约定](../AGENTS.md#5-接口规范与行为指令)，下表列出成功时的 `data`。新建 Agent 和会话返回 201，其余成功返回 200。

| 请求 | 输入 | 返回 |
|---|---|---|
| `GET /agents` | `page, pageSize` | 配置摘要分页，含停用项 |
| `GET /agents/{id}` | 路径 ID | 配置详情 |
| `POST /agents` | `name, modelId, systemPrompt` | 启用的配置详情 |
| `PUT /agents/{id}` | `version, name, modelId, systemPrompt` | 更新后的详情，保持启停状态 |
| `PUT /agents/{id}/status` | `version, enabled` | 配置摘要，状态相同不递增版本 |
| `GET /agent-options` | `page, pageSize` | 仅已启用 Agent 的 `{id,name,revision}` 分页，模型可用性在选用时核验 |
| `GET /conversations` | `cursor, limit` | 本人会话摘要的游标分页 |
| `POST /conversations` | `agentId, revision` | 新会话摘要 |
| `GET /conversations/{id}/turns` | `cursor, limit` | 本人会话的轮次详情游标分页 |
| `GET /conversations/{id}/turns/{clientRequestId}` | 会话 ID 和本次发送的请求号 | 单轮详情，用于首次事件前后断线核对，不触发生成 |
| `POST /conversations/{id}/turns` | `clientRequestId, text` | 接受后返回下节的事件流 |

- 配置摘要为 `{id,name,modelId,enabled,version,revision,createdAt}`，详情另含 `systemPrompt`。两种 Agent 列表都按 `created_at DESC,id DESC` 排序。会话摘要为 `{id,agentId,agentName,revision,createdAt}`，页面用创建时的名称和时间区分会话。
- 轮次详情为 `{turnId,turnNo,clientRequestId,userText,assistantText,status,errorCode,remoteUnknown,createdAt,finishedAt}`。运行中尚无已提交回复，历史页显示正在生成，不重接原流。时间用带时区的 ISO 8601，ID 为 UUID。游标首屏省略，后续传回上页末项 UUID。服务端从本人会话或指定会话的轮次中查出排序键，越界拒绝。`limit` 默认 20，范围 1–100，多取一行判断是否还有下一页，末页 `nextCursor=null`。
- 拒绝未知字段、空白正文、非法 Unicode、[数据库不能存储的 NUL](https://www.postgresql.org/docs/18/datatype-character.html) 和超长输入。名称去除首尾空白后限 1–64 个 Unicode 码点，不含控制字符。提示词、用户输入保留原文，默认分别最多 4,096 和 8,192 个 UTF-16 单元。请求体默认上限 64 KiB，读取时限量。客户端不能提交角色、历史、用户 ID、上游地址或替换模型。
- `clientRequestId` 由浏览器在用户明确发送时生成，每次新意图一个 UUID。相同会话内重用该号，无论正文或原结果是否相同，都返回 409，凭原请求号查询。无事件、断流或响应丢失都不自动重发。查询当时未找到不代表原请求一定未被接受。重新发送需本人明确操作并使用新号。

### 事件与错误

成功开流使用 `200 text/event-stream; charset=UTF-8`，禁止缓存和代理缓冲。按 [SSE 格式](https://html.spec.whatwg.org/multipage/server-sent-events.html)逐事件刷新，每个事件由 `event` 行、单行 JSON `data`、空行组成。下面是一轮成功响应。

```text
event: start
data: {"turnId":"f834e51b-07bb-4e56-b0d0-c268e4143e6f","turnNo":1,"clientRequestId":"97bf59d8-9195-4f32-b538-8aefac245ef0"}

event: delta
data: {"text":"你好！"}

event: done
data: {"status":"SUCCEEDED"}

```

- 开流后先发一次 `start`，再发零到多次 `delta`。换行等由 JSON 编码。可写时最终只发一次 `done` 或 `error`。失败示例为 `event: error` 配 `data: {"status":"TIMED_OUT","code":4005,"message":"生成超时，请先核对记录","remoteUnknown":true}`。心跳为 `: ping` 加空行。已断开时不保证送达结束事件。
- 响应提交前的错误返回对应 HTTP 状态和 JSON。提交后不改状态，不拼接普通 JSON 错误页。终态写库失败时禁止发 `done` 或假报已保存，关闭流并记录脱敏错误，页面提示结果待核实。
- 在[现有前端请求代码](../frontend/src/platform.ts)旁单独处理流式响应。使用同源 `fetch`，按状态和响应类型区分 JSON 与 SSE。[增量解码 UTF-8](https://developer.mozilla.org/en-US/docs/Web/API/Fetch_API/Using_Fetch)，按空行组帧，处理跨块汉字、换行和同块多事件。停止按钮调用 `AbortController.abort()`，先显示已请求停止。缺少终态、解析失败或停止后只查询本轮，仍在运行时允许手动刷新。解析失败须先取消读取。服务端已提交的状态优先。

| HTTP（开流前） | 业务码及含义 |
|---|---|
| 400 / 413 | `3000` Agent 参数错误，`4000` 对话输入或游标不合法，`4008` 请求体超限（413） |
| 404 | `3001` Agent 不存在，`4001` 会话或轮次不存在。访问他人数据同样返回 `4001` |
| 409 | `3002` 名称重复，`3003` 编辑版本冲突，`3004` Agent 或聊天模型不可用，`3005` 内容版本已变，`4002` 重复请求，`4003` 本会话正在生成 |
| 429 / 503 | `4004` 本地容量已满，`3006` 供应商临时限流，`3007` 凭据服务不可用（503） |
| 502 / 504 | `3008` 供应商认证或权限错误，`3009` 配额不足，`3010` 模型输入或响应无效，`3011` 临时服务故障，`3012` 远端结果未知，`4005` 超时（504） |
| 仅流或历史 | `4006` 已取消，`4007` 重启中断，`4009` 回复超长 |

登录、权限、令牌、普通分页及意外故障沿用[平台错误](platform.md#3-浏览器接口)。Agent 服务将[模型错误](model.md#3-网页接口)转为本模块错误。模型引用不存在、停用、类型或地址不符归入 `3004`。由 Agent 传回容量满、超时或远端结果未知等原因，对话服务分别映射 `4004`、`4005`、`3012`，不引用模型模块。超时、取消、断连或重启后无法确认远端停止时标记 `remoteUnknown=true`，提示可能已经处理或计费。浏览器不接收供应商原文。

## 4. 模块接口与执行顺序

保持[架构测试](../backend/src/test/java/local/agent/ArchitectureTest.java)中的依赖方向。只有服务层调用其他模块的 `api`。以下为新增的内部 Java 契约，不增加模型 HTTP 接口。

| 接口 | 输入与输出 | 调用规则 |
|---|---|---|
| `model.api.ModelGateway.checkChatModel` | `modelId → {maxItems,maxCharacters}` | 本地检查当前身份、模型及连接启用状态、CHAT 用途、允许的地址和凭据可用性。仅返回输入上限，不发推理请求，不返回凭据。[现有入口](../backend/src/main/java/local/agent/model/api/ModelGateway.java)只有推理方法 |
| `agent.api.AgentGateway.check` | `agentId, revision → {id,name,revision}` | 从当前身份校验使用权、启用状态、内容版本和模型。供对话创建及发送前检查 |
| `agent.api.AgentGateway.stream` | `turnId, agentId, revision, history, text, remaining → Flow.Publisher<Chunk>` | `history` 是有限的成功问答对，`remaining` 为剩余时长。只订阅一次。`Chunk` 为本模块的 `{text,finished}`，结束块文本为空。Agent 自存用量并转换错误和取消信号，不向对话模块泄露模型类型、提示词或配置对象 |

1. **登记本轮。** 对话服务校验本人会话和请求号，调用 `check`，立即尝试申请写出容量。短事务中按 `owner_id + id` [锁住会话行](https://www.postgresql.org/docs/18/explicit-locking.html)，再检查重复号和运行项。递增末轮号并插入问题和 `RUNNING`，冲突时整笔回滚。提交后才开流。写出任务无法启动也要结束已登记的轮次并归还容量。
2. **准备输入。** 对话服务只取此前最近的成功轮次，默认最多 8 轮。Agent 服务重读并固定本轮配置，复核版本，优先保留系统提示词和本次输入。按从新到旧逐对加入历史，超出条数或长度即停，最后按时间正序交给模型。失败、取消、中断和半截回复整轮排除。必要输入本身超限则拒绝，不截断。按[当前配置](../backend/src/main/resources/application.yml)最多 64 条、合计 65,536 个 UTF-16 单元，计数与 [ModelCallService](../backend/src/main/java/local/agent/model/service/ModelCallService.java) 一致，不能据此保证符合供应商的 Token 窗口。
3. **开始生成。** 登记提交后，在有登录身份的请求线程、事务外创建流。若准备失败，先结束已登记的轮次再返回 JSON 错误。写出线程刷新 `start` 成功后才订阅。Agent 在本轮订阅执行时用短事务写入快照和运行状态，再请求模型数据。沿用模型侧的身份、引用和重试检查。跨线程显式保留必要的[登录上下文](https://docs.spring.io/spring-security/reference/servlet/integrations/mvc.html)，回调清理按已绑定的执行 ID 和所有者处理。停用账号后新请求被拒绝，已开始的流不承诺即时撤回。对话与 Agent 不自行重试。
4. **输出和停止。** 使用 Spring MVC [StreamingResponseBody](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-async.html) 和受并发限制的虚拟线程。每次向上游请求一块，先将收到的文本纳入有界回复，再经单槽交给唯一写出线程，写完才请求下一块。结束信号单独保存，不覆盖未写文本。模型回调不直接写浏览器。无数据时默认每 10 秒发一次心跳以发现断开，不延长模型空闲时限。写失败、请求超时、写出阻塞超限或回复超长都要从可独立运行的路径取消订阅并结算，不能等慢连接恢复。
5. **写入结果。** [现有流实现](../backend/src/main/java/local/agent/model/service/ModelStream.java)取消后可能没有完成通知，[JDK 也允许迟到的数据](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/util/concurrent/Flow.Subscription.html)。成功须收到 `finished=true` 的用量块和 `onComplete`，纯空白结果、非法文本或 NUL 按无效响应处理，只保留合法前缀。取消时两层各自主动收尾，忽略迟到回调。断线会中断 MVC 写出线程，故由独立虚拟线程执行取消和终态保存。每个活跃写出最多启动一次收尾任务，等待提交后才报告完成。每层按执行 ID 且仅在 `status='RUNNING'` 时更新，只有一次更新能生效，分别用短事务提交。对话将已接收的有效文本和终态同时保存，成功提交后才发结束事件。参考[中止时保存部分结果的实例](https://ai-sdk.dev/docs/advanced/stopping-streams)，不引入其 SDK。
6. **异常恢复。** 两模块分别在启动接收请求前把残留运行项改为 `INTERRUPTED`，保留已提交内容，不补发、不反向查表。若运行中数据库暂不可用导致结算失败，记录执行 ID，在限时内仅补试一次本地条件更新，未能确认提交则留待恢复后重启核对。禁止重跑模型请求。

新增限额见 [application.yml](../backend/src/main/resources/application.yml)。回复上限默认 32,768 个 UTF-16 单元，超限保留不拆开字符的有效前缀并标为失败。写出无进展默认 30 秒超时，检查独立于阻塞写入。全局及每用户活跃对话上限沿用模型并发配置，当前为 20 和 2，同会话为 1。单轮共用模型总时限，当前 180 秒，每次等待只用剩余时间。模型侧继续单独限制连接、尝试和实际传输。写出资源在写线程结束后归还，网络许可由模型层在本地传输结束后归还。等待、重试、写流均不得占用数据库事务。

## 5. 实施与验收

传输预验证使用独立的本地 MVC 端口、JDK 模拟服务和无界面 Edge。首次未能及时发现断开。显式设置事件流响应头并逐帧刷新后，三次请求均关闭，两次取消分别发生在首段前和收到文字后。该验证不覆盖数据库。项目内另有[写出与超时测试](../backend/src/test/java/local/agent/conversation/service/TurnStreamTest.java)、[真实数据库集成测试](../backend/src/test/java/local/agent/ConversationChecks.java)和[浏览器检查](../deploy/check-ui.mjs)。

| 顺序 | 必须观察到的结果 |
|---|---|
| 1. 先验证流式链路 | 用现有 JDK 模拟服务、真实 MVC 端口和浏览器。刻意把汉字、表情、换行及事件边界拆开或合并，原文与历史逐字一致。测首段前断开、收到部分后停止、慢读、写阻塞、上游超时及取消与正常完成同时发生。每轮只有一个终态，取消无需上游回调，已接收前缀保留。确认本地连接关闭、两类并发许可回到基线，等待时 `pg_stat_activity` 无相关长事务。做不到则先暂停接入并定位原因 |
| 2. 迁移和配置 | 空库和 V3 库各迁移两次，V4 只成功一次，旧数据不变。运行账号不能改归属或删除。两个管理员页面用同一版本更新只有一个成功。拒绝向量模型、失效引用及未授权请求。保存、选用、停用均产生 0 次推理 |
| 3. 私人会话与并发 | 用管理员和两个普通账号交叉访问，列表隔离，猜中对方会话和请求号仍为 404。未登录 401，未改密、越权管理及缺令牌写请求 403。改名和恢复可继续，换模型或提示词后旧会话只读，新目标收到旧历史 0 条。同号重复、异号同时发送分别测 409，每组正常模拟服务只收到一次请求 |
| 4. 持久化和页面 | 构造同时间戳的 41 轮，按 20、20、1 读完无重漏，越界游标被拒绝。核对实际出站角色、顺序、长度及失败轮排除。终态发送前断网可按请求号核对。重启后残留项中断，自动重发 0 次。浏览器覆盖配置、新建、发送、停止、重开历史和纯文本显示 |
| 5. 回归 | 按[现有命令](../AGENTS.md#常用命令)跑后端、架构、前端、数据库、Compose 和浏览器验收。核对日志及响应无密钥、私人正文泄漏或上游原始错误。仅用模拟服务，真实供应商联调另行授权 |
