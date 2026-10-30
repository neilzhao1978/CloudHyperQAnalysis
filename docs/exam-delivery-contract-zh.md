# HyperQ 已完成检查通知：接收端接口契约

接口版本：`schemaVersion = 1`。本文依据提交 `7d5ef6e` 中的发送端和 Python Stub 代码整理。面向实现消息接收服务的开发者；Stub 是联调工具，实际契约以发送端的请求和确认规则为准。

## 1. 通知的含义

CloudHyperQAnalysis 在检查完成后，通过 HTTP POST 推送检查信息、分析信息和 COS 文件下载地址。请求不包含文件二进制、Base64 或 multipart 内容。接收端自行下载文件。

每份不同的 XML 对应独立的检查（exam），不按患者、日期合并 Rest 和 Stress。相同用户、相同机构重复上传相同 XML/波形时复用已有检查和分析任务。

正常检查进入投递队列前，必须满足：

- 唯一的 XML 分析任务为 `SUCCEEDED`。
- 输入 XML、分析结果 `_bsp`、生成的 PDF 和 Excel 已上传并登记。
- 与 XML 文件名主干完全一致的原始 PDF 已上传并登记；生成的报告 PDF 不能代替原始 PDF。
- 该检查没有仍在等待或存储中的原始 PDF。

Rest 的 `_vis.xml` 在生成并存储后也会包含在通知中；队列 SQL 没有把它作为单独的必要条件。接收端不应硬编码文件数量。

同一检查后来收到新的或内容发生变化的原始 PDF 时，可以再次产生通知；新的通知具有新的 `deliveryId`，但 `exam.id` 不变。相同上传者重复上传字节完全相同的当前 PDF 不产生新通知。

## 2. HTTP 请求与鉴权

接收方提供一个完整 URL，由发送方配置为 `DELIVERY_ENDPOINT`，例如 `https://receiver.example.invalid/exams`。`/exams` 只是示例，不是固定路径。发送方使用 HTTP/1.1，向配置的 URL 原样 POST，不跟随重定向。

```http
POST /exams HTTP/1.1
Content-Type: application/json; charset=utf-8
Accept: application/json
Authorization: Bearer <双方约定的投递令牌>
```

当 `DELIVERY_TOKEN` 非空时发送 Authorization，令牌首尾空白会被去除；为空时不发送该头。此令牌与用户上传 API token 无关，需双方单独约定。生产环境建议使用 HTTPS，接收端按约定校验令牌。

连接超时为 10 秒；请求超时默认配置为 30 秒。接收端应及时返回一个完整、简短的 JSON 响应，不要依赖长连接流式响应。发送方最多读取响应体前 **64 KiB**。请求的协议没有定义统一的大小上限；Stub 的 10 MiB 限制仅属于测试实现。

## 3. JSON 字段

字段名及枚举值大小写敏感。完整的虚构 Rest 示例见 [exam-delivery-rest.json](examples/exam-delivery-rest.json)。示例 URL 使用 `.invalid`，不可用于真实下载。

### 顶层对象

| 字段 | JSON 类型 | 含义 |
| --- | --- | --- |
| `schemaVersion` | integer | 当前固定为 `1` |
| `deliveryId` | string | 本次队列通知的唯一 ID；重试时保持不变，接收端的幂等键 |
| `attempt` | integer | 本次投递尝试编号，从 1 开始；可能重复或跳号，不能作为幂等键 |
| `queuedAt` | string | 本次通知进入队列的 UTC 时间 |
| `sentAt` | string | 本次构造请求的 UTC 时间，重试时重新生成 |
| `exam` | object | 检查信息 |
| `recording` | object / null | XML 分析任务信息；正常新检查有此对象，接收端兼容历史缺失数据 |
| `artifacts` | array of object | 本次快照中该检查所有已登记文件 |

### `exam`

