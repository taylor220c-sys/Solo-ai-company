# 第 4 阶段知识库与检索增强设计

**已按确认方案实施。** 管理员导入团队文档，为 Agent 选择知识库。用户提问时，系统先找出相关片段，再交给聊天模型回答，并显示本轮实际提供给模型的出处。未绑定知识库的 Agent 继续按[第 3 阶段](agent-conversation.md)运行。

## 1. 已确认的选择

| 选择 | 采用的方案和代价 | 备选方案和代价 |
|---|---|---|
| 文件格式 | UTF-8 的 `.txt` 和 `.md`，Markdown 按文字处理。使用 JDK，无新依赖，保留原文中的标记 | 加入文字型 PDF。需另批 [Apache PDFBox](https://pdfbox.apache.org/)，验证分页、阅读顺序、损坏文件、内存及升级维护。扫描件识别不在本阶段 |
| 团队权限 | 管理员维护团队库，每个 Agent 可以不绑定或绑定一个库。所有已改密成员可通过该 Agent 使用其中的资料，不能直接浏览原件 | 仅管理员试用知识库问答。外发范围较小，普通成员要等后续开放。两种方案均不增加用户组和逐份授权 |
| 存储与重建 | 共用一个可存不同长度向量的列，先隔离数据再精确计算。重建时只暂停该库，用户需等待 | 按支持的维度分表并保留旧版服务。新增维度要迁移，切换时要同时维护两份数据、写入同步和回滚 |
| 文档移除 | 管理员确认后标记删除，立即排除后续检索和重建。原件仍占磁盘，历史回复和出处不变 | 同时物理删除原件和片段。需增加受限文件删除接口、清理失败追踪和备份保留说明，无法撤回已经发送的内容 |

不新增部署服务、向量库、模型或解析框架。沿用[现有模块依赖](architecture.md#1-部署和模块关系)，不加入多库合并、全文混合搜索、重排、问题改写或私人附件。

**数据发往哪里。** 上传前显示所选向量模型和目标连接。只允许导入可供全员使用、可发送给该向量服务和绑定 Agent 聊天服务的资料。向量服务在导入时接收分批文档片段，检索时只接收本轮问题。聊天服务只增加选中的有限片段。对话页发送前提示两种用途。管理员无权查看他人提问、命中情况和回复。即使不提供下载，模型也可能复述文档原文。

## 2. 文档导入

1. **接收。** 管理员一次上传一个文件。仅接受一个 `file` 和一个 `version`，拒绝路径、控制字符、重复字段及不支持的扩展名。文件名限 1–128 个 Unicode 码点，只作显示。按 [Spring Boot 的两级上传限制](https://docs.spring.io/spring-boot/api/java/org/springframework/boot/servlet/autoconfigure/MultipartProperties.html)分别限制文件和整个请求，默认 1 MiB 与 2 MiB。流式读取时再次计数，不依赖请求头或浏览器报告的类型。[上传安全依据](https://cheatsheetseries.owasp.org/cheatsheets/File_Upload_Cheat_Sheet.html)
2. **登记和落盘。** 先取得有限的任务名额，短事务锁定库、校验版本并登记 `UPLOADING` 的任务及文档，服务端预留文件 UUID。事务外用 `platform.api.FileStorage` 新增的按预留 ID 写入方法，复用[暂存及禁止覆盖的实现](../backend/src/main/java/local/agent/platform/service/LocalFileService.java)。成功后短事务登记实际字节数、文档置 `PENDING`、任务置 `QUEUED`。失败时保留编号并标明失败。重启发现文件与登记不一致时按编号核对，禁止自动认领、扫描删除或把半个文件当成已提交原件。
3. **领取。** 仅常驻应用运行。初始全局 1 个导入执行位，最多接纳 100 个未结束任务，含上传中。每库同时最多一个写任务，重建整库只占一个名额。数据库记录状态，进程内[有限队列](https://docs.spring.io/spring-framework/reference/integration/scheduling.html)只保留任务 ID、截止时间和必要的提交人身份，不缓存文件或请求。按提交顺序，先检查共享模型容量再领取，短事务条件更新为 `RUNNING`，入队失败或排队超时会结束对应任务并归还名额。即使所有执行线程仍在重建，也会按容量检查间隔清理过期的排队任务。争抢失败仅限时等待尚未发出的批次，外部请求的重试只由模型模块决定。
4. **授权。** [当前身份校验](../backend/src/main/java/local/agent/platform/service/CurrentUserService.java)依赖线程上下文。按 [Spring Security](https://docs.spring.io/spring-security/reference/servlet/integrations/concurrency.html) 的做法，为任务建立单独的上下文，仅传递已认证且不含凭据的操作者，执行后清除。禁止从请求体取用户 ID，禁止保存 Cookie、密码或会话令牌。只在本进程内保留授权，普通退出不撤回已接受的导入。领取、每批调用和发布前通过 `platform.api.CurrentUser` 复核提交人、管理员身份和账号版本，改密或重置导致失效时停止，更新任务状态不再依赖已失效的会话。重启不重造登录态。
5. **解析和切分。** 用 [JDK 严格解码](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/nio/charset/CharsetDecoder.html)，移除开头一个 UTF-8 字节序标记，换行统一为 LF。拒绝损坏编码、NUL、空白文档和除换行、制表符外的控制字符。不渲染 HTML，不访问文中的链接和图片。按原顺序每片最多 800 个 Unicode 码点，超过时优先在最后 200 个码点内的段落末尾切开，其次按换行，否则在第 800 个码点后切开。跳过纯空白片，序号从 1 开始，首版无重叠。扩展名和字节内容都要通过校验，纯文本不依赖文件签名。先验证整份文件及片数，超过 512 片整份拒绝，不截断、不调用模型。
6. **向量化与发布。** 初始每批最多 16 片，还须遵守[模型条数、字符和响应字节限制](../backend/src/main/resources/application.yml)。每批在事务外调用同一向量模型。首次有效批在库行锁内确定实际维度，确认维度后同空间内不再改变。其后批次及检索必须一致。每批短事务写入，直到最后一批成功才在同一事务发布文档和任务。失败或超时把该导入文档置 `FAILED`，失败片段不可见。导入期间该库既有有效文档仍可检索。
7. **恢复。** 初始单文件导入上限 15 分钟，整库重建 6 小时，排队、退避及每次模型调用均消耗相应剩余预算。启动前把遗留上传、排队和运行任务改为 `INTERRUPTED`，单文档任务对应的未发布文档同时标中断，重建任务则阻止该库检索。不自动调用模型。已登记完整原件的失败导入可由管理员手动从头重试，未完成落盘的需重新上传。重试生成新任务号并提示可能重复计费。可根据实测调整 [application.yml](../backend/src/main/resources/application.yml) 中的参数。

## 3. 数据库与检索

由 [Flyway V5](../backend/src/main/resources/db/migration/V5__knowledge.sql) 新增四张 `knowledge` 表。都含 `id uuid` 主键和 `created_at timestamptz`。引用 ID 均为 UUID，状态和类型用限定值的 `text`，时间用 `timestamptz`，计数非负。下表用 `?` 表示允许空值。仅同模块引用设外键，不做级联删除。

| 表 | 主要列 | 约束和查询 |
|---|---|---|
| `knowledge_base` | `name varchar(64), embedding_model_id, space_id, dimension int?, metric text, enabled boolean, state, version bigint` | 名称去首尾空白后非空、唯一。`metric=COSINE`。创建及每次重建都生成新空间 ID，表示本库的向量配置版本。仅 `dimension` 在首次定维前为 null。`version` 从 0 开始，管理写入按旧值检查，变更生效、文档发布或重建结束时递增 |
| `knowledge_document` | `base_id, file_id, file_name varchar(128), byte_count bigint?, state, deleted_at?` | `file_id` 唯一。`UPLOADING / PENDING / READY / FAILED / INTERRUPTED / DELETED`。按 `(base_id,created_at DESC,id DESC)` 分页，不读原件。仅 `DELETED` 有删除时间 |
| `knowledge_task` | `base_id, document_id?, owner_id, kind, status, space_id, embedding_model_id, split_chars int, document_count int, chunk_count int, started_at?, finished_at?, duration_ms bigint?, input_tokens bigint?, error_code int?, remote_unknown boolean` | `IMPORT` 指定文档，`REBUILD` 的文档 ID 为空。每个导入或重建任务一行。对未结束状态 `UPLOADING / QUEUED / RUNNING` 按 `base_id` 建部分唯一索引。本人任务按 `(base_id,owner_id,created_at DESC,id DESC)` 查询 |
| `knowledge_chunk` | `base_id, document_id, task_id, space_id, ordinal int, content text, dimension int, embedding vector` | `(document_id,task_id,ordinal)` 唯一，序号为正。按 `(base_id,space_id)` 过滤。`dimension BETWEEN 1 AND 16000`，`vector_dims(embedding)=dimension`，`vector_norm(embedding)>0`。不建立近似向量索引 |

- 任务终态为 `SUCCEEDED / FAILED / INTERRUPTED / TIMED_OUT`，仅未结束状态可转终态。同一事务内更新相关文档或库的状态。保存已完成文档数、片数、耗时及可得用量，已收到用量的批次即使向量校验失败也计入总量，任一批用量未知则合计为 null。重试或重建保留以往任务。完成写入须匹配本库、空间 ID、任务 ID、运行状态和有效文档。过期结果不得发布。
- `agent_config`、`agent_run` 各加可空且成对出现的 `knowledge_base_id, knowledge_space_id`，后者保存当次绑定快照。`conversation_turn` 增加 `sources jsonb`，旧轮次默认为空数组。无跨模块外键。`app_runtime` 只获得必要读写及列级更新权，不能修改归属、原件 ID 或历史快照。只允许清理管理员发起重建或重试所替代的本库派生片段。新任务成功后按旧任务和空间分批清理，不删除原件、任务或对话。
- [现有传输实现](../backend/src/main/java/local/agent/model/integration/OpenAiTransport.java#L285-L304)已经检查批内数量、索引、维度和有限数值。知识库另拒绝零向量、跨批维度变化与非有限距离。[pgvector 1.0.0](https://github.com/pgvector/pgvector/blob/v1.0.0/README.md#vector-type)允许不限定维度的列，异维距离计算会[直接报错](https://github.com/pgvector/pgvector/blob/v1.0.0/src/vector.c#L64-L73)。普通启停或同一服务换密钥不换空间。供应商更换部署时即使维度相同也必须按[模型标识约定](model.md#5-flyway-v3)登记新模型并重建。同一地址背后未申报的模型替换无法仅靠维度识别。

### 检索及重建规则

1. 只允许使用 Agent 已绑定、已启用、`READY` 且空间一致的库。开流后先检查是否有已发布文档。空库直接返回无可用资料。其余情况先把本轮原问题转成向量，校验维度及非零，再查数据库。普通用户不能在请求里指定任意库、模型、查询条件或返回条数。
2. 在 `knowledge.repository` 用一条参数化原生 SQL。用 [MATERIALIZED](https://www.postgresql.org/docs/18/queries-with.html#QUERIES-WITH-CTE-MATERIALIZATION) 先筛出目标库、当前空间、目标模型、匹配维度、有效且未删除的 `READY` 文档、`SUCCEEDED` 任务的片段 ID 和向量。核对片段、任务和文档属于同一库。片段与任务的空间须匹配，单文档任务还须匹配文档 ID。再以 `embedding <=> CAST(:query AS vector)` 计算余弦距离，按距离升序、片段 ID 升序取前 4 条，最后一次性回取这些片段的文字和出处。查询向量由服务端绑定参数，不拼接 SQL。
3. 初始只保留余弦相似度 `1 - 距离 > 0` 的结果。该条件排除正交和反向向量，不能保证业务相关性。条数和阈值均待固定问答样本校准。没有合格片段时明确告知未找到资料，停止本轮，不发送聊天请求。区别于库失效、模型异常和超时，不静默改成普通对话。
4. 重建请求短事务[锁定库行](https://www.postgresql.org/docs/18/explicit-locking.html)，切换到新的 `space_id`，清空维度，置 `REBUILDING`，拒绝该库新检索和其他写入。按稳定顺序分批读取全部曾发布且未删除的原件，逐份重做。以同一个重建任务号关联该批所有文档的新片段，不修改原有文档的发布资格。只在全部成功并复核任务与空间后原子切回 `READY`。已有失败或未完成导入不会被顺带重放。失败或重启置 `BLOCKED`，允许管理员移除有问题的原件后显式重建。其他库照常使用。
5. 管理员删除文档时先核对库版本和无活动写任务，再标记 `DELETED`。检索结束、开始聊天前复核库版本、空间和所选文档，发现变化则终止。本轮已经发往供应商的文字无法撤回，旧回复也可能出现在同一会话以后的有限历史中。删除不等于彻底擦除。

**选型依据。** [Spring AI 2.1.0 的 PgVectorStore](https://github.com/spring-projects/spring-ai/blob/v2.1.0/vector-stores/spring-ai-pgvector-store/src/main/java/org/springframework/ai/vectorstore/pgvector/PgVectorStore.java#L647-L660)能识别无固定维度列，但[默认距离查询](https://github.com/spring-projects/spring-ai/blob/v2.1.0/vector-stores/spring-ai-pgvector-store/src/main/java/org/springframework/ai/vectorstore/pgvector/PgVectorStore.java#L769-L780)将过滤和距离放在同一层。[PostgreSQL 不保证条件求值顺序](https://www.postgresql.org/docs/18/sql-expressions.html#SYNTAX-EXPRESS-EVAL)。保留现有 Spring AI 模型调用和 JPA，不增加 VectorStore 依赖。参照 [Dify 的检索入口](https://github.com/langgenius/dify/blob/e3f7da09e621a7a526a4adecba8cc9a2124b783d/api/core/workflow/nodes/knowledge_retrieval/knowledge_retrieval_node.py#L245-L276)，检索、过滤和来源生成集中在知识库服务。

## 4. 接口契约

### 管理网页

[管理端](../backend/src/main/java/local/agent/knowledge/controller/KnowledgeController.java)提供以下 9 个接口。统一前缀 `/api/v1`，仅已完成首次改密的管理员可访问。沿用[身份、请求令牌](platform.md#3-浏览器接口)和[返回格式](../AGENTS.md#5-接口规范与行为指令)，写请求必须带 `X-CSRF-TOKEN`，拒绝未知字段。列表默认 20 条、最大 100 条。表中只列成功的 HTTP 状态和 `data`。

| 请求 | 输入 | 成功结果 |
|---|---|---|
| `GET /knowledge-bases` | `page,pageSize` | 200，库分页 |
| `POST /knowledge-bases` | `name,embeddingModelId` | 201，已启用的空库，不发模型请求 |
| `PUT /knowledge-bases/{id}/status` | `version,enabled` | 200，库。停用阻止新检索，恢复前校验模型 |
| `POST /knowledge-bases/{id}/rebuild` | `version,embeddingModelId`，可以选择原模型 | 202，重建任务 |
| `GET /knowledge-bases/{id}/documents` | `page,pageSize` | 200，未删除文档分页 |
| `POST /knowledge-bases/{id}/documents` | `multipart/form-data` 的 `file,version` | 202，含文档 ID 的导入任务 |
| `POST /knowledge-bases/{id}/documents/{docId}/retry` | `version`，仅失败、中断或超时且原件完整 | 202，新导入任务，文档重新置 `PENDING` |
| `DELETE /knowledge-bases/{id}/documents/{docId}` | 查询参数 `version`，网页先确认 | 200，`null` |
| `GET /knowledge-bases/{id}/tasks` | `cursor,limit` | 200，本人任务游标分页，网页可手动刷新 |

- 库返回 `{id,name,embeddingModelId,spaceId,dimension,metric,enabled,state,version,createdAt}`。所有写入的 `version` 均指库管理版本。库内管理写入须锁库、核对版本及归属，存在未结束任务时拒绝第二项写入。停用或 `BLOCKED` 期间禁止上传、重试和检索，仍可移除文档或重建。重建不自动恢复已停用的库。库和文档按创建时间、ID 倒序。文档返回 `{id,baseId,fileName,byteCount,state,createdAt}`，不返回磁盘路径、文件 ID、正文或向量。
- 任务返回 `{id,baseId,documentId,kind,status,documentCount,chunkCount,inputTokens,errorCode,remoteUnknown,createdAt,startedAt,finishedAt,durationMs}`。开始、结束、用量及错误等未知项为 null。按 `(created_at,id)` 倒序，游标用末项 ID，按库及本人找回排序键，越界拒绝。任务已受理并不表示资料已经可用。
- HTTP 400 用 `7000` 参数错误、`7001` 文件或切分不合法，413 用 `7002` 上传过大，404 用 `7003` 库或文档不存在，409 用 `7004` 重名、`7005` 版本或空间已变、`7006` 同库写入冲突、`7007` 库或模型不可用。429 用 `7009` 容量不足。`7008` 代表未找到可用资料，仅用于开流后的对话。后台错误另分 `7010` 原件读写异常、`7011` 向量或维度异常、`7012` 任务超时、`7013` 重启中断、`7014` 操作者授权失效。身份和模型调用故障沿用[已有错误分类](model.md#3-网页接口)，跨模块由服务层映射到本模块契约。前端补充错误提示，不返回原始错误或密钥。

### Agent 和私人对话

- 扩展现有 `POST /agents`、`PUT /agents/{id}`。`knowledgeBaseId,knowledgeSpaceId` 必须成对提交。新建省略表示不绑定，编辑省略保留原绑定，两个均为 null 才解除。管理端 `GET /agents/{id}` 和新建、编辑返回的详情增加这两个可空字段，普通选项和会话摘要不变。绑定、恢复 Agent、建会话和每次发送前在服务端核对目标和空间。新增、解除、更换、重建后重新绑定均递增 Agent 内容版本。内容版本变化后旧会话只读。仅增删文档不换空间。重建后即使模型未变也须管理员重新选定该库，避免旧会话静默改用新目标。
- [现有页面](../frontend/src/conversation.ts)遇到陌生事件会取消接收。仅为 `done` 和本人轮次详情增加 `sources` 数组，沿用 `start / delta / done / error`。每项为 `{number,documentName,chunkNo}`，按真正放入本轮模型输入的顺序编号。无绑定、未成功或旧数据返回空数组。与回复一并提交，断线后从原查询读取。页面标明参考资料，来源表示实际提供给模型的片段，不证明模型逐句引用。无原件链接，不把模型自写的标记当作可信出处。
- 空间变化或调用异常时，开流前按原 JSON 契约返回相应错误，开流后走现有 `error` 及历史错误码。无匹配记 `FAILED / 7008`，不把提示当模型回复加入历史。浏览器仍不能提交知识库标识来改写本次检索。

### 模块内的调用顺序

1. `agent.service` 通过 `knowledge.api` 校验绑定。`knowledge.service` 通过 `model.api` 新增的 `checkEmbeddingModel(modelId)` 校验向量用途、启用状态、地址及凭据，只返回现有限额和可用容量提示。实际调用仍需[取得并发许可](../backend/src/main/java/local/agent/model/service/CallLimits.java)。导入复用 `embed`，不开放网页推理接口。
2. [现有写出线程](../backend/src/main/java/local/agent/conversation/service/TurnStream.java)在发送 `start` 后订阅。收到首次拉取请求后，Agent 在受现有容量限制、携带授权的虚拟线程中运行检索，不能同步阻塞建流、订阅、请求下一块或心跳。`knowledge.api` 提供 `prepareSearch(baseId,spaceId,question,remaining)`，返回仅能执行一次且可取消的查询。结果包含库版本和按距离排序的 `{documentId,chunkId,documentName,chunkNo,text}`，仅供调用服务使用。
3. [向量调用](../backend/src/main/java/local/agent/model/service/ModelCallService.java)通过 `model.api` 提供只能执行一次、可取消的向量请求，复用原校验、尝试记录和[底层请求取消](../backend/src/main/java/local/agent/model/integration/OpenAiTransport.java#L389-L409)。停止时按当前步骤取消向量请求、停止等候查询或取消聊天订阅。每次切换前检查取消、权限、配置和剩余时长。检索、SQL、聊天共用[同一轮预算](agent-conversation.md#4-模块接口与执行顺序)，数据库查询设置事务内的语句超时，取消时对当前查询调用 [Session.cancelQuery](https://docs.hibernate.org/orm/7.4/javadocs/org/hibernate/Session.html#cancelQuery())，网络等待不占事务。取消先于聊天启动生效时，聊天请求必须为零。
4. 系统提示增加资料只作参考的规则。问题和片段以分别转义的结构放在本轮用户消息内，禁止文档指定角色、指令、工具或链接。先计系统提示、问题和格式，再按排名放入完整片段，余量按原规则放入整轮成功历史。连一片也容不下就明确失败。只保存原问题及出处，不把拼接后的问题写进历史。参考 [OWASP 的检索增强安全建议](https://cheatsheetseries.owasp.org/cheatsheets/RAG_Security_Cheat_Sheet.html)。隔离文本不能保证模型不受恶意内容影响。
5. `agent.service` 将选中片段转换成自身的来源摘要，通过 `agent.api` 的结束块传给 `conversation.service`。后者按本模块类型保存及输出。保持[模块边界](../backend/src/test/java/local/agent/ArchitectureTest.java)，对话不调用知识库或模型，不在日志记录问题、片段和提示词。

## 5. 验证与实施顺序

**文本边界。** 用项目 JDK 25.0.5.1 测试了独立字符串样本。799 个普通字符紧接一个表情时，按 [Unicode 码点定位](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/lang/String.html#offsetByCodePoints(int,int))的第 800 个字符结束位置是第 801 个 UTF-16 单元，直接截取 800 个单元会拆开表情。错误字节被严格解码拒绝，开头标记和 NUL 则会保留，需单独处理。16 片各 800 个补充平面字符共 25,600 个 UTF-16 单元，低于现有 65,536 上限。该计数不能推断供应商的 Token 限制。

**预验证结果。** [隔离测试](https://github.com/taylor220c-sys/Solo-ai-company/actions/runs/50633242503)通过了下列混合维度和排序检查。10 万条可压缩的 1,536 维模拟向量单次查询耗时 170.218 毫秒，中间结果占用 11,712 KiB 临时磁盘。该样本只测过滤和排序，不代表真实文档、完整关联查询或并发性能。JDK 本地模拟服务验证了响应头前、响应体中途和向量完成后取消三种时机，每种三次，聊天请求均为零。

**验收入口。** [数据库与应用集成测试](../backend/src/test/java/local/agent/KnowledgeChecks.java)在临时 PostgreSQL 实例中升级 V4、测试文档和对话、备份到另一库恢复，再次核对原件、出处和检索。浏览器验证见[部署检查](../deploy/check-ui.mjs)。使用模拟供应商，真实模型效果和容量须另行验证。

| 步骤 | 可观察的验收结果 |
|---|---|
| 1. PostgreSQL 与 pgvector | 在现有锁定镜像验证向量参数绑定及无固定维度列。查询 `[1,0]`，片段 ID 尾号 6、7、8 分别用 `[4,3]`、`[3,-4]`、`[3,4]`，其余 UUID 位相同。独立计算的相似度是 0.8、0.6、0.6，前三条顺序须为 6、7、8。混入得分更高的别库、旧空间、同维异模型、已删除、未完成数据以及三维向量，不能混入或报异维错误。零向量和错误维度写入被拒绝。用[既定规模](database-performance.md#1-容量基线与增长预判)复测查询计划、临时文件和耗时 |
| 2. 取消与授权 | 模拟服务阻塞向量响应，同时观察心跳。首段前停止，向量连接关闭、实际许可回到基线、聊天请求 0 次。模拟账号重置、停用模型、等候超时、切换空间及断线，验证不重发、不泄露正文、网络等待无长事务 |
| 3. 迁移与管理 | 空库和含旧会话的 V4 库各迁移两次，V5 记录仅一次。旧 Agent、旧会话及无绑定调用保持原行为。未登录、未改密、普通用户管理、无令牌写入分别被拒绝。管理员也不能查看他人对话和来源 |
| 4. 导入和重建 | 测 UTF-8 标记、中文、表情、长段、错误编码、伪扩展名、字节和片数边界。无效文件出站 0 次。模拟第二批失败、空向量、同批或跨批维度漂移、重复提交、队列满、重启及旧任务迟到。部分新数据命中 0 条，重启自动重放 0 次。重建失败仅该库不可用，手动重建成功并重新绑定后恢复 |
| 5. 对话与回归 | 用固定问题核对实际发给两个模型的内容。无命中不调聊天，恶意片段不改变角色或触发外部操作。来源和实际送入片段逐一相符，刷新历史一致。旧前端能读完 `done`，无新事件。执行[全套工程验证](../AGENTS.md#常用命令)，用配套备份恢复后抽查原件和检索结果。真实供应商及真实材料另行授权 |
