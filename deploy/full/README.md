# Scholar Archive 全库只读版

本次发布基于 Git 提交 `3e5a89e`，沿用 Vue 门户、Java 17 核心、公开 API 路径和接口校验。新版由 `asap.Archive` 直接打开 Lucene 9.12.2 索引。网页不启动采集、登录、迁移、示例初始化或 MySQL 连接。

## 线上入口和数据口径

- [论文检索](http://120.46.130.134/#/search) 支持标题、摘要、关键词、作者、DOI、期刊、领域和机构文本。多词检索要求各词都命中。可以按引用量、年份或更新时间排序。筛选覆盖整个快照，单次查询最多翻阅前 10,000 个匹配结果。继续翻阅时请缩小年份、来源或领域范围。
- [研究统计](http://120.46.130.134/#/stats) 按论文、署名、机构、引用汇总。点击年份、来源、领域或机构可查看匹配记录。Compare years 支持选择两段时间比较学科分布。
- 快照时间为北京时间 2026-12-29 16:35:54。MySQL 覆盖索引核对值为 10,643,341 篇和 36,770,503 次引用。引用量按已导入的单篇引用数相加，缺失值不贡献次数。不同来源之间沿用原库的去重口径。
- Author credits 是每篇论文具名作者的署名数之和，同一作者出现在多篇论文中会重复计数。学者表为空，因此未开放独立学者档案和合作网络。领域和机构来自成果 JSON 中带标识的元数据，覆盖不全，同一论文可以计入多个机构或领域。
- 搜索范围固定在本次快照。后续新增、撤回或更正的记录需要重新发布索引才会在网站体现。网站为公开 HTTP 页面，只能查阅公开信息，请勿输入凭据。网页不开放文件下载目录、写入路由或管理功能。

## 运行和排查

以下命令在目标 ECS 上执行。正式服务在 80 端口运行，网站临时验收端口为本机回环的 18441。生产进程使用 systemd 动态非特权用户，堆上限 1000 MiB，服务内存上限 2400 MiB，CPU 配额为两个核心。服务器重启时只自动启动已启用的网页服务。入库仍由原来的流程独立管理。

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

回退前确认旧目录 `/opt/scholar-ro-3e5a89e` 和原始样本仍在。仅在确定要将公网切回 5,000 条样本时，才在全库目录运行 `bash launch.sh restore`。此操作会停止并禁用全库站点，旧站以临时单元运行。全库索引仍保留。再次发布需在旧站运行时按顺序执行 `bash launch.sh stage` 和 `bash launch.sh publish`，后者会在校验通过后切换端口、启用全库站点并终止临时验收服务。

## 构建、索引和离线验证

源码包不包含任何真实论文、数据库、SSH 授权文件或生产索引。编译需 JDK 17、Maven、Node.js 22.12+、npm、curl 和 shasum。以下操作在解压出的 Scholar_Archive 目录进行，使用新的独立暂存目录。

```bash
mvn -B -ntp -pl core -am package -DskipTests
(cd web && npm ci --ignore-scripts)
out=$(mktemp -d)
bash deploy/full/build.sh "$out"
printf '%s\\n' "$out"
```

`Build.java` 仅在目标 ECS 内使用本机 socket 启动 mysql 客户端，固定执行 READ ONLY 事务，按主键分段遍历两张表。每批最多读 50,000 行，写入独立 Lucene 目录并提交游标。来源限制为 visible=1、simulated=0、PAPER、公开成果。只保留用于展示的字段，源库、字段、权限和原始数据均不改动。已提交的索引可以在同一冻结快照上从断点继续。变更快照时须使用新的独立目录，并同步更新校验值。不要覆盖正在提供服务的索引。

仅在首次制作该快照、或其构建尚未完成时，才在安装好 classes 和 lib 的新工作目录中运行构建器。线上部署的 systemd 构建单元名为 scholar-build-v1，CPUQuota 为 540%，MemoryMax 为 3300M。构建完成后自行退出。

```bash
java -Xms500m -Xmx2000m -XX:ActiveProcessorCount=5 -cp 'classes:lib/*' asap.Build 10643341 '2026-12-29 16:35:54'
```

离线验证只用临时目录下的 32 条合成记录。在本地源码目录打开两个终端，在第一个终端执行下面的命令，第二个终端执行 `python3 deploy/full/offline.py`。验证后在第一个终端按 Ctrl+C 关闭本地进程。

```bash
cd "$out"
dir=$(java -cp 'classes:lib/*' asap.Fixture)
ASAP_PORT=25441 java -cp 'classes:lib/*' asap.Archive "$dir" 32
```

## 发布核对结果

2026-12-29 本次切换完成后，从公网读取健康接口、统计、检索、详情、相关论文和年份筛选均成功。服务名为 `scholar-full-v1.service`，已启用开机启动。旧样本站和临时验收站均已停止，原导入服务保持暂停。独立索引约占 3.9 GiB。

| 指标 | 本次快照 |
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