| 字段 | JSON 类型 | 含义 |
| --- | --- | --- |
| `id` | string | 检查 ID；接收端保存检查的主键 |
| `type` | string | 当前检查为 `Rest` 或 `Stress`，不是 `REST` / `STRESS`，也不合并成 `both` |
| `recordingStem` | string | XML 文件名去掉扩展名后的主干 |
| `patientName` | string / null | 从文件名解析的患者姓名 |
| `patientId` | string / null | 患者编号；当前按文件名创建的检查通常为 null |
| `sex` | string / null | `M`（男）或 `F`（女）；历史数据可能为空 |
| `ageYears` | integer / null | 年龄（岁） |
| `birthDate` | string / null | 出生日期；当前新检查通常为 null |
| `examTime` | string / null | 文件名中的本地检查时间，不带时区偏移 |
| `examDate` | string / null | 检查日期 |
| `completedAt` | string / null | 首次满足完成条件的 UTC 时间；后续补传文件不一定改变它 |
| `createdBy` | string | 创建检查的用户名；PDF 先到时可能与 XML 上传者不同 |
| `organization` | object / null | 所属机构；兼容历史为空的数据 |

`organization` 有两个 string 字段：`id` 为机构 ID，`name` 为机构名称。

文件名格式为 `patientName-yyyyMMdd-HHmmss-age岁-gender.xml` 或 `patientName-yyyyMMdd-HHmmss-gender-age岁.xml`，原始 PDF 使用完全相同的主干（包括年龄和性别的顺序）和 `.pdf` 扩展名。文件名中的时间不是上传时间。

### `recording`

| 字段 | JSON 类型 | 含义 |
| --- | --- | --- |
| `id` | string | XML 分析任务 ID，与检查 ID 不同 |
| `uploadedBy` | string | XML/ZIP 上传用户名 |
| `originalName` | string | 原始上传 ZIP 文件名，不是 XML 文件名 |
| `requestedType` | string | 上传时请求的类型：`AUTO`、`REST`、`STRESS` |
| `analysisType` | string | 实际分析类型：`REST` 或 `STRESS` |
| `status` | string | 完成通知正常为 `SUCCEEDED` |
| `recordingTime` | string / null | 本地记录时间，不带时区偏移 |
| `uploadedAt` | string | 任务上传的 UTC 时间 |
| `finishedAt` | string / null | 分析任务结束的 UTC 时间；与检查完成时间不同，检查还需要原始 PDF |
| `analysisDurationMs` | integer / null | 分析及 PDF/Excel 生成累计耗时，毫秒；包括本轮自动重试的分析耗时，不包含排队及 COS 上传；历史任务可能为空 |
| `attemptCount` | integer | 本轮分析执行次数；不是顶层的投递 `attempt` |

### `artifacts[]` 中的每个对象

| 字段 | JSON 类型 | 含义 |
| --- | --- | --- |
| `id` | string | 文件登记 ID；建议用作接收端文件记录的主键 |
| `kind` | string | `INPUT` 或 `OUTPUT` |
| `role` | string | 文件用途，见下表 |
| `fileName` | string | 文件名称，可能包含中文 |
| `sizeBytes` | integer | 文件大小（字节），按 64 位整数处理 |
| `objectKey` | string | COS 对象键，包含机构及记录主干等路径信息；不要自行拼接推断 |
| `objectUrl` | string | 稳定的、未签名的对象 URL；私有桶通常不能直接访问 |
| `uploadedBy` | string / null | 原始 PDF 为 PDF 上传者；XML 及生成文件为分析任务上传者；历史关联缺失时可能为空 |
| `downloadUrl` | string | 带签名的 COS GET 下载 URL |
| `downloadUrlExpiresAt` | string | 下载地址的 UTC 到期时间 |

| `kind` | `role` | 文件用途 / 识别规则 |
| --- | --- | --- |
| `INPUT` | `RECORDING_XML` | 原始 XML，扩展名 `.xml` |
| `INPUT` | `SOURCE_PDF` | 原始检查 PDF，扩展名 `.pdf` |
| `OUTPUT` | `ANALYSIS_RESULT` | 文件名以 `_bsp` 结尾的分析结果 |
| `OUTPUT` | `REST_VISUALIZATION` | 文件名以 `_vis.xml` 结尾的 Rest 可视化结果 |
| `OUTPUT` | `REPORT_PDF` | 生成的 PDF 报告 |
| `OUTPUT` | `REPORT_EXCEL` | 生成的 `.xlsx` 报告 |
| 任一 | `OTHER` | 未识别的其他文件 |

扩展名识别不区分大小写。正常 Rest 通常有六类文件，Stress 通常有五类；数组顺序没有业务含义，同一用途可能有多个文件。该接口包含检查所有上传者的当前原始 PDF，即使由同机构的不同用户上传。同一检查、上传者、精确文件名主干只有一个当前 PDF；内容替换后保留相同的 `artifact.id`，但 `objectKey`、URL 和大小可能改变，接收方应更新这些字段。历史版本保留在服务端，不进入交付数组。

