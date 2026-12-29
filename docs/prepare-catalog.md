# 在独立主机上批量准备非论文成果

这一步在本地处理已获准导入、完成字段映射的元数据。程序只读输入，使用 Python 标准库与本地 SQLite 临时表，不连接网络或正式库。正式库仍由管理员通过项目治理入口写入。

## 准备数据

- 使用附带 SQLite 3.33 或更新版本的 Python 3.10+。可运行 `python -c "import sqlite3; print(sqlite3.sqlite_version)"` 确认。
- 在私有目录放置 UTF-8 JSONL 文件，每个非空行一个对象，单行最多 1 MiB。多文件请先按固定顺序合为一个输入，保留原始文件与行号对应关系。去重范围是本次输入。为输入、临时表、索引和输出预留本地磁盘空间。
- 输入采用项目授权模板的记录格式。保留带来源前缀的稳定 `sourceIdentifier`、`type`、`title`、整数 `year`、有姓名的 `authors` 数组、`source.name`、HTTPS `source.recordUrl` 以及类型专属字段。正式数据须明确提供 `isSimulated=false`。只处理已授权的公开职业署名，不携带地址、联系方式、访问密钥和未获准的全文。保留许可与版本说明。
- `fields` 填目标库已有的学科 ID 数组。已有分类优先。缺失、空数组和单独的 `F-OTHER` 才尝试映射。复制 `scripts/catalog-fields.json` 并按目标库的实际词表调整。分支的参考词表新增 `F0703` 化学与 `F09` 农学，旧库未安装时请从副本中移除缺少的代码。

| 成果类型 | 业务编号的范围 | 精确学科映射的输入 |
| --- | --- | --- |
| PATENT | `patent.jurisdiction` 和 `patent.publicationNumber`，无公开号时用 `patent.patentNumber` | 顶层 `subjectCode` 填来源明确提供的主要 IPC 小类，例如 G06F |
| PROJECT | `project.fundingSource` 和 `project.projectNumber` | 顶层 `subjectCode` 填资助方给出的学科或项目分类名称 |
| AWARD | `award.awardingBody` 和可选的 `award.awardNumber`，没有正式编号时省略该键 | 使用 `award.awardName`，不从获奖人姓名推断类别 |

编号用字符串保留前导零。多个共同获奖人按原始来源组织，不填造奖项编号。工具不会依据姓名关联学者，也不推测未知分类。内置的 `scripts/catalog-subjects.json` 是可编辑的项目映射表，按类型、辖区或机构、分类标签三级匹配，统一宽度、空格和大小写。地球科学映射至上级理学。先由数据负责人核对本来源的分类名称与对应关系。

## 执行

在项目或工具包根目录运行。把 `target-fields.json` 换成已核实的词表副本。每次使用新的输出目录。

```bash
python -B -m unittest discover -s scripts -p 'test_prepare_catalog.py'
python scripts/prepare_catalog.py authorized.jsonl prepared-01 --fields target-fields.json --rules scripts/catalog-subjects.json --batch-size 5000
```

每份文件只含一种成果，默认最多 5,000 行，可调至 1–10,000 行，同时限制在 16 MiB 以内。原始公报、ODS 或 NSF 导出的列需要先按对应来源映射成 JSONL。工具不执行采集或上传。

## 复核与交接

1. 先查 `manifest.json`。它最后写入，记录输入、规则与各分片的 SHA-256、来源 ID、数量和学科词表。缺少清单表示运行未完成，勿上传残留文件。核对各状态之和与非空输入行数一致，所有分片合计应等于 `READY`。
2. 查看 `review-groups.jsonl` 中按数量降序排列的原因及示例行。遇到 `UNMAPPED_SUBJECT` 可核对一组分类后更新一次规则，在新目录重跑。遇到 `MISSING_FIELD` 先核对目标库的词表。单行位置见 `review.jsonl`，所有行号从 1 开始。
3. 相同来源标识与相同规范化内容的重放记入 `REPLAY`，只保留一份。来源标识冲突记为 `SOURCE_CONFLICT`，同一辖区或机构的业务编号冲突记为 `NUMBER_CONFLICT`。发生冲突时相关记录留在复核清单，包含跨分片的早期记录。保留原文件，按证据确认后重新生成，避免直接编辑已校验的分片。
4. 只交付最终选定的一版清单与对应分片。管理员在 **Harvesting Jobs → New job** 选择清单指定的来源，先导入一小批并核对任务回执，再继续其余分片。先前批次与库中已有记录仍需经过正式治理流程，疑似重复和人物身份冲突由授权人员处理。入库后核对四类计数和索引版本，公开站点按发布的快照更新。
