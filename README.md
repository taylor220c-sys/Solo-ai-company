# Solo-ai-company

面向团队内网的小型 AI Agent 开发平台。当前支持登录、改密、普通账号管理、OpenAI 兼容模型管理、单 Agent 配置和私人流式对话。

[自动验证记录](https://github.com/taylor220c-sys/Solo-ai-company/actions/workflows/ci.yml) · [开发约束](AGENTS.md) · [审查与计划](docs/开发前审查与开发计划.md)

## 本地启动

需要可运行 Linux 容器的 Docker 和支持 `--wait` 的 Compose。首次在项目根目录将 `.env.example` 复制为 `.env`，为 `POSTGRES_PASSWORD` 和 `APP_DB_PASSWORD` 分别填入不同的随机密码。可使用密码管理器生成两串 48 位随机十六进制字符。`.env` 只在本地保存。

```sh
docker compose up -d --build --wait
docker compose ps -a
```

打开 [首页](http://127.0.0.1:8080/) 或 [健康检查](http://127.0.0.1:8080/actuator/health)。正常时健康接口返回 HTTP 200 和 `{"groups":["liveness","readiness"],"status":"UP"}`。若修改了 `APP_PORT`，请使用对应端口。默认只允许本机访问，数据库不映射主机端口。

- 首次启动会创建数据库运行账号。一次性迁移任务 `migrate` 成功退出后，常驻容器为 `app` 和 `db`。应用使用普通账号访问数据库。
- 启动失败时用 `docker compose logs --tail 100 db migrate app` 定位失败步骤。重新启动已有数据卷时沿用原密码。只改 `.env` 不会更新库中已有账户。
- 用 `docker compose down` 停止服务并保留数据库和文件卷。升级前备份并验证恢复。不要把删除卷作为排错步骤。

## 账号管理

首次部署没有默认登录账号。服务启动成功后，部署者在项目根目录的交互终端创建唯一管理员。可将 `admin` 换成自己的登录名。

```sh
docker compose run --rm --no-deps --pull never -e SPRING_PROFILES_ACTIVE=accounts migrate --account.action=init-admin --account.username=admin
```

按提示输入两次相同的临时密码（15–128 个字符），输入时不显示。密码不要写入命令行或配置文件。临时密码默认有效 24 小时。在[首页](http://127.0.0.1:8080/)登录后先改密，再用新密码登录。管理员可以在网页创建、停用和恢复普通账号。通过安全渠道把临时密码单独交给本人。

忘记密码或临时密码过期时，部署者将下方的 `alice` 换成目标登录名，执行命令并设置新的临时密码。重置会使旧登录失效，保留角色和停用状态。

```sh
docker compose run --rm --no-deps --pull never -e SPRING_PROFILES_ACTIVE=accounts migrate --account.action=reset-password --account.username=alice
```

团队联网使用前须为访问入口配置 HTTPS，将 `.env` 中的 `SESSION_COOKIE_SECURE` 设为 `true` 并重新执行启动命令。保留应用端口的本机绑定。详见[权限及登录规则](docs/platform.md)。

## 模型管理

默认不允许连接任何模型服务。部署者先在 `.env` 中设置 `MODEL_ALLOWED_URLS`，填写用英文逗号分隔的完整 API 根地址，例如 `https://api.openai.com/v1`。已有内网模型服务使用应用容器能访问的私有 IP、明确端口和路径。仅受信内网的无密钥服务可用 HTTP。不要填入密码、查询参数或聊天接口的完整路径。

使用供应商密钥时，还需在仓库之外准备一个含 32 个随机字节的主密钥文件。下列 Linux 示例仅供首次配置，使用默认的容器用户映射。请把生成的绝对路径填入 `.env` 的 `MODEL_KEY_FILE`，单独安全备份该文件。密钥内容不要放入 `.env`、Git 或构建目录。

```sh
key=$(mktemp "$HOME/solo-model-key.XXXXXXXX") &&
  openssl rand -out "$key" 32 &&
  chmod 0400 "$key" &&
  sudo chown 10001:10001 "$key" &&
  printf '%s\n' "$key"
```

带密钥的部署每次启动或更新都使用以下命令。仅使用无密钥的内网服务时，沿用上面的默认启动命令即可。

```sh
docker compose -f compose.yml -f compose.models.yml up -d --build --wait
```

管理员在「模型管理」中添加获准的连接，登记上游模型标识和用途。保存时不发起请求。「测试连接」会发送固定的短文本，可能产生费用。更换供应商密钥请使用页面上的「更换密钥」。恢复已有数据时必须配套使用原主密钥，重新生成文件无法解密历史凭据。详见[模型管理设计](docs/model.md)。

## Agent 与对话

管理员在「Agent 管理」选择已启用的聊天模型，填写名称和系统提示词。请勿将密码或密钥写入提示词。保存配置不会调用模型。

在「对话」选择 Agent 并新建会话。发送问题会将输入和有限的历史发往对应模型服务，可能产生费用。点击「停止生成」后用「刷新记录」核对结果，远端可能仍在处理。服务端发现断开时会保存已接收的部分，突然断电只能保留已提交内容。管理员也只能查看本人的会话。更换模型或修改提示词后，旧会话保留供查看，请新建会话继续使用。

升级前备份数据库、文件和独立主密钥。现有迁移命令会自动应用 V4。反向代理须关闭事件流缓冲。接口和取消规则见[单 Agent 与对话设计](docs/agent-conversation.md)。

## 开发验证

本地构建使用 JDK 25、Node 24.19.0 和 npm 11.17.0。Maven 由仓库自带的 Wrapper 下载校验，Linux 需要 `unzip`。执行 [AGENTS.md 中的命令](AGENTS.md#常用命令)进行验证。

后端测试通过 Testcontainers 启动真实 PostgreSQL 和 pgvector。只检查模块边界时可在 `backend/` 运行 `./mvnw -Dtest=ArchitectureTest test`。这一步不覆盖数据库和部署。

部署验收脚本需要 Bash、OpenSSL 和 curl。它使用随机项目名、临时密码和本机随机端口，退出时清理本次测试创建的容器和卷。GitHub Actions 在公开仓库的标准 Ubuntu 运行器上额外用交互终端和 Chrome 检查账号、模型、Agent 管理及流式对话。模型调用只发往测试环境的临时模拟服务，无需真实密钥。工作流不发布镜像或 Release。
