# Scholar Archive 全库只读版

独立只读服务沿用 Vue 门户、Java 17 核心、公开 API 路径和接口校验。服务由 `asap.Archive` 直接打开 Lucene 9.12.2 索引。网页不启动采集、登录、迁移、示例初始化或 MySQL 连接。

## 入口和数据口径

- [成果检索](https://120.46.130.134/#/search) 支持论文、专利、科研项目、获奖成果四类筛选，可检索标题、摘要、关键词、参与人、DOI、期刊、领域、机构、专利公开号、项目号、资助方、奖项及授奖机构。多词检索要求各词都命中。可以按引用量、年份或更新时间排序。筛选覆盖整个快照，单次查询最多翻阅前 10,000 个匹配结果。继续翻阅时请缩小年份、来源或领域范围。
- [研究统计](https://120.46.130.134/#/stats) 按成果类型、署名、机构、论文引用汇总。点击年份、来源、领域或机构可查看匹配记录。Compare years 支持选择两段时间比较学科分布。
- 历史快照示例的时间为北京时间 2026-12-29 16:35:54。MySQL 覆盖索引核对值为 10,643,341 篇和 36,770,503 次引用。引用量按已导入的单篇引用数相加，缺失值不贡献次数。不同来源之间沿用原库的去重口径。
- Author credits 累计全部成果的具名参与人署名，同一人多次署名会重复计数。快照不提供个人档案。新版统计按论文分别计算有摘要、已报告引用数、有机构关联、至少一个学者 ID 的记录数。各项互相重叠，无法由署名次数推算独立学者人数。旧的纯论文快照照常可读，缺少覆盖率信息时不展示该面板。领域和机构来自成果 JSON 中带标识的元数据，覆盖不全，同一论文可以计入多个机构或领域。
- 搜索范围固定在本次快照。后续新增、撤回或更正的记录需要重新发布索引才会在网站体现。独立只读进程只提供公开信息，不开放文件下载目录、写入路由或管理功能。

## 运行和排查

以下命令仅适用于独立只读模式。只读服务单独运行时使用 80 端口，临时验收使用回环端口 18441。HTTPS 演示模式由 Nginx 对外服务，DemoMain 使用回环端口 18442，两种模式共用同一份索引。生产进程使用 systemd 动态非特权用户，堆上限 1000 MiB，服务内存上限 2400 MiB，CPU 配额为两个核心。服务器重启时只自动启动已启用的网页服务。入库仍由原来的流程独立管理。

```bash
cd /data/scholar-full-v1
systemctl status scholar-full-v1.service --no-pager
journalctl -u scholar-full-v1 -n 25 --no-pager
curl -fsS http://127.0.0.1/healthz
python3 verify.py 80
systemctl is-active paper947-resume30-v5
test -f /data/openalex947/speed947/pause.after.batch && echo PAUSED
```

`verify.py` 对当前快照做只读核验，不生成样本，不执行 SQL。健康接口中的 `authors` 是可访问的学者档案数，署名总数见统计接口 `authorMentions`。不要在原库上运行仓库默认启动流程。不要改动 `pause.after.batch`，也不要启动原入库单元。

以下切换命令仅用于从早期样本站首次迁移到独立只读服务。**已运行 HTTPS 演示站时请勿使用这些切换命令，也不要重新运行首次签发证书的发布脚本。** 回退前确认旧目录 `/opt/scholar-ro-3e5a89e` 和原始样本仍在。仅在确定要将公网切回 5,000 条样本时，才在全库目录运行 `bash launch.sh restore`。此操作会停止并禁用全库站点，旧站以临时单元运行。全库索引仍保留。再次发布需在旧站运行时按顺序执行 `bash launch.sh stage` 和 `bash launch.sh publish`，后者会在校验通过后切换端口、启用全库站点并终止临时验收服务。

## 构建、索引和离线验证

源码包不包含任何真实论文、数据库、SSH 授权文件或生产索引。编译需 JDK 17、Maven、Node.js 22.12+、npm、curl 和 shasum。以下操作在解压出的 Scholar_Archive 目录进行，使用新的独立暂存目录。

```bash
mvn -B -ntp -pl core -am package -DskipTests
(cd web && npm ci --ignore-scripts)
out=$(mktemp -d)
bash deploy/full/build.sh "$out"
printf '%s\n' "$out"
```

## 生成可核对的快照

在新暂存目录中构建。仅在具备只读访问能力的目标环境内运行构建器，使用本机 MySQL socket 和既有的 scholar_947_bulk 数据库。服务进程无需访问这个数据库。入库进度、可公开成果和本次已发布的索引是三个不同的计数。统计依据是 asap_work 中 visible=1、simulated=0、kind 属于 PAPER、PATENT、PROJECT、AWARD 的行，检索内容来自同一主键的公开成果文档。对比时还要检查时间，不能将两个时点的差额直接视为漏收。

三类授权文件的映射及导入验收见[数据源交接说明](../../docs/catalog-sources.md)。仅统计论文的进度文件不能用作混合库的冻结总数，旧版未完成的索引不可跨格式续建。持续写入时可选用以下方式，避免对不同批次使用不同的数据库视图。

~~~bash
cd "$out"
java -Xms500m -Xmx2000m -XX:ActiveProcessorCount=5 -cp 'classes:lib/*' asap.Build --consistent
python3 catalog_counts.py > catalog.json
python3 verify.py --progress catalog.json snapshot.json
~~~

该模式在一个 InnoDB 可重复读的只读事务内先取四类成果合计、论文引用总数和北京时间，再按主键流式读取文档。计数或引用不符、文档不可公开或 mysql 退出失败时不生成清单。事务建立后提交的插入和撤回将在下一次构建体现。长事务会使 InnoDB 保留旧行版本，需监测撤销日志、磁盘空间和写入延迟。暂存盘有 40 GiB 余量保护，数据库所在盘应独立监控。失败后使用另一空目录重新开始。时间戳以统计语句开始时间为准。

在入库主机上运行 `python3 catalog_counts.py` 可获得同一只读快照下的公开真实成果总数和四类明细。每条有效成果按主键计一次，包含未标年份的记录，排除模拟、撤回及未公开数据。该命令按需扫描覆盖索引，按类别使用等值查询，精确统计限时 180 秒，估算限时 10 秒。网页仍读取已发布的快照。

查看采集进度时可运行 `python3 catalog_counts.py --estimate /data/openalex947/speed947/current.json`。此模式仅查询非论文类别，将结果与最近完成批次的论文数相加，分别返回两次计数时间。请勿把估算输出写回论文检查点。验收脚本只在输入为 `PUBLIC_REAL` 且四类合计一致时计算与已发布快照的条数差。传入估算或旧的论文进度文件时，`counterDifference` 为 `null`。

已冻结的导入可继续使用分段构建并从同一快照的检查点恢复。仅在导入已暂停、进度文件和四类真实公开成果的合计相符时，使用该次冻结记录的参数。

~~~bash
java -Xms500m -Xmx2000m -XX:ActiveProcessorCount=5 -cp 'classes:lib/*' asap.Build "$frozen_count" "$frozen_time"
~~~

两种方式都生成独立的 index 目录及同级 snapshot.json。清单包含公开成果数 records、分类计数 byType、论文引用数 citations 和快照时间 asOf。四类计数与引用数来自同一条覆盖索引查询。持续写入时只用上面的 --consistent 模式，单个数据库客户端顺序读取，最多三个线程处理小批次文档。不要为了建索引改动导入锁或暂停文件。

每次更新使用新目录，保留上版程序、清单、索引及启动参数。启动时核对就绪标记、成果数、四类计数、论文引用数和快照时间。旧版清单缺少 byType 时沿用旧校验方式。若完全缺少清单，保留原服务配置，待新的完整版本通过验证再切换。不得根据网页返回值反推清单。验收前先在回环端口运行 verify.py，对照来源清单、分类检索、统计和详情。切换后重复验证，失败时将服务指回原目录。

在暂存目录内设置与目标一致的静态文件和接口契约路径，启动回环服务后，在另一终端运行校验。

~~~bash
ASAP_BIND=127.0.0.1 ASAP_PORT=18441 java -Xmx800m -cp 'classes:lib/*' asap.Archive index snapshot.json
# In another shell in the same staging directory
python3 verify.py 18441 snapshot.json
~~~

检查检索、统计、排序、详情和静态资源后，仍须单独批准发布。只构建或合并源码不会刷新进程已打开的 Lucene 索引。部署或回滚时让程序、启动配置、index 和 snapshot.json 指向同一版本，保留上版目录，不要覆盖运行中的索引。演示模式上线前在 18442 上同样执行 verify.py 校验。进度对比只读两个本地文件，不会替换索引，也不承诺入库后几秒可见。

## 离线验证

离线验证只用临时目录下的 32 条合成记录。在本地源码目录打开两个终端，在第一个终端执行下面的命令，第二个终端执行 `python3 deploy/full/offline.py`。验证后在第一个终端按 Ctrl+C 关闭本地进程。

```bash
cd "$out"
dir=$(java -cp 'classes:lib/*' asap.Fixture)
ASAP_PORT=25441 java -cp 'classes:lib/*' asap.Archive "$dir" "$dir.json"
```

## 历史发布核对结果

2026-12-29 独立只读服务切换完成后，从公网读取健康接口、统计、检索、详情、相关论文和年份筛选均成功。服务名为 `scholar-full-v1.service`，已启用开机启动。旧样本站和临时验收站均已停止，原导入服务保持暂停。独立索引约占 3.9 GiB。

| 指标 | 历史快照 |
|---|---:|
| 公开论文 | 10,643,341 |
| DBLP | 6,692,527 |
| OpenAlex | 3,950,814 |
| 引用次数 | 36,770,503 |
| 作者署名次数 | 31,902,085 |
| 有标识的领域 | 11 |
| 有标识的机构 | 7 |
| 2024 年论文 | 539,005 |
| 搜索 machine learning | 75,686 |

这些数值来自同一冻结快照。领域、机构和引用统计仅覆盖已收录的元数据。搜索结果数反映分词匹配，不代表包含完整连续短语的篇数。
