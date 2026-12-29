# 四类成果的数据接入与验收

这份清单供数据负责人准备授权文件。已核对官方数据说明、下载入口与本仓库的接收字段。下表是可用候选，地区和年份须按实际来源展示。隔离测试使用合成记录，未验证真实文件逐行质量、数据量或生产库写权限。

## 三个独立任务

| 任务 | 官方来源与下载入口 | 导入前的转换 | 项目接收入口 |
| --- | --- | --- | --- |
| 专利 | [专利公告公报书目](https://data.gov.tw/dataset/15984) · [最新期 XML 入口](https://cloud.tipo.gov.tw/S220/opdata/api/gazettes/P14) | 入口返回 index.xml。按当期说明读取单案书目，分清申请、公开和授权文献。使用标题、辖区、对应文献号、日期和发明人。只取发明人节点，排除代理人和地址。保留原始语言，存在官方英文标题时可优先展示。 | `DS-PATENT-FILE` · `PATENT` |
| 科研项目 | [美国国家科学基金会检索与使用说明](https://www.nsf.gov/funding/award-search) · [检索导出](https://www.nsf.gov/awardsearch/simple-search) · [按财政年度下载](https://www.nsf.gov/awardsearch/download-awards) | 先用 CSV 导出研究项目。保留原始编号的前导零，选择有明确 PI 的记录。提取标题、项目号、起止日期、资助方、负责人和共同负责人。NSF Award 在这里表示研究资助项目。 | `DS-PROJECT-FILE` · `PROJECT` |
| 获奖成果 | [中央研究院世界科学院分会各奖项得主名单](https://data.gov.tw/dataset/94003) · [ODS 下载](https://dia.sinica.edu.tw/archives/b2fa1c3a1c86a2be) | 将 ODS 转成 UTF-8 CSV 或 JSON。提取奖名、年份、类别、获奖人。中英文姓名属于同一行的同一人。核实授奖方，避免把数据发布部门当作授奖方。来源没有正式编号时留空。 | `DS-AWARD-FILE` · `AWARD` |

专利、获奖两项均列明[政府资料开放授权条款第 1 版](https://data.gov.tw/license)。依附件的显名声明，在公开展示前标注提供机关、年份、资料名称与版本、许可声明和链接。保留转换说明。元数据利用许可不授予专利权或商标权。NSF 官方说明将资助记录及其摘要列为公有领域，资助产生的论文及会议文章另循出版方许可。仅保留业务所需的公开职业署名与元数据，去除邮件、电话、联系地址和其他无关字段。

## 字段和去重

每种类型单独生成一个 JSON 数组，也可按[授权导入说明](authorized-import.md)生成模板。原始公报 XML、年度压缩包、ODS 和任意列名的 CSV 均需先转换。每行保留稳定的 `sourceIdentifier`、`type`、`title`、`year`、`authors`、`source.name`、`source.recordUrl`。来源 ID 带数据集前缀，避免两个文件来源的相同编号互相覆盖。链接使用单条公开详情或数据集的稳定 HTTPS 页面。保留原始下载版本、时间、许可依据及原文定位。年份精度的日期只填 YYYY。

| 类型 | 字段映射 | 复核要点 |
| --- | --- | --- |
| PATENT | `patent.jurisdiction`、`patent.publicationNumber` 或 `patent.patentNumber`、`applicationDate`、`publicationDate`、`authorizationDate` 均置于 patent 内。发明人角色为 `INVENTOR`。 | 辖区加文献号去重。公告号、申请号按原文语义区分。现有详情没有独立申请人字段，保留来源证据，避免把申请人当发明人。 |
| PROJECT | `project.fundingSource`、`project.projectNumber`、`project.startDate`、`project.endDate`。角色用 `PROJECT_LEADER` 或 `PROJECT_MEMBER`。 | 资助方加项目号去重。项目参与机构需核对目录中的机构 ID。 |
| AWARD | `award.awardName`、`award.awardDate`、`award.awardingBody`、可选 `award.awardNumber`。角色为 `AWARD_RECIPIENT`。 | 有官方编号时按授奖方和编号去重。无编号时可用来源、年份、奖项、类别和获奖人的稳定组合生成内部来源键，保留人工核对。只有来源明确属于同一奖项的一组共同完成人才能合并。 |

批量文件可在独立主机上使用[离线预处理工具](prepare-catalog.md)完成分类映射、重复行过滤、冲突分组、分片和摘要校验。

## 执行与验收

1. 确认管理员的治理写入服务与全库快照读取的 `scholar_947_bulk` 是同一正式目录。演示库和正式库相互独立。核对源注册和授权后，在 **Harvesting Jobs → New job** 选择对应文件来源并显式启动。每种类型先取小批量，保留任务 ID、源文件摘要、成功数和待复核数。原始文件和凭证均留在受控存储中。
2. 在 **Data Governance** 复核缺失字段、疑似重复和冲突。重放同一批时检查新增数为零。核对可见性、模拟标记、来源链接和署名。演示文件继续标为模拟，自动化测试仅使用隔离的合成数据。
3. 按[全库说明](../deploy/full/README.md)在新目录构建一致性快照。核对四类总数、引用数、按类型筛选和详情。只有正式发布新快照后，变更才会对外可见。保持旧索引可回滚。
4. 运行 `bash scripts/check-archive.sh` 可验证隔离的模板导入、重放、模拟与私有记录排除、四类检索、年份统计和论文发现范围。依赖见全库构建说明。

## 论文增量与历史数据

[OpenAlex 字段说明](https://help.openalex.org/data/works/attributes/)中每条署名携带所属机构。正式 OpenAlex 适配器的机构按来源 ID 生成独立的 `OA-I…` 标识，已核实的本地机构可通过唯一的 `openAlexId` 关联。重名不作为跨目录合并依据，人工建立映射后应另行核对历史记录。无来源 ID 时按既有本地名称及别名规则复核。作者的来源 ID 保留在采集证据中，可信 ORCID 唯一匹配现有公开学者后才能自动关联。未匹配的作者不自动创建账号或门户。

明确具备摘要展示授权后，可在采集执行器设置 `ASAP_OPENALEX_ABSTRACTS=true`。默认关闭。启用后仅接受连续、无碰撞、长度受限的摘要位置表。缺失引用数和报告为零分别展示。无法识别的 DBLP 学科进入待分类。新逻辑只覆盖使用这些适配器的任务，独立批量脚本需单独核对。历史记录须按来源标识、版本和已有人工修订分批处理，单独重建检索索引无法补出原库缺失的信息。
