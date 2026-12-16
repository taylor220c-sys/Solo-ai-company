# 第 1 阶段基础管理设计

账号初始化和密码重置见[部署说明](../README.md#账号管理)。本文记录第 1 阶段的权限、接口和验收条件。

## 1. 谁可以做什么

| 身份 | 允许的操作 | 边界 |
|---|---|---|
| 部署者 | 在部署主机上创建唯一管理员，为指定账号重置密码 | 需要主机操作权限。平台不提供远程初始化、代登录或网页重置密码入口 |
| 管理员 | 创建、查看、停用和恢复普通账号，维护团队配置 | 不能增加管理员、变更角色、删除账号或查看他人的私人内容 |
| 普通用户 | 登录、退出、修改自己的密码，使用获准的团队配置 | 不能查看账号列表或修改其他账号 |
| 两类登录用户 | 访问本人私人会话、附件和执行详情 | 其他用户无权访问，管理员也不例外 |

团队配置由相应模块在后续阶段管理。私人附件与团队知识库文档分开处理，知识库共享规则留到第 4 阶段。上述限制约束应用内访问，部署者对主机和备份的权限需另行保护。

## 2. 账号和登录流程

1. **首次部署。** 完成数据库迁移后，部署者通过 [Compose 一次性命令](https://docs.docker.com/reference/cli/docker/compose/run/)复用现有镜像。创建管理员时只允许空用户表，重复执行失败，不能覆盖密码。未创建管理员时不开放网页注册，仍可检查服务健康。
2. **发放账号。** 管理员在网页输入普通用户的登录名和临时密码，通过独立安全渠道交给本人。本机创建管理员或重置密码也使用临时密码，用[不回显的终端输入](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/io/Console.html#readPassword())，无可用交互终端时中止，不写入命令行、镜像、迁移或日志。重置保留原有角色、停用状态和数据。
3. **首次登录。** 临时密码默认 24 小时内有效。登录后只能查询当前身份、获取请求令牌、改密和退出。改密需验证当前密码，新密码不能与当前密码相同。成功后清除临时状态，注销当前会话，要求重新登录。过期后只能由部署者重置。
4. **撤销访问。** 登录时记录用户 ID 和账号版本。每次受保护请求按主键核对启用状态、版本和临时期限。停用、恢复、改密和重置均在同一短事务内更新账号并递增版本。已提交的变更从下一次请求生效，所有设备的旧会话失效，恢复账号也不能恢复旧会话。普通退出只注销当前会话。应用重启后重新登录。

采用现有 Spring Security 的[表单认证](https://docs.spring.io/spring-security/reference/servlet/authentication/passwords/form.html)和[服务端会话](https://docs.spring.io/spring-security/reference/servlet/authentication/session-management.html)。登录成功更换会话标识。浏览器仅以 Cookie 携带会话标识，设置 `HttpOnly` 和 `SameSite=Lax`。保留本机回环地址开发方式，团队联网使用须先启用 HTTPS 和 `Secure`。不将密码、密码哈希或用户实体放入会话。[会话安全依据](https://cheatsheetseries.owasp.org/cheatsheets/Session_Management_Cheat_Sheet.html)

密码按 Unicode 码点计，限制为 15–128 个字符，保留空格，不截断。使用现有 [Spring Security 密码编码器](https://docs.spring.io/spring-security/reference/features/authentication/password-storage.html)，每次生成独立的 16 字节随机盐，采用 [PBKDF2-HMAC-SHA256，60 万次起](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html#pbkdf2)。哈希带参数版本标识，升级后须能验证旧密码。按账号限制连续失败次数，同时限制全局密码计算并发。限流记录只保存在单实例内，限制数量并到期释放。临时密码期限、会话超时、密码计算和限流参数放入应用配置。[长度依据](https://pages.nist.gov/800-63-4/sp800-63b.html) · [登录限流](https://cheatsheetseries.owasp.org/cheatsheets/Authentication_Cheat_Sheet.html#login-throttling)

## 3. 浏览器接口

统一前缀 `/api/v1`。按 [AGENTS.md 第 5 节](../AGENTS.md#5-接口规范与行为指令)返回 JSON，下表只列成功时的 `data`。登录用表单编码，其余有请求体的接口用 JSON。登录、改密和创建账号的密码只允许出现在请求体。响应禁止缓存。

| 请求 | 调用权限和输入 | 成功结果 |
|---|---|---|
| `GET /csrf-tokens/current` | 允许匿名 | 200，`{token}`，用于验证写请求来自当前会话 |
| `POST /sessions` | 未登录，`username, password` | 200，当前身份。已登录时拒绝切换账号 |
| `GET /sessions/current` | 已登录 | 200，当前身份 |
| `DELETE /sessions/current` | 已登录 | 200，`null`，注销当前会话 |
| `POST /users/current/change-password` | 已登录，`currentPassword, newPassword` | 200，`null`，所有旧会话失效 |
| `GET /users` | 已完成改密的管理员，`page, pageSize` | 200，普通账号分页，按 `created_at DESC, id DESC` 排序 |
| `POST /users` | 已完成改密的管理员，`username, initialPassword` | 201，新建且启用的普通账号 |
| `PUT /users/{id}/status` | 已完成改密的管理员，`enabled` 为布尔值 | 200，更新后的普通账号。状态相同不重复更新 |

- 当前身份为 `{id, username, role, mustChangePassword}`。普通账号条目另含 `enabled, createdAt`。ID 使用 UUID 字符串，时间使用带时区的 ISO 8601。登录名限 3–32 位英文字母、数字、下划线和短横线，统一转小写后查询和判重。网页创建时拒绝客户端传入角色、ID 或启用状态。
- 浏览器初次加载、登录成功、改密成功和退出后获取新的[跨站请求防护令牌](https://docs.spring.io/spring-security/reference/servlet/exploits/csrf.html)，只保存在页面内存中。所有写请求含登录、退出都带 `X-CSRF-TOKEN`。令牌失效时提示重试，不自动重发写请求。开发时在 [Vite](../frontend/vite.config.ts) 增加同源 `/api/v1/` 代理，保留健康检查代理。
- [安全过滤器](../backend/src/main/java/local/agent/platform/SecurityConfiguration.java)和控制器的错误均返回 `Result`，不重定向。写请求先校验令牌，缺失或失效返回 403。通过该检查后再区分未登录和权限不足。未声明的路径保持拒绝，首页、静态资源和健康检查保持原响应。

| HTTP | 业务码和条件 |
|---|---|
| 400 | `1000` 参数、分页或新密码不合规，`1001` 改密时当前密码错误 |
| 401 | `1002` 受保护接口无有效会话，`1003` 登录失败。不存在、密码错误、停用、临时密码过期使用相同提示 |
| 403 | `1004` 权限不足或尝试修改管理员状态，`1005` 必须先改密，`1006` 请求令牌无效 |
| 404 | `1007` 管理员操作的目标账号不存在。普通用户在查询目标前即拒绝 |
| 409 | `1008` 登录名重复，`1009` 账号已被并发修改，`1010` 已登录时再次登录 |
| 429 / 500 | `1011` 请求过多，`1099` 未预期的服务错误。均不返回内部错误正文 |

## 4. 持久化及文件边界

只新增 `platform_user`，由 [Flyway V2](../backend/src/main/resources/db/migration/V2__platform_user.sql) 创建。[V1](../backend/src/main/resources/db/migration/V1__enable_pgvector.sql) 保持不变。下面只允许临时密码截止时间为空。

| 列 | PostgreSQL 类型与约束 |
|---|---|
| `id` | `uuid` 主键，应用生成 |
| `username` | `varchar(32)` 唯一，检查小写格式和长度 |
| `role` | `text`，仅 `ADMIN` 或 `USER`，默认 `USER` |
| `enabled` | `boolean`，默认真，数据库约束禁止管理员被停用 |
| `password_hash` | `text`，保存带版本标识的密码哈希 |
| `temporary_until` | `timestamptz`，非空表示必须改密，到期也不自动清空 |
| `version` | `bigint`，非负，初始 0，兼作会话失效和并发更新检查 |
| `created_at` | `timestamptz`，创建后不变 |

仅对 `role = 'ADMIN'` 的行在 `role` 上建立[部分唯一索引](https://www.postgresql.org/docs/18/indexes-partial.html)，并发初始化最多成功一次。两种角色固定，不设角色关系表。账号列表不读取密码哈希。更新按 ID 和读取到的版本限定，影响 0 行时重新判断状态，禁止覆盖新值。密码计算在事务外完成。

[现有初始化脚本](../deploy/init-runtime.sh)只授予运行账号使用目标模式的权限。V2 显式授予 `app_runtime` 查询、[按列插入和更新](https://www.postgresql.org/docs/18/sql-grant.html)的权限。网页创建省略 `role` 列，使用数据库默认值。仅允许更新密码哈希、临时期限、启用状态和版本，禁止修改角色、删除用户或写迁移历史。管理员初始化使用现有迁移容器的受控身份，显式指定本机账号操作模式，不启动 Web 或自动重跑迁移。日常应用不持有迁移凭据。

文件只交付本地目录读写能力。以服务端生成的 UUID 作为唯一文件名，根目录来自配置，不使用原始文件名、客户端路径或可变子目录。新建时禁止覆盖，打开文件时[不跟随符号链接](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/nio/file/LinkOption.html#NOFOLLOW_LINKS)。文件归属和访问权由所属业务模块的服务层判断，授权通过后才调用 `platform.api`。本阶段不设通用文件表或任意路径下载接口。

## 5. 实现顺序与验收

验收覆盖[终端及网页操作](../deploy/check-ui.mjs)、[集成测试](../backend/src/test/java/local/agent/ApplicationIntegrationTest.java)和[模块边界检查](../backend/src/test/java/local/agent/ArchitectureTest.java)。

| 顺序 | 操作与预期 |
|---|---|
| 1. 迁移及本机账号命令 | 空库和已有 V1 的库均能升级，连续迁移两次仅一条 V2 成功记录。并发创建管理员只成功一次。运行账号创建普通用户成功，指定管理员角色、删账号、改迁移记录均失败 |
| 2. 登录及改密 | 未登录查询本人身份返回 401，无令牌写入返回 403。登录后旧令牌失效。临时密码只能进入改密流程，到期会话也失效。两端同时改密至多一次成功。退出只影响本次登录，重启清空全部会话。将测试限额设为连续失败 3 次，第 4 次返回 429，冷却期后正确密码可登录 |
| 3. 账号权限及页面 | 一名管理员创建甲乙两人。甲查询列表、停用乙均返回 403，乙的数据不变。管理员停用再恢复甲，甲的旧会话始终不可用。重置停用账号不能恢复其访问权。登录页、改密页、账号列表及退出流程均用实际接口验证 |
| 4. 私人数据和文件 | 在测试夹具中仅甲可读其文件，乙和管理员均被拒绝且未打开文件。临时目录验证正常读写、重复创建、非法路径和符号链接。具体会话、附件及执行详情接口由对应业务阶段再做跨用户验证 |
| 5. 回归 | 用测试标记检查响应正文和日志无密码、哈希及会话标识泄漏。执行 [工程验证命令](../AGENTS.md#常用命令)，确认默认账号未生成，未开放路径仍为 403，Compose 常驻服务仍只有应用和数据库 |