### 时间与兼容性

- UTC 时间字段使用 ISO 8601，例如 `2026-10-12T07:14:12.004118Z`，小数秒位数可以变化。
- `examTime` 和 `recordingTime` 使用本地时间，例如 `2026-09-30T11:54:03`，没有时区信息；接收端不得直接当作 UTC。若需要转换成绝对时间，需双方另外约定记录设备的时区。
- `birthDate` 和 `examDate` 使用 `yyyy-MM-dd`。
- 接收端应兼容表中允许的 null，并忽略未知字段。不支持的 `schemaVersion` 应拒绝并协调升级；当前发送端仍会对该拒绝重试。

## 4. 成功确认与错误响应

成功必须同时满足：HTTP 状态为任意 **2xx**，响应体是 JSON 对象，`status` 严格等于字符串 `OK`，`examId` 严格等于请求的 `exam.id`。

```http
HTTP/1.1 200 OK
Content-Type: application/json; charset=utf-8

{"status":"OK","examId":"3c6691eb-87f6-4dfc-b69e-c65641f9cbb6"}
```

成功确认使发送端记录 `DELIVERED` 并消费对应通知的队列行。可以返回带上述 JSON 的 HTTP 202；**空响应的 202/204 不算成功**。返回其他检查 ID、小写 `ok`、只有 HTTP 200、非法 JSON，都会重试。

业务拒绝可以返回 HTTP 200 和：

```json
{"status":"ERROR","message":"示例：当前无法持久化接收任务"}
```

对于 2xx 的非 `OK` JSON 响应，发送端保留 `message` 的前 500 个字符作为错误说明。非 2xx（包括 400、401、403、413、500）只记录通用 HTTP 错误，也会重试；当前没有永久拒绝或停止重试的响应契约，不使用 `Retry-After`。

## 5. 至少一次投递、重试与幂等

这是 **at-least-once（至少一次）** 投递。接收成功但响应丢失、发送进程中断等情况可能造成重复请求。

默认失败退避为 30 秒、1 分钟、2 分钟、4 分钟、8 分钟、16 分钟，之后上限 30 分钟；只要通知仍在队列中，没有固定最大重试次数。扫描间隔默认 5 秒，每批最多 50 个顺序处理。扫描和请求耗时会影响实际时间，不保证严格到秒或全局到达顺序。

同一通知重试时保留 `deliveryId`，重新生成 `sentAt` 和签名 URL。`attempt` 通常增加，但进程在保存结果前中断可能重复编号；发送前准备失败也可能使接收方看到跳号。不要用 `attempt`、时间或请求全文哈希去重。

接收端应持久化 `deliveryId` 并为其建立唯一约束。已可靠接收的重复通知仍须返回正确的 `OK` 和 `examId`，同时避免重复业务副作用。Stub 的内存集合不能替代该机制。

同一个 `exam.id` 可能有多个不同的 `deliveryId`（例如补传原始 PDF）。不能仅因检查已经存在就忽略新通知。建议按 `exam.id` 更新检查、按 `artifact.id` 更新文件，保留通知历史。`queuedAt` 标识通知的入队时间，可用于区分同一检查的前后通知；旧通知重试可能与新通知交错，接收方应防止较旧快照覆盖更新的数据。确认旧通知不会消费后来重新入队的通知。

## 6. 文件下载及确认时机

使用 `downloadUrl` 原样 GET，保留完整查询参数，不自行解码后重组签名。下载有效期默认 24 小时（`app.delivery.download-lifetime`），与网页普通下载链接的有效期不同。应在 `downloadUrlExpiresAt` 之前留出足够时间完成下载。

`objectUrl` 不是公开访问授权。拥有自身 COS 访问权限的系统也可使用 `objectKey` 读取对象。可以用 `sizeBytes` 检查下载是否完整；当前通知没有文件内容校验和字段。

协议不要求在返回 `OK` 前必须下载全部文件。接收端可先原子地保存通知和可靠的后台下载任务，再确认；但确认后发送端不会自动重投或刷新链接，后续下载责任属于接收端。链接过期需使用自身 COS 权限或与发送方协调，当前没有专用刷新回调接口。

推荐接收流程：

