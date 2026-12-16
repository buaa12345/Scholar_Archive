# Demo 补充契约

上游《06-接口设计说明书》的 API-001～047、操作标识和发布 DTO 不变。以下补充涵盖 UC-05、UC-07、UC-12、UC-13/15，沿用基线的响应包装、时间和错误码。运行时 `/openapi.json` 合并基线与补充定义。

| 编号 | 方法、路径 | 权限与行为 |
| --- | --- | --- |
| DEMO-001 | GET `/api/v1/admin/governance-records` | 管理员；按 `taskId`、`status` 和统一分页读取隔离记录、候选数据及脱敏问题。 |
| DEMO-002 | POST `/api/v1/admin/governance-records/{id}/resolve` | 管理员；`decision=CORRECT/EXCLUDE`、`expectedVersion`、`comment`，修正时附 `correction`（成果可编辑字段同 ChangeContent）。保存审计与治理动作；修正后重新清洗、校验、去重、入库和同步索引。需要幂等键。 |
| DEMO-003 | POST `/api/v1/admin/claims/{claimId}/appeal/accept` | 管理员；`expectedVersion` 和可选 `comment`。服务端校验材料和绑定条件，原申请从 APPEALING 回到 PENDING_REVIEW，写 APPEAL_ACCEPT 审核历史。最终审核必须是另一位管理员。需要幂等键。 |
| DEMO-004 | PUT `/api/v1/change-applications/{id}` | 原申请人且仍有门户权限；提交完整 `changeContent`、可选 `materialIds`/`statement`、`expectedVersion`（申请版本），纠错时同时提供 `expectedAchievementVersion`（成果版本）。被退回或驳回的原申请重新进入 PENDING_REVIEW，保留历史。需要幂等键。 |
| DEMO-005 | GET `/api/v1/scholars` | 公开目录。`q` 可匹配姓名、职称、机构、领域或公开 ORCID（支持完整 URI）；缺省列出全部公开学者。`page` 从 1 起，`pageSize` 默认 20、最大 100。响应仅含公开资料、门户状态及分页信息。同名逐条返回，不因没有门户、ORCID 或成果而隐藏。 |
| DEMO-006 | GET `/api/v1/admin/crawl-tasks/{taskId}/diagnostics` | 管理员只读故障排查。返回故障分类、已记录的 HTTP 状态/Content-Type/耗时、来源许可、并发作业、模板、断点、索引检查和可选备用来源。旧报告没有记录的字段为 `null`。不连接上游，不输出响应正文、请求参数、认证头或凭证。 |
| DEMO-007 | POST `/api/v1/auth/register` | 访客可公开注册科研人员账户，输入 `username`、`password`、`realName` 及可选 `email`。服务端固定角色为 `SCHOLAR`，按大小写无关规则检查用户名和邮箱唯一性，并限制频率。201 返回账户回执；随后仍走 API-012 登录。客户端不得指定角色、关联学者或门户。 |
| DEMO-008 | GET `/api/v1/profile-drafts/mine` | 已登录科研人员查询自己的一份新门户草稿或申请状态；未创建时 `draft=null`。 |
| DEMO-009 | PUT `/api/v1/profile-drafts/mine` | 保存私有新门户草稿。输入姓名和用于核验的机构邮箱，可选职称、机构和领域。已存在的草稿需要版本校验，只允许在未送审或退回后修改。 |
| DEMO-010 | POST `/api/v1/profile-drafts/{scholarId}/submit` | 草稿所有者提交已核验邮箱、机构证明或真实 OAuth 核验的 ORCID、授权勾选和草稿版本；退回重提还须提交申请版本。新档案不强制有代表作，不放宽既有门户认领的要求。初次 201、重提 200，需要幂等键。 |
| DEMO-011 | GET `/api/v1/claims/{claimId}/new-profile` | 申请人和管理员查询此申请中的新档案资料；已有档案认领返回 `profile=null`。草稿不从公开门户或检索接口返回。 |

- 时间和版本：事务内登记控制状态；过期版本返回 `40902`，冲突状态返回 `40901`。相同幂等键重放原结果，不重复入库或授权。
- 采集水位：键为数据源、规范化后的类型/年份闭区间/去重排序后的领域 ID。仅在治理和索引确认后推进；达到演示上限不会用任务结束时间越过未处理记录。公开 API 重查至多 3 条样本，以内容摘要识别版本；同一来源的旧版本不能覆盖已知新版本。不宣称全库追踪 OpenAlex 或 DBLP 的历史变更。模板可用 `updatedAt` 验证增量与补采。
- 学者标识：数据库中的 `scholarId` 是与姓名无关的 UUID 主键，`orcid` 是可空的唯一外部标识。ORCID 统一为 HTTPS URI 存储并校验校验位；现有 API 的公开 DTO 仍使用带连字符的 iD。检索只能匹配已公开的 ORCID；检索本身不代表身份认证，不公开邮箱、令牌或私有 ORCID 证明。旧 demo 记录在一次事务中迁移并保留之前的链接兼容性。
- 注册只开通提交申请所需的账户。注册姓名是自报信息，注册邮箱仅用于登录，不视为已核验机构邮箱。认领仍按表 17、API-021 和 API-029 提交证明、经过管理员审核；管理员账号不开放自助注册。注册后先登录，再返回原来选择的学者档案。
- 新门户遵循 SRS“为认证通过的科研人员建立个人门户”。找不到学者档案时，新申请走私有草稿和同一个管理审核队列；审核检查邮箱和身份凭证，通过时在同一事务公开档案并绑定门户。已核验邮箱指向已有公开档案时改走认领，不创建第二份；姓名相同不作为合并或拦截依据。新门户发布后可另行提交成果新增申请。
- 本地部署：Java 存储适配器为事务数据的权威库，检索索引为派生数据，证明材料仍属私有对象。采集控制、执行、治理与索引由独立的 Java 进程处理。历史 SQLite 仅作为离线迁移输入，已不用于运行服务。本地验证不等同于华为云部署或性能验收。
