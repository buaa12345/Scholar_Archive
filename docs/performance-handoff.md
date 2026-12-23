# 百万条成果压测与测试交接

## 接手后先做什么

**当前结论是检索延迟达到本机目标，压测仍有两次失败。** 先查看 [GitHub Actions](https://github.com/buaa12345/Scholar_Archive/actions/workflows/verify.yml) 中对应提交的运行摘要，再安排下一轮隔离压测。常规 CI 不会装载百万条数据。

| 优先级 | 待办 | 建议检查位置与完成标准 |
| --- | --- | --- |
| P0 | 查明两次连接重置 | 组合检索和混合场景的统计概览各出现一次 `read ECONNRESET`。在 [压测脚本](../scripts/scale-load.mjs) 记录场景切换、请求时间、连接复用状态和目标路由，对齐 [网关](../core/src/main/java/asap/Gateway.java)、服务端与数据库日志。先区分客户端到网关、网关到服务两段连接，再检查空闲连接回收和超时。保留首次失败，避免重试掩盖错误。相同工作负载连续多轮零失败后再做持续压测。 |
| P0 | 确认覆盖率与交付包 | 查看同一提交的 Java 和整体行覆盖率，两项均须超过 80%。确认浏览器、MySQL、Compose 全部通过，并能下载该提交的发布包。缺报告时先排查采集流程。 |
| P0 | 缩短统计冷启动 | 从 [SqlStats.aggregate](../core/src/main/java/asap/SqlStats.java) 的学科和机构分组入手。保留真实基数与执行计划，比较冷启动、同版本重启、数据更新三种耗时。核对 [Analytics](../core/src/main/java/asap/Analytics.java) 的版本切换、并发刷新、可见性与筛选结果。 |
| 上云前 | 验证容量和发布链路 | 用独立压测机分别测同区内网与公网，记录 CPU、内存、磁盘延迟、连接池等待、索引积压和错误率。用持续写入验证发布至可搜索 P95 ≤ 5 秒。千万条容量、真实 SMTP、ORCID 沙盒、云端两名不同审核员的申诉复核及回滚演练仍需单独验收。 |

## 已经改了什么

- Spring 服务接入 HikariCP。每个进程默认最多 12 个数据库连接，可通过 `ASAP_DB_POOL_SIZE` 调整。扩容时按服务副本和执行器任务总数核算数据库连接预算。
- 检索分面批量读取名称，学者目录按页取得关联信息，保留私密学者的可见性检查。CSS 返回超时或分片失败时拒绝使用不完整的结果。
- 默认 `dataScope=ALL` 复用同一数据版本的统计快照，概览与看板共享首次计算。无筛选时每名公开学者只需找到一条公开成果即可计数。
- 修复成果表单对数值字段直接调用 `trim()` 的问题。补充 CSS 接口、旧账号兼容、统计快照、浏览器申请与审批流程测试。

## 本机实测记录

对照版本为 `8d3e3bb`。两轮使用同一批离线合成数据，MySQL 中论文、专利、项目、获奖各 25 万条，共 100 万条成果、1 万名学者和 200 万条作者关联。Elasticsearch 有 100 万条文档，起测时待同步事件为 0。测试机为 Windows，16 个逻辑处理器、16 GB 内存，实际使用 JBR 21 运行面向 Java 17 构建的程序、MySQL 8.0.33 和 Elasticsearch 7.17.24。MySQL 缓冲池与 Elasticsearch 堆各 512 MiB。

300 个虚拟客户端预热后闭环请求。简单检索和组合筛选各跑 3 轮，混合访问跑 5 轮。每个客户端收到响应后再发下一次。统计包括失败请求，因此原版的大量快速失败会压低部分延迟，尤其不能据此比较吞吐量。

| 场景 | 请求数 | 原版失败 | 优化后失败 | 优化后 P50 | 优化后 P95 | 优化后 P99 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 关键词检索，含分面 | 900 | 810 | 0 | 484 ms | 549 ms | 578 ms |
| 关键词、论文、2019 至 2024 年、按年份排序 | 900 | 900 | 1 | 375 ms | 435 ms | 453 ms |
| 上述两项、学者目录、成果详情、统计概览各占 20% | 1,500 | 1,498 | 1 | 277 ms | 328 ms | 342 ms |

原版失败 3,208/3,300 次，当时观测到约 1.48 万个到 MySQL 的连接处于 `TIME_WAIT`，还出现 Windows 10048 错误。优化后失败 2/3,300 次，脚本按零失败要求退出，**本轮不能标记为通过**。简单与组合 P95 目标分别为 1 秒和 2 秒。

从启动服务到快照就绪约用 55.2 秒和 59.2 秒。快照就绪后的首次默认概览请求从 35,061 ms 降至 60 ms。这两次是单次读数，冷启动没有表现出改善。压测只覆盖短时读取，使用本机 Java 网关、在线服务和检索服务。生产 Nginx、跨机网络、托管 RDS/CSS、在线逐条采集和长期稳定性不在此次测试范围内。

## 如何查看覆盖率

本地最后一次 Maven 构建运行 28 项测试并通过。较早一轮 Java 联调的行覆盖率为 81.44%，另一次浏览器插桩测试为 764/1,154 行（66.20%）。两次使用的代码版本不同，不能据此宣布最终整体覆盖率达标。

1. 在对应提交的 Actions 摘要中查看 `Production line coverage`。整体值按 Java 与前端覆盖行数之和除以两者可执行行数之和计算。分支覆盖率另列。
2. 下载 `tests-<提交号>`，查看 `target/combined/html/index.html` 和 `target/coverage/web.json`。前者可定位 Java 未覆盖代码，后者列出 Vue 与 TypeScript 的未覆盖行号。
3. 仅执行 `mvn verify` 不会启动全套服务与浏览器。完整步骤见 [工作流](../.github/workflows/verify.yml)、[联调脚本](../scripts/ci-runtime.mjs) 和 [汇总脚本](../scripts/ci-summary.py)。Windows 下若 JaCoCo 跳过报告，优先使用纯英文工作目录。

## 在隔离环境重建数据

本次临时数据库、索引、分片与原始日志均已清理。新脚本将本次分步装载和压测串联起来，整套一键入口尚待下一位组员从空环境验证。不要连接已有数据库或真实采集源。

1. 准备 JDK 17、Maven、Node.js 24、MySQL 8 和单独解压的 Elasticsearch 7.17.24。使用新的数据目录，ES 仅监听回环地址。下面的 PowerShell 示例从仓库根目录执行，按本机安装位置调整路径。在独立终端保留 ES 前台进程。

```powershell
$env:ES_JAVA_OPTS='-Xms512m -Xmx512m -XX:ActiveProcessorCount=4'
& 'C:\scratch\elasticsearch-7.17.24\bin\elasticsearch.bat' -Ecluster.name=asap-scale-synthetic -Enetwork.host=127.0.0.1 -Ehttp.port=33976 -Ediscovery.type=single-node
```

2. 在另一终端编译并运行。使用 PowerShell 7，保证测试目录可写、端口空闲，且该隔离集群中不存在 `asap-scale-v1`。建议首次先用 `-ScaleRows 100000` 验证环境，每次使用新的测试目录和空索引。

```powershell
mvn -B -ntp verify
npm --prefix web ci
npm --prefix web run build
./scripts/test-mysql.ps1 -MysqlBin 'C:\Program Files\MySQL\MySQL Server 8.0\bin' -Scratch 'C:\scratch\scale-run' -Port 33975 -ScaleIndexPort 33976 -PortOffset 29500 -ScaleRows 1000000 -Clients 300 -Rounds 3
```

3. [数据生成器](../core/src/test/java/asap/ScaleFixture.java) 以千条为一批执行治理和发布规则，再批量写入临时读模型。[索引生成器](../core/src/test/java/asap/ScaleIndex.java) 写入对应的派生文档。这种方式不能测出生产采集吞吐量或跨批去重效果。
4. 即使断言失败，也先检查本次 `mysql-test-<随机标识>` 子目录中的 `metrics.json`。保存脱敏汇总、版本号和资源配置。脚本退出后确认临时 MySQL 已停止，再关闭专用 ES，按本次创建的路径清理临时库、索引和分片。勿提交运行数据、凭据或包含账号信息的日志。

云端配置与发布边界见[持续集成与发布包](continuous-delivery.md)。当前流水线不会自动购买云资源或部署到华为云。
