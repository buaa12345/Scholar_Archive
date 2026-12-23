# 授权数据接入与治理

## 来源与文件格式

| 类型 | 线上来源及授权文件路径 | 演示样例 |
| --- | --- | --- |
| 论文 | 白名单 OpenAlex、DBLP 官方接口，由管理员显式启动。离线可提交已映射字段的授权 OpenAlex 片段与 DBLP XML 片段。 | `samples/authorized/papers.json` |
| 专利 | 上传官方授权导出的文件，按模板映射申请、公开、授权日期及辖区字段。 | `samples/authorized/patents.csv` |
| 科研项目 | 上传经授权的项目目录，填写项目来源、项目编号、参与者、时间与领域。 | `samples/authorized/projects.xml` |
| 获奖 | 上传授权获奖目录。授奖机构与官方记录号组成强键。 | `samples/authorized/awards.xlsx` |

后台通过 **Harvesting Jobs → New job** 上传。正式资料只取公开或明确获得授权的元数据。授权文件最大 100 MiB，保留原始来源链接和授权依据。大规模快照按来源或时间窗拆成多个文件。表中四个样例均为合成数据，上传时选择与类型对应的授权来源。

- JSON 接收记录数组或包含 `records` 的对象。类型扩展字段位于 `paper`、`patent`、`project` 或 `award`。提交 `sourceIdentifier`、`type`、`title` 和 `authors`，可附 `updatedAt`、`institutions`、`fields`、`source` 和 `isSimulated`。
- CSV 使用 UTF-8 表头，XLSX 读取工作簿的 `sheet1.xml` 工作表。列名例如 `sourceIdentifier`、`title`、`project.projectNumber` 和 `source.recordUrl`。多值列用竖线分隔或填 JSON 数组。参与者带角色或标识时使用 JSON 对象数组。日期作为文本填写，支持 `YYYY`、`YYYY-MM`、`YYYY-MM-DD`。XLSX 模板使用单元格值。
- XML 支持 `<records><record>…</record></records>` 和自包含的 DBLP `<dblp>` 题录片段。外部 DTD 和实体解析关闭。原始文件由对象存储按上传 ID 保存，治理结果引用带行号的原始快照。

## 运行和验收

1. 保存任务草稿并显式启动。选择全量或增量、成果类型、年份区间和领域。离线每批 1,000 行。采集快照、批号、治理事务与索引确认分别记录。停止或重启后按已提交阶段续跑。报告显示插入、更新、关联、无变化、历史版本、隔离、待复核和过滤数量。
2. 文件增量按来源 ID、内容摘要及时间逐条比较。重放相同内容记为无变化，早于已知版本的记录保留观察并跳过覆盖。水位按来源、范围和线上查询保存，批次入库及索引确认后推进。达到线上限额或有阻塞性隔离时保留上一确认水位。
3. 管理员在 **Data Governance** 查看校验异常、疑似重复及实体复核。规范 DOI、辖区与公开号、资助方与项目号、授奖方与官方记录号可作为强键。弱匹配在同类型、数据性质及年份的候选分块内使用题名 Jaccard ≥0.8，交由管理员确认关联或保留两条。同名学者保留未关联的原署名，可信 ORCID 或人工核对的学者 ID 用于确认身份。管理员可纠错、排除、关联，或拆分已经人工关联的来源。
4. 治理和成果审核共用正式写入与版本化索引事件。**Index reconciliation** 分页核对正式库和实际索引，补投缺失或旧版本、撤回仅存在于索引的记录。可用 `ASAP_INDEX_RECONCILE_DAILY=true` 开启内部每日对账。
5. 访客用 **Search** 搜索 `Aurora checkpoint`。选择 **Simulated records** 应找到四类成果，可查看来源和类型字段。在 **Research Statistics** 选择同一范围，四类计数各加 1。

PowerShell 下在仓库根目录运行以下命令。

    pwsh -NoProfile -ExecutionPolicy Bypass -File scripts/local.ps1 -Test
    pwsh -NoProfile -ExecutionPolicy Bypass -File scripts/test-mysql.ps1

两条命令使用隔离合成数据。回归覆盖第一批的检索、认领、门户与成果审核，以及四格式导入、增量重放、过期版本、人工合并和拆分、批次断点、安全停止、失败重试及索引缺失/孤立记录修复。

## 正式来源配置

联机采集需部署方启用 `ASAP_ENABLE_LIVE_SOURCES`、核对来源授权，由管理员显式启动。`ASAP_LIVE_QUERY` 指定查询，`ASAP_LIVE_MAX_RECORDS` 默认 3，硬上限每任务 1,000。OpenAlex 通过 `ASAP_OPENALEX_API_KEY` 使用授权密钥。有增量权限时启用 `ASAP_OPENALEX_SYNC_FILTER=true`。其他部署可通过授权快照导入，或对限量 API 样本比较记录摘要和来源版本。 [OpenAlex 增量同步](https://help.openalex.org/access/sync/) [DBLP API 与分页](https://blog.dblp.org/2026/12/16/introducing-our-new-dedicated-home-for-automated-api-access-to-dblp/)

标准部署使用版本化 Bulk 写入索引，在成功响应确认可检索后提交回执。对账使用分页扫描与按 ID 批量查询。 [Elasticsearch Bulk API](https://www.elastic.co/docs/api/elasticsearch/v8/operation/operation-bulk)
