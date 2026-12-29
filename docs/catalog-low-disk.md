# 低磁盘主机上的非论文成果入库

目标为正式库中可公开、非模拟的 PATENT、PROJECT、AWARD 三类合计 8,000,000 条。按成果主键计一次，排除论文、重放、撤回、隔离数据和尚未发布的申请。按实有来源推进，不设无依据的分类配额。

## 1. 先确定差额与容量

在获准访问的入库主机上按需运行 `python3 catalog_counts.py`，将完整的 PUBLIC_REAL JSON 输出保存为 `counts.json`，只把统计结果传到独立主机。以下在工具目录执行，Linux 可将 python 换为 python3。要求 Python 3.10 以上、SQLite 3.33 以上。无需安装额外 Python 包。

```bash
python -B -m unittest discover -s scripts -p "test_*catalog.py" -v
python -B scripts/compact_catalog.py status --work queue
python -B scripts/compact_catalog.py plan counts.json
```

计划按三类合计计算剩余量，输出的最少页数假定每页都新增 5,000 条。不要用论文进度、累计投递量或网页快照推算缺口。接近目标时先等所有在途任务确认，再重新计数并缩小末页。

- 独立主机默认预留 512 MiB，另需至少 32 MiB 工作余量。空间检查针对 queue 所在卷。预计不足时改用现有空闲卷或受控远程工作环境。将上游原始文件、归档和历史复核资料放在有容量且已获授权的位置。不要为此创建付费资源。
- 入库主机另算磁盘预算。先记下实际可用空间和论文增长速度。分类型测量小批前后的数据库表、索引、导入材料、治理快照、日志和备份增量，扣除同期论文增长，按净新增估算每条占用。将各类剩余量乘以实测单位占用，再加论文预留、日志回滚空间、下一版 Lucene 构建和保留旧索引的空间。容量不足时先停扩批并报告。不要清空备份或覆盖旧索引。
- 建议先小批核对完整链路，再观测连续 10 批。初始一次只写一个任务。每 50,000 条核对错误率、复核原因、净新增速度、库与磁盘增长、索引积压和论文导入健康。出现任务冲突、失败、索引积压持续增长或空间逼近预留时停止投递，先对账。

## 2. 每次只处理一页

使用[来源字段说明](catalog-sources.md)把已获准的数据转换成单一类型的 UTF-8 JSONL。按上游版本、类型和稳定分页位置编号。保留上游发布版本、许可、原始文件摘要与定位信息，支持按页重取。流式读取远端文件或在有足够空间的主机上逐页转换。不要下载完整年度包再在小盘上解压，也不要先把所有页合成一个文件。程序不联网下载、不自动上传。

- 每页 1 至 5,000 条，单行最多 1 MiB，解压后整页最多 8 MiB。由上游转换器在完整记录边界切分，超出限制会拒绝整页，不截断。先从 100 条开始。给较宽的记录减小页长。
- `--input` 支持一页 .jsonl、.jsonl.gz，或用 `-` 从标准输入接收一页 UTF-8 字节。标准输入须在该页末尾关闭，避免无限流。使用管道时，只有上游成功退出且来源行数和摘要核对通过后才能投递。
- 用目标库实际学科 ID 数组生成 `target-fields.json`。交接包自带 `reference/pilot-keys.sha256`，仓库独立运行时需用 `--pilot 路径` 提供已入库来源键摘要。摘要为 UTF-8 编码的大写类型、一个制表符和区分大小写的来源 ID 拼接后计算 SHA-256，每行一个小写十六进制值。
- 预处理在内存中做本页分类和查重。命中首批摘要会列为 PRIOR_BINDING。页内编号冲突整体留待复核。跨页同键、跨来源和跨历史批次的判断仍由正式治理完成。不得换来源键规避重复校验。对有更新的历史绑定需核实版本。

```bash
python -B scripts/compact_catalog.py prepare --work queue --page patent-issue01-000001 --input page.jsonl.gz --fields target-fields.json
python -B scripts/compact_catalog.py status --work queue
```

输出只包含一个待处理目录 `queue/pending`。先核对 `manifest.json`，只提交 parts 列出的成果 JSON。review.jsonl 提供原页行号，review-groups.jsonl 按原因聚合。缺少分类时先修复来源规则，已有学科不会被替换。不得通过改名重试已经完成的同一页。

## 3. 正式治理与只读回执

在确认目标、来源、数量和并发窗口后，按正式治理入口提交。将 manifest.json 原样传到入库主机的私有批次目录，保持文件字节不变。保留原始任务回执。确认任务 ID 和来源对应。当前若有互斥的论文采集任务，不要直接启动普通的长任务。

入库主机可用 `scripts/catalog_receipt.py` 生成校验所需的 JSON。仅在项目现有的本机 MySQL socket 与正式库环境执行，脚本按任务主键读取任务和材料，核对来源、文件 SHA-256、处理量及索引确认量。脚本需要同目录 compact_catalog.py 和 prepare_catalog.py。请把 TASK_ID 换为真实任务 ID。

```bash
python3 -B scripts/catalog_receipt.py manifest.json --task TASK_ID > receipt.json
```

仅在命令成功时传回 receipt.json。若整页无 READY 数据，在有清单的主机上省略 --task 即可生成空任务回执。复核资料仍需归档。该脚本不签发授权，也不验证回执文件传输方身份。只接受从受控入库主机取得的回执，不使用合成数据伪造正式确认。

## 4. 对账、释放与恢复

```bash
python -B scripts/compact_catalog.py release --work queue --receipt receipt.json --review-store REVIEW_ARCHIVE
python -B scripts/compact_catalog.py status --work queue
```

用已挂载且有足够容量的受控归档目录替换 REVIEW_ARCHIVE，不能指向 queue 内部。无复核记录可省略该参数。有异常时，工具先写入两份复核清单和本页 manifest 并逐字节核对。它们不含完整原始行，必须能按页号和行号从版本固定的来源重取。无法重取的原始记录先在远端妥善保存。

release 仅在核对成功后删除本工具生成的本页分片和清单。输入、数据库、上游原件和外部回执不会被删。使用文件输入时，转换器应只轮换自身可再生成的临时页缓存，不能每页保留一个本地文件。归档完整清单和回执到远端，本地仅保留 progress.sqlite 和当前页。不要把整个工作区加入云同步或 Git。

- 重启先执行 status。pending 有值则核实任务状态并继续同一页。若已提交但断线，先查任务 ID、材料摘要和来源，再决定恢复方式。清理中断可用同一份回执重试。
- 完成记录只代表回执对账完成。用 lastCompleted 结合上游游标恢复，不能把 completedPages 当作实际入库量。备份进度库时先让处理工具退出。
- 超限、空间不足、校验失败、任务未成功或存在未处理的隔离记录时保留现场。禁止直接删除 pending 强行推进。若进程被强制终止，检查遗留 .building- 目录并确认归属和任务状态。
