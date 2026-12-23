# 持续集成与发布包

## 自动检查

GitHub Actions 的 **Verify and package** 在推送到 `main`、`ci/**`、向 `main` 提交拉取请求时运行，也可从 Actions 页面手动触发。仅授予仓库内容读取权限。所有测试使用合成样本和临时存储，不需要华为云账号、SMTP 或 ORCID 凭据。

1. Java 17 执行 `mvn -B -ntp verify`。五个重点类分别检查 80% 行覆盖率。运行摘要另列整个 core 模块的 JUnit 行、分支和指令覆盖率。缺失报告会导致任务失败。
2. Node.js 24 按锁文件安装前端依赖，运行 Vue 类型检查及生产构建。
3. 在临时 MySQL 8 上连续运行两次 Flyway。启动五个 Spring Boot JAR 和独立的 Java 网关，检查 API、权限、治理、重试、统计和索引对账。无头浏览器分别测试生产构建与仅用于覆盖率的插桩构建。流水线保留单独的 JUnit 报告，另用 JaCoCo 合并七个 Java 模块的单元与联调执行记录，再按行数汇总 Vue 和 TypeScript 的浏览器覆盖率。Java 合并行覆盖率和项目整体行覆盖率均须超过 80%。详见[测试交接](performance-handoff.md)。
4. 用通过测试的二进制产物构建六个应用镜像，在独立 Compose 项目启动 MySQL、Elasticsearch、五个后端和 Nginx。确认样例已可检索，检查静态资源、公开 API 与管理接口的鉴权，然后回收该项目的容器和卷。
5. Actions 保存测试报告。非拉取请求运行在检查全部通过后另存发布包。两个产物保留 7 天。发布包不包含数据库、账号运行数据、Docker 镜像或密钥。

## 在新环境试运行发布包

下载 `scholar-archive-<提交号>`，解压其中的 `release-<提交号>.tar.gz` 到空目录。安装 Docker Compose 和 BuildKit 后，在解压目录执行以下命令。示例使用全新的项目名，需预留本机 4320 端口。

```bash
sha256sum --check SHA256SUMS
docker compose -p scholar-trial -f deploy/compose.yaml up -d --build
```

访问 `http://127.0.0.1:4320`。结束后在同一目录执行 `docker compose -p scholar-trial -f deploy/compose.yaml down`，默认保留该项目的数据卷。Compose 使用本地演示配置，只适用于隔离试运行。

## 本地复现集成检查

在源码根目录执行 Maven 验证和 `cd web && npm ci --replace-registry-host=always && npm run build`，然后回到仓库根目录。Windows 使用本机 Edge，Linux 使用 Chrome。文件库模式执行 `node scripts/ci-runtime.mjs`。Windows 的临时 MySQL 模式执行下方命令，必要时用 `-MysqlBin` 指定 MySQL 8 的 bin 目录。

```powershell
./scripts/test-mysql.ps1 -SpringBoot -Port 33782 -PortOffset 26750 -Scratch $env:TEMP
```

该脚本创建独立实例并在退出时关闭。不要向测试脚本提供已有数据库。原来的 `./scripts/test-mysql.ps1` 仍可独立验证旧数据回填和可见性。若 Windows 下 JaCoCo 在非 ASCII 目录中跳过报告，请将同一提交检出到纯英文路径，再运行验证。

## 华为云上线边界

流水线产出可交付包，不会自动推送 SWR、修改 CCE、开通服务或操作线上数据库。包内 `REVISION` 和 CCE 模板的镜像标签使用同一提交号。SWR 地址、域名、数据库和对象存储地址仍是占位值。

- 确定目标环境后，用包中的 Dockerfile 构建镜像，将 Compose 服务名对应到 CCE 的六个镜像名，再推送至私有 SWR。将 `deploy/cce` 中的镜像前缀统一替换为实际组织地址，保留提交号标签。两种 Job 执行器的镜像名位于 ConfigMap。
- 通过云端 Secret 提供凭据。确认 RDS 备份、CSS 和 OBS 访问、证书及网络后，先执行迁移 Job，再更新服务。先在测试环境验收，记录上一个可用镜像版本及数据库恢复点。
- 自动生产部署、回滚演练、真实 SMTP 与 ORCID、百万级并发与长时间稳定性仍须单独验证。当前合成回归不能证明线上容量。
