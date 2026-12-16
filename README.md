# Solo-ai-company

面向团队内网的小型 AI Agent 开发平台。当前只交付工程骨架。首页显示实时服务状态，尚未接入模型或实现业务功能。

[自动验证记录](https://github.com/taylor220c-sys/Solo-ai-company/actions/workflows/ci.yml) · [开发约束](AGENTS.md) · [审查与计划](docs/开发前审查与开发计划.md)

## 本地启动

需要可运行 Linux 容器的 Docker 和支持 `--wait` 的 Compose。首次在项目根目录将 `.env.example` 复制为 `.env`，为 `POSTGRES_PASSWORD` 和 `APP_DB_PASSWORD` 分别填入不同的随机密码。可使用密码管理器生成两串 48 位随机十六进制字符。`.env` 只在本地保存。

```sh
docker compose up -d --build --wait
docker compose ps -a
```

打开 [首页](http://127.0.0.1:8080/) 或 [健康检查](http://127.0.0.1:8080/actuator/health)。正常时健康接口返回 HTTP 200 和 `{"groups":["liveness","readiness"],"status":"UP"}`。若修改了 `APP_PORT`，请使用对应端口。默认只允许本机访问，数据库不映射主机端口。

- 首次启动会创建普通运行账户。一次性迁移任务 `migrate` 成功退出后，常驻容器为 `app` 和 `db`。应用使用普通账户访问数据库。
- 启动失败时用 `docker compose logs --tail 100 db migrate app` 定位失败步骤。重新启动已有数据卷时沿用原密码。只改 `.env` 不会更新库中已有账户。
- 用 `docker compose down` 停止服务并保留数据库和文件卷。升级前备份并验证恢复。不要把删除卷作为排错步骤。

## 开发验证

本地构建使用 JDK 25、Node 24.19.0 和 npm 11.17.0。Maven 由仓库自带的 Wrapper 下载校验，Linux 需要 `unzip`。执行 [AGENTS.md 中的命令](AGENTS.md#常用命令)进行验证。

后端测试通过 Testcontainers 启动真实 PostgreSQL 和 pgvector。只检查模块边界时可在 `backend/` 运行 `./mvnw -Dtest=ArchitectureTest test`。这一步不覆盖数据库和部署。

部署验收脚本需要 Bash、OpenSSL 和 curl。它使用随机项目名、临时密码和本机随机端口，退出时清理本次测试创建的容器和卷。GitHub Actions 在公开仓库的标准 Ubuntu 运行器上执行检查，不发布镜像或 Release。
