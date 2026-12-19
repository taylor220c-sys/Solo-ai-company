# 第 2 阶段模型管理设计

**方案已确认，已实现管理接口和模型调用。** 部署见[配置说明](../README.md#模型管理)。自动验收使用本地模拟服务，尚未进行真实供应商联调。

## 1. 范围与选择

管理员添加团队连接，在连接下填写供应商提供的模型标识，选择聊天或向量用途，按需测试、停用、恢复或更换密钥。首版不自动发现模型，不做通用代理、聊天页面或知识库入库。管理员看不到其他人的提示词、结果及执行详情，沿用[现有权限边界](platform.md#1-谁可以做什么)。

| 确认项 | 采用方案 | 备选方案与代价 |
|---|---|---|
| 接入范围 | 先接一种 OpenAI 兼容协议，支持多条连接。先模拟，再用一个获准的云端或已有本地服务验证聊天、流式和向量 | 同时接第二家原生客户端，需另批依赖、凭据、调用预算，独立验证协议与取消行为 |
| 客户端 | 在 `model.integration` 使用 Spring AI，并注入可控制网络行为的官方 Java 客户端。使用下列两个直接依赖，无新服务 | 只加 Spring AI 的 OpenAI 模块。依赖少一项，但默认实现无法直接关闭自动跳转。若实测不能满足出站和重试要求，须停在验证阶段 |
| 凭据与数据 | 一个连接一份加密凭据。连接、模型、调用尝试共三张表，无需单独维护凭据关联 | 将凭据单独建表，可让多个连接共用，但增加授权、轮换和失效处理，当前无此需求 |
| 管理方式 | 管理员在网页创建连接和模型。部署者限定可访问的地址并保管主密钥 | 全部连接和密钥由部署者在主机配置，网页只选连接。少做凭据接口，但增改连接都需部署者参与 |

**依赖依据。** 使用 [`org.springframework.ai:spring-ai-openai:2.1.0`](https://repo.maven.apache.org/maven2/org/springframework/ai/spring-ai-openai/2.1.0/spring-ai-openai-2.1.0.pom) 和 [`com.openai:openai-java-client-okhttp:4.101.0`](https://repo.maven.apache.org/maven2/com/openai/openai-java-client-okhttp/4.101.0/openai-java-client-okhttp-4.101.0.pom)。已核对两个正式发布清单，均引用 `openai-java-core 4.101.0` 与 `okhttp 4.12.0`。[核心库](https://repo.maven.apache.org/maven2/com/openai/openai-java-core/4.101.0/openai-java-core-4.101.0.pom)还间接引入 Jackson 2 和 Kotlin 运行库。隔离构建中 SDK 使用 Jackson 2.21.8，应用 MVC 继续使用 Jackson 3.1.8。保留现有 Web 服务端及前端依赖，不引入自动配置 Starter。

**为什么要先验证客户端。** [Spring AI 默认重试 3 次](https://github.com/spring-projects/spring-ai/blob/v2.1.0/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/AbstractOpenAiOptions.java#L32-L40)，[默认传输还允许连接恢复](https://github.com/spring-projects/spring-ai/blob/v2.1.0/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/http/okhttp/SpringAiOpenAiHttpClient.java#L531-L550)。使用[官方客户端的配置入口](https://github.com/openai/openai-java/blob/v4.101.0/openai-java-client-okhttp/src/main/kotlin/com/openai/client/okhttp/OpenAIOkHttpClient.kt#L72-L125)关闭自动跳转与底层连接重发，SDK 设 `maxRetries(0)`。注入自有网络客户端时在该客户端配置跳转，不能同时用两处开关。[OkHttp 仍有特定 503 后续请求分支](https://github.com/square/okhttp/blob/parent-4.12.0/okhttp/src/main/kotlin/okhttp3/internal/http/RetryAndFollowUpInterceptor.kt#L215-L250)，必须实测每次尝试实际只发送一次。

## 2. 地址与密钥

1. 部署者按完整 API 根地址列出获准目标，默认空。管理员填写的地址必须与其中一项完全匹配，保存后不可修改。根地址包含服务实际要求的路径，如 `/v1`。固定追加 [`/chat/completions`](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create) 或 [`/embeddings`](https://developers.openai.com/api/reference/resources/embeddings/methods/create)。拒绝内嵌账号、查询串、片段、路径穿越和重定向。公网须 HTTPS 并校验证书，在建立连接时校验实际解析地址，拒绝回环、内网和链路本地等非公网地址。已有内网服务单独列明目标 IP、端口和路径，明文 HTTP 只允许受信内网的无密钥服务。[出站请求防护依据](https://cheatsheetseries.owasp.org/cheatsheets/Server_Side_Request_Forgery_Prevention_Cheat_Sheet.html)
2. 每个连接显式选择 `BEARER` 或 `NONE`。前者只允许 HTTPS，后者限批准的内网服务，禁止发送认证头。地址和密钥不取自客户端默认环境变量，避免[空值触发环境回退](https://github.com/spring-projects/spring-ai/blob/v2.1.0/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/setup/OpenAiSetup.java#L89-L147)。请求体只在创建或替换时接收密钥，不回显、不放浏览器持久存储，不记录请求体、请求头、密文或上游错误原文。
3. 部署者用安全随机数生成 32 字节主密钥，存入仓库外的受限文件并独立备份。采用[可选 Compose 配置](https://docs.docker.com/compose/how-tos/multiple-compose-files/merge/)，通过 [Compose secrets](https://docs.docker.com/compose/how-tos/use-secrets/) 只读挂给 `app`。原有账号、迁移、健康检查及无密钥服务不要求此文件。缺失、格式错误或已有密文无法验证时，阻止带密钥的配置写入及调用，禁止自动生成替代密钥或退回匿名访问。
4. 使用 [JDK 25 内置 AES-256-GCM](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/javax/crypto/Cipher.html)。每次加密生成新的 12 字节随机数，同一主密钥禁止重用。密文附带 128 位校验标签，额外认证数据绑定格式版本、连接 UUID 和规范化地址。备份恢复时先核对配套主密钥。更换主密钥需停写、备份、用旧钥解密后以新钥重新加密，核对后再切换。首版不提供在线主密钥轮换。[密钥分离依据](https://cheatsheetseries.owasp.org/cheatsheets/Cryptographic_Storage_Cheat_Sheet.html#separation-of-keys-and-data)
5. 更换供应商密钥仅影响该连接。旧版本在途请求不迁移，新请求重新读取配置，重试前检查版本，已变化则结束。并发限制按连接 ID 计，轮换不重置。换地址、租户或模型部署时新建配置，旧密钥不得自动转发。停用阻止新调用和重试，不能代替在供应商处撤销密钥。

## 3. 网页接口

以下均在 `/api/v1` 下，仅完成首次改密的管理员可用。[会话检查](../backend/src/main/java/local/agent/platform/SecurityConfiguration.java)按方法和路径逐项放行，写请求校验现有令牌。服务层再次校验身份。沿用 [JSON 及分页约定](../AGENTS.md#5-接口规范与行为指令)。下表只列成功时的 `data`，创建返回 HTTP 201，其余成功返回 200。

| 请求 | 输入 | 返回 |
|---|---|---|
| `GET /model-providers` | `page, pageSize` | 连接分页 |
| `POST /model-providers` | `name, baseUrl, authType`。BEARER 必填 `apiKey`，NONE 禁传 | 连接 |
| `PUT /model-providers/{id}/credential` | `version, apiKey`，仅替换 BEARER 密钥 | 连接 |
| `PUT /model-providers/{id}/status` | `version, enabled` | 连接 |
| `GET /models` | `providerId, page, pageSize` | 指定连接下的模型分页 |
| `POST /models` | `providerId, remoteModel, kind` | 模型 |
| `PUT /models/{id}/status` | `version, enabled` | 模型 |
| `POST /models/{id}/test-connection` | `version, providerVersion`，不接收地址、密钥或自定义提示词 | `{requestId, durationMs, attempts, inputTokens, outputTokens, dimension}` |

- 连接返回 `{id,name,baseUrl,authType,hasCredential,enabled,version,createdAt}`。模型返回 `{id,providerId,remoteModel,kind,enabled,version,createdAt}`。列表按 `created_at DESC, id DESC` 排序，只查显示列。连接名去首尾空白后 1–64 个字符，模型标识 1–256 个字符，区分大小写。拒绝控制字符、未知字段和空密钥。限制请求体和密钥长度，启用敏感字段脱敏。两类配置创建后均启用，停用连接不改子模型状态。两级均启用才可调用。
- 页面按连接展示模型。保存不发外部请求。管理员手动测试前提示可能计费，显示目标和模型。聊天发送固定短文本，向量发送单条固定文本。只显示耗时、尝试次数和可得用量，向量再显示实测维度。未知或不适用的值返回 `null`。不开放任意推理或查看他人调用记录的接口。
- 身份、权限、请求令牌和分页错误复用[基础管理错误码](platform.md#3-浏览器接口)。模型错误按下表返回，不能被[现有全局异常处理](../backend/src/main/java/local/agent/platform/controller/AccountErrors.java)转为通用 500。用[限定作用范围的异常处理](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-controller/ann-advice.html)并验证优先级。

| HTTP | 业务码与含义 |
|---|---|
| 400 | `2000` 配置或地址不合法 |
| 404 | `2001` 目标不存在 |
| 409 | `2002` 重复，`2003` 版本已变，`2004` 已停用 |
| 429 | `2005` 本地并发已满，`2006` 供应商临时限流 |
| 503 | `2007` 主密钥不可用 |
| 502 | `2008` 供应商认证或权限失败，`2009` 配额不足，`2010` 模型、参数或响应无效，`2011` 上游故障，`2013` 连接中断且远端结果未知 |
| 504 | `2012` 超时，可能已处理时提示不要直接重发 |

## 4. 模块调用与执行

- 遵守[当前架构测试](../backend/src/test/java/local/agent/ArchitectureTest.java)。仅 `model.service` 调用 `platform.api`，通过 [CurrentUser](../backend/src/main/java/local/agent/platform/api/CurrentUser.java) 获取身份，返回已有 `UserIdentity`。控制器不引用平台内部会话类或跨模块引用 `Result`，以本模块响应类型满足相同 JSON 契约。操作者 ID 来自服务端，异步调用显式传递并重新授权。
- 供允许的模块调用的 `model.api` 仅使用本模块数据类型和 JDK 类型。单轮聊天输入模型 ID、有界消息、操作者与剩余时限，返回文本和可空用量。流式版本以 `Flow.Publisher` 传递增量、最终用量和结束状态，订阅取消向上游传播。向量输入模型 ID、有界文本批次和同样的调用上下文，按输入顺序返回向量、实测维度和用量。数量、索引、维度和有限数值校验失败则整批失败。流式传输须限制缓冲和总输出，慢读不得造成无界积压。此阶段不开放浏览器流接口，不自动执行工具。
- 在集成层给[聊天](https://github.com/spring-projects/spring-ai/blob/v2.1.0/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/OpenAiChatModel.java#L2098-L2119)和[向量](https://github.com/spring-projects/spring-ai/blob/v2.1.0/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/OpenAiEmbeddingModel.java#L353-L373)显式注入对应客户端。无密钥服务先验证[显式移除认证头](https://github.com/openai/openai-java/blob/v4.101.0/openai-java-core/src/main/kotlin/com/openai/core/ClientOptions.kt#L1014-L1032)的方式，不能借用真实密钥占位。每次逻辑调用固定连接和模型版本，不按模型名共享带凭据客户端。先验证按调用创建和关闭客户端的开销与资源释放，不引入缓存服务。
- 执行顺序为校验配置和期限、获取全局及连接和用户许可、短事务登记尝试、事务外请求、短事务写终态。[取消订阅会请求关闭响应](https://github.com/spring-projects/spring-ai/blob/v2.1.0/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/OpenAiChatModel.java#L389-L404)，只有本地传输确实结束才释放网络许可。按[架构第 3 节](architecture.md#3-外部调用处理)执行限额和时限，所有限值外置。服务层是唯一重试入口，每次重试重新检查配置、剩余时间及许可。退避不占许可。
- 只重试可确定的临时失败，含首次最多 3 次。按[供应商错误码](https://developers.openai.com/api/docs/guides/error-codes/)区分临时限流和永久额度问题，无法区分时不重试。响应超时且可能已执行、取消、已输出流内容、配置或认证失败均不自动重试。远端是否继续处理单独记录，不能承诺取消后停止计费。

## 5. Flyway V3

[V3 迁移](../backend/src/main/resources/db/migration/V3__model_management.sql)新增下列三张 `model` 表。每表含 `id uuid` 主键和 `created_at timestamptz`。除明确可空列，其余均非空。配置的 `version bigint` 从 0 开始，按 ID 和旧版本更新，变更后递增，重复设置相同状态不递增。无物理删除及级联。

| 表 | 字段和约束 | 查询与索引 |
|---|---|---|
| `model_provider` | `name varchar(64)` 唯一、`base_url text`、`auth_type text`、`enabled boolean`、`version`。凭据列 `key_format smallint, nonce bytea, ciphertext bytea` 仅 NONE 时全部为空。BEARER 时格式为 1、随机数长 12 字节、密文包含标签 | 按 ID 取单个连接，列表不读凭据。连接名唯一约束自带索引 |
| `model_config` | `provider_id uuid` 外键指向连接、`remote_model varchar(256)`、`kind text` 限 CHAT 或 EMBEDDING、`enabled boolean`、`version` | 唯一约束 `(provider_id, kind, remote_model)`。连接间允许同名模型，连接内按用途判重 |
| `model_call` | `request_id uuid, attempt smallint, owner_id uuid, model_id uuid, provider_version bigint, model_version bigint, streaming boolean, status text, remote_unknown boolean`。可空列为 `finished_at timestamptz, first_response_ms bigint, duration_ms bigint, input_tokens bigint, output_tokens bigint, error_code integer`。耗时及用量非负 | 每次尝试一行，`(request_id, attempt)` 唯一，`attempt >= 1`。仅 `model_id` 为模块内外键，用户 ID 无外键。按查询需要为重启核对建立仅含 RUNNING 行的部分索引 |

- 一次逻辑调用共享 `request_id`，尝试序号从 1 递增。测试结果返回本次总耗时和尝试数。用量按各次返回值分项求和，缺失的分项返回 `null`，不推测计费。调用记录不存输入输出、原始错误和密钥。开始为 RUNNING，按 ID 且仍在运行时一次性更新为 SUCCEEDED、FAILED、CANCELLED、TIMED_OUT 或 INTERRUPTED。重启将残留运行项标为中断且远端结果未知，不自动重发。无用量时保留空值。首版无按模型、用户浏览历史的查询，不预建相关复合索引。后续历史查询需按本人过滤和游标分页，参见[数据库设计](database-performance.md#4-分页实现)。
- 连接地址、模型归属、用途及上游模型标识创建后固定。向量使用方须记录实际维度和向量空间，不能仅凭同名或同维度复用。更换部署或不能确认向量空间未变时新建配置，按[向量规则](database-performance.md#5-pgvector-存储与检索)重建。单纯轮换同一服务的密钥不改变模型标识。
- [初始化脚本](../deploy/init-runtime.sh)只授予模式使用权。V3 对 `app_runtime` 显式授予所需查询和插入权，只允许更新状态、凭据、版本及调用终态相关列。禁止更新连接地址、模型归属和调用人，禁止删除及改迁移历史。[PostgreSQL 列权限](https://www.postgresql.org/docs/18/sql-grant.html) · [唯一索引](https://www.postgresql.org/docs/18/indexes-unique.html)

## 6. 实施顺序与验收

**验证范围。** 接入前以 JDK 25.0.5.1 和两项候选依赖进行隔离验证，模拟服务每轮收到 19 次预期请求。仅取消网络调度队列时曾漏掉已经返回响应头的流，现直接取消对应请求，等待传输结束。修正后重复验证了首包前和流中断开。回归见[传输测试](../backend/src/test/java/local/agent/model/integration/OpenAiTransportTest.java)、[调用测试](../backend/src/test/java/local/agent/model/service/ModelCallServiceTest.java)与[数据库及权限测试](../backend/src/test/java/local/agent/ApplicationIntegrationTest.java)。

| 顺序及交付 | 必须观察到的结果 |
|---|---|
| 1. 先验证两项依赖与传输 | 用 JDK 内置 HTTP 服务模拟两个连接和跳转目标。聊天、流式、向量都命中指定路径和模型。无密钥请求不含认证头。跳转目标收到 0 次请求。分别验证 SDK 单次调用收到 503 且 `Retry-After: 0`、连接中断时最多只发一次。出现额外重发、凭据泄露或取消无法生效时暂停接入 |
| 2. 迁移与密钥 | 空库和 V2 升级库各迁移两次，V3 只有一条成功记录。运行账号越权更新失败。两个连接使用同名模型，轮换其中一个只影响该连接。测并发替换仅一次成功、密文互换失败、缺钥阻断、备份配原钥可恢复，容器实测 UID 10001 可读且其他服务未挂载 |
| 3. 调用与记录 | 临时 429 两次后成功共 3 次，持续临时失败最多 3 次。401、403、永久额度不足、已输出后中断各 1 次。退避超过剩余预算不再发。测首包前取消、流中取消、连接和首包超时、空闲和总超时、慢读及连接占满。拒绝未知地址、非法解析地址和越权请求时上游收到 0 次请求。核对实际连接关闭、许可只归还一次、另一连接仍能调用、外部等待期间无数据库事务。记录归属、状态、用量、重启中断均与实测一致 |
| 4. 管理页面及回归 | 浏览器验证新增、测试、换钥、停用、恢复。未登录返回 401，普通账号、未改密账号和缺令牌写请求返回 403。拒绝时上游请求数为 0。用随机标记检查日志、响应、数据库明文、前端持久存储无密钥。运行[完整工程验证](../AGENTS.md#常用命令)，保留账号、架构和部署回归 |
| 5. 真实服务联调 | 经部署者指定目标和模型、确认数据与调用预算后，分别验证一次短聊天、流式及向量，单独验证流式取消。记录实际兼容项和限制。公共 CI 只用模拟服务和临时凭据。未获授权时标明真实联调待验收 |
