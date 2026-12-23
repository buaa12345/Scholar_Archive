# Scholar Archive — 方案 C 主项目

前端使用 **Node.js + Vue 3 + TypeScript + Vite**；Node.js 只负责安装依赖、开发服务器和编译。
浏览器运行的是编译后的前端资源；部署时由 Nginx 提供静态站点和同源 API 转发。
认证、成果、门户认领、检索和采集由 **Java 17 / Spring Boot** 提供服务。
本目录是提交和开发的唯一项目根；旧 Node.js 后端已退役。前端的 Node.js 构建工具仍保留。

## 代码与部署边界

| 模块 | 职责 | 本机联调端口 |
| --- | --- | --- |
| `online` | 认证、学者目录、门户认领、通知、管理审核和统计 | 4331 |
| `search-service` | 成果检索、详情及相关推荐，读取检索索引 | 4332 |
| `crawl-control` | 数据源、采集任务状态/命令、诊断、治理管理；在 CCE 提交批任务 | 4333 |
| `crawl-executor` | 执行采集，保存原始快照和断点 | 4334 |
| `data-executor` | 治理、持久化发布、处理审批后事件和同步索引 | 4335 |
| `web` | 站点、公共检索与门户、登录注册、认领入口和采集工作台 | 4320 |

以原《06-接口设计说明书》及 [补充接口](docs/demo-contract.md) 为契约；合并后的快照是
`contract/openapi.json`，包括 68 个 API 操作声明。认证、授权和业务数据以 Java 服务为准。
界面保持英文并复用 `UI设计成果` 的样式。认领取证、新建门户、个人工作台、申诉、审核等页面由 Vue 提供，
`web/public/reference/` 提供公共样式以及旧链接和 ORCID 回调的转接入口。

## 本地运行