1. 校验鉴权、JSON、版本和必要 ID。
2. 在事务中检查 `deliveryId`；已可靠接收则直接返回同样的成功确认。
3. 原子持久化通知、检查/文件更新及后续处理任务，确保并发重复请求不会执行两次。
4. 持久化成功后返回 `OK` 和原请求 `exam.id`；未可靠接收则返回错误。
5. 后台下载文件并执行业务处理，记录失败并自行恢复。

通知和下载链接包含患者信息及临时访问授权，接收端日志和持久化数据应按业务的访问控制及保留策略管理。

## 7. 用 Stub 联调

Stub 使用 Python 3.8+ 标准库，无第三方依赖。在仓库根目录的独立终端运行：

```powershell
cd E:\git\CloudHyperQAnalysis
python scripts/delivery_stub.py --port 8090 --token demo-receiver-token
```

发送方在自己的启动终端设置（需要配置在启动前生效）：

```powershell
$env:DELIVERY_ENDPOINT = 'http://127.0.0.1:8090/exams'
$env:DELIVERY_TOKEN = 'demo-receiver-token'
./scripts/start.ps1
```

也可以只向 Stub 发送虚构样例，检查接收及响应：

```powershell
Invoke-RestMethod -Method Post `
  -Uri http://127.0.0.1:8090/exams `
  -Headers @{Authorization='Bearer demo-receiver-token'} `
  -ContentType 'application/json; charset=utf-8' `
  -InFile docs/examples/exam-delivery-rest.json
```

预期响应为 `status = OK`，`examId` 与示例一致。此手工请求不会触发 Java 服务的队列或重试。再次发送同一示例，Stub 会标记重复并仍然确认。

| Stub 参数 / 行为 | 含义 |
| --- | --- |
| 默认 `127.0.0.1:8090` | 只允许本机连接；远程联调用 `--host 0.0.0.0` 并使用实际地址 |
| `--token <token>` | 严格校验 `Authorization: Bearer <token>` |
| `--fail-first N` | 前 N 个编号请求返回 503；计数是全局请求数，不是每个 deliveryId 的次数 |
| `--reply reject --message <原因>` | 始终返回 HTTP 200、`status: ERROR` |
| `--reply error` | 始终返回 HTTP 500 |
| `--log <路径>` | 指定日志文件，默认 `logs/delivery-stub.log` |
| `Ctrl+C` | 停止 Stub |

Stub 的 HTTP 请求头和完整合法请求 JSON 以 DEBUG 写入日志文件，摘要和响应以 INFO 记录；文件记录 DEBUG 及以上，控制台显示 INFO 及以上。请求头在令牌和正文校验之前记录，包含 GET 请求和被拒绝的投递，保留同名重复请求头；日志可能包含 Authorization 中的令牌，请妥善保管。

以下只是 Stub 的行为，**不是生产接收端已具备的能力**：

- 接受任意 POST 路径；GET 任意路径返回健康 JSON，发送端不依赖该 GET 接口。
- 请求体上限 10 MiB，只校验根 JSON 为对象，未完整校验字段和版本。
- 仅在内存中保存已见过的 `deliveryId`，重启丢失；重复仍会记录和响应，不提供可靠业务幂等。
- `--fail-first` 的计数还包含计数后鉴权/JSON 失败的请求；超大请求在计数前拒绝。

建议验收：合法请求成功确认；相同 `deliveryId` 不重复产生业务结果；错误 token 被拒绝；暂时失败后可重试成功；新增 `deliveryId` 的同一检查能补入文件；空 204 不被视为成功；签名链接下载后大小匹配。

## 8. 实现依据

- [Python Stub](../scripts/delivery_stub.py)：联调接收、确认和日志。
- [ExamDeliveryPayload](../src/main/java/com/cib/workflow/delivery/ExamDeliveryPayload.java)：JSON 字段、版本及文件角色。
- [ExamDeliveryWorker](../src/main/java/com/cib/workflow/delivery/ExamDeliveryWorker.java)：HTTP 请求、确认解析、URL 签名及退避。
- [ExamDeliveryRepository](../src/main/java/com/cib/workflow/delivery/ExamDeliveryRepository.java)：通知 ID、快照、尝试计数和队列消费。
- [ExamQueueRepository](../src/main/java/com/cib/workflow/jobs/ExamQueueRepository.java)：检查完成及入队条件。