Compose 方式需要运行 Docker Desktop，并可访问镜像仓库和构建依赖仓库。直接在宿主机编译时，使用 Java 17、Node.js 24 LTS 和
[Maven 3.6.3 或以上](https://docs.spring.io/spring-boot/3.5/system-requirements.html)（建议 3.9）。以下命令均从本目录运行。

### 标准构建与 Compose

用 Docker 构建和启动时，不需要先在宿主机运行 Maven 或 npm：

```powershell
docker compose -f deploy/compose.yaml up -d --build
```

只想在宿主机校验编译时，再单独运行：

```powershell
mvn -B package
Push-Location web
npm install
npm run build
Pop-Location
```

Compose 启动后访问 [http://127.0.0.1:4320/](http://127.0.0.1:4320/)。
Compose 使用独立的 MySQL/Elasticsearch 容器和本机对象卷，模拟 RDS/CSS/OBS 的分工，
不是调用华为云。Compose 新建独立卷，不会自动加载当前机器的迁移数据。使用 Compose 前，请先停止占用 4320 的其他实例。
默认禁用真实采集。

#### Docker Hub 拉取清单时报 `x509: certificate signed by unknown authority`

如果失败位置是 `load metadata`，地址为 `registry-1.docker.io` 或 `auth.docker.io`，
此时还没有执行 Dockerfile 中的 Maven/npm 命令。先检查本机经批准的代理能否在**开启证书校验**的情况下访问 Docker Hub。
例如，已确认本机 HTTP 代理监听 `127.0.0.1:7890` 时，可从 `demo/` 在同一个 PowerShell 窗口执行：

```powershell
curl.exe -I --proxy http://127.0.0.1:7890 https://registry-1.docker.io/v2/
# 匿名请求返回 HTTP 401 表示 HTTPS 已连通；无需为了这个 401 登录。
$env:HTTP_PROXY = 'http://127.0.0.1:7890'
$env:HTTPS_PROXY = $env:HTTP_PROXY
docker compose -f deploy/compose.yaml build
```

端口按本机设置替换。上述环境变量只影响当前终端及子进程，不修改 Windows 或 Docker Desktop 的全局设置。
若已配置 `NO_PROXY`，确认没有把需要经过代理的 Docker Hub 域名排除；Docker Desktop 的引擎代理可在
[Settings → Resources → Proxies](https://docs.docker.com/desktop/settings-and-maintenance/settings/#proxies) 中核对。
不要关闭 TLS 校验，也不要导入来源不明的根证书。

### 使用保留的 JDK 联调入口

没有 Maven 构建依赖时，可用 Java 17 和本机 Maven 缓存中的 Jackson 2.x 编译和启动 Java。
它复用标准后端的核心代码，不启动 Spring Boot。浏览器界面需要先在 `web` 中执行 `npm ci` 和 `npm run build`。
离线 API 冒烟测试可在未构建前端的环境运行。

```powershell
./scripts/local.ps1 -Test     # 独立临时数据；验证后退出
./scripts/local.ps1           # 运行 Java 站点，使用 .runtime/local-java-db；Ctrl+C 停止
```

联调脚本只绑定本机，自动测试使用隔离合成样例。四格式导入、增量、治理、批次恢复与索引对账见 [授权数据接入与治理](docs/authorized-import.md)。

接手性能与测试工作的组员请先看[百万条成果压测与测试交接](docs/performance-handoff.md)，其中记录了 300 并发实测、未解决的连接重置和覆盖率验收步骤。
开发 Vue 时使用 `./scripts/local.ps1 -BackendOnly`，另开终端在 `web` 中执行 `npm install`
和 `npm run dev`，由 Vite 同源转发到本机 Java 服务。

已配置并验收本机 DBLP 百万条成果库的工作站，可用 `pwsh -NoProfile -ExecutionPolicy Bypass -File scripts/local-million.ps1`
以该数据集启动站点。本机 MySQL 和 Elasticsearch 分别监听 `127.0.0.1:4340` 和 `127.0.0.1:4341`，
Vue 入口仍为 `http://127.0.0.1:4320/`。启动脚本默认从 `D:/ScholarArchive-million` 读取该环境的配置、库和索引。

可选的 `./scripts/test-mysql.ps1 -MysqlBin <MySQL-bin> -Scratch <可写ASCII目录>` 用于测试
MySQL 8.0。它使用临时实例和随机凭证，默认端口 4337，不连接主机已有的 MySQL。建议在 PowerShell 7 运行。

## 切换与历史数据

本机 Java 站点使用从旧站有效 SQLite 库迁入的运行数据。学者、门户、账号、成果与采集任务保留原 ID，
未公开成果不进入公开索引。迁移只转换已有数据，不启动外部采集。原账号密码仍可用；首次成功登录会
升级旧密码摘要。旧登录会话、私钥、验证码、一次性授权，以及旧幂等响应不接续，用户需重新登录。

`.runtime/local-java-db` 是当前站点的运行库，SQLite 一致性快照及先前的 Java 库保存在
`.migration-backup/`；两者均不进入源码提交或镜像。如果在其他机器只运行提交代码，则初始化全新的课程样例库。

如确需从授权的旧备份重做本机迁移，先停用两端服务，再用 Python 3 的标准库工具生成**新**目录：

```powershell
python ./scripts/migrate-legacy-demo.py --source <旧站SQLite快照> --backup-dir .migration-backup/reimport --stage .runtime/reimport-staging
```

可以用 `--archive` 添加只备份、不合并的历史副本。工具不会覆盖运行库；检查迁移报告、备份 Java 当前库后，
再将验证过的暂存目录切换为 `.runtime/local-java-db`。不应把多套旧快照直接合并或将本机账号带入云环境。

## CCE 部署准备

1. 为五个后端模块和 Web 构建镜像并推送至可用的 SWR。配置 CCE/Ingress、VPC 私网 RDS、
   支持当前 Elasticsearch 查询接口的 CSS、私有 OBS，并替换 `deploy/cce` 的域名和镜像占位值。
2. 在 `scholar-archive` 命名空间准备镜像拉取、TLS、JWT 公私钥和服务凭据。
   `asap-schema-auth` 只供数据库迁移；`asap-online-auth`、`asap-search-auth`、
   `asap-crawl-auth` 和 `asap-data-access` 分配各自的数据库、CSS 或 OBS 权限。
   在线服务独占签名私钥，其余服务使用公钥；为 RDS/CSS 配置受信任的 TLS 证书。
3. 先部署 `namespace.yaml` 和填好的配置，再运行 `schema-init.yaml`；迁移成功后部署
   `backend.yaml`、`web.yaml`。数据库新建时没有课程用户或样例成果，仅预置管理员的授权文件导入入口。
   用 `asap-mail-and-bootstrap` 注入初始管理员和 SMTP；若启用 ORCID，再配置真实或沙盒 OAuth 回调与凭据。
4. CCE 采集控制器创建按任务和尝试编号隔离的采集、治理 Job；常驻数据执行器消费审批和索引事件。
   RDS 是业务主库，CSS 存派生索引，OBS 存原始快照和证据。课程实现使用 JSON 业务数据表及事务锁保证一致性，
   上线前仍需按真实数据规模验证并收紧模型、并发和监控报警。

## 已验证与待验证

- [统计口径和样例验收](docs/statistics.md)覆盖机构与领域排名、图表下钻、时间窗热点、推荐和合作网络。
- 多进程 Java 端到端：公开搜索、分页、学者目录及统计；注册、权限隔离、已有认领和新建门户草稿审核；
  异步成果发布；离线采集、治理纠错和索引更新。
- 同一测试以临时 MySQL 8.0 实例重复验证，迁移 SQL 直接通过 MySQL 客户端执行；
  Compose 清单通过静态配置检查。
- 迁移后的本机运行库保留 5 个账号、4 位学者、2 个门户、9 条成果（8 条公开）与 3 个采集任务。
- Docker Desktop 已通过 `docker compose -f deploy/compose.yaml build` 构建全部 6 个应用镜像，
  包括 Spring Boot 打包与 Vue/Vite 构建。本地 Compose 已验证检索、统计和门户认领页面可以加载；
  真实 CCE、RDS、CSS、OBS 联调仍待验证。
- 站点启动后，在项目根目录运行 `node ./scripts/check-web.mjs` 可只读验证兼容入口的 JavaScript 模块 MIME 类型、
  公开接口与管理接口鉴权，不会写入数据。
