# HyperQ API reference

This reference covers the current HyperQ Analysis server and the separate Windows Upload Agent. The server exposes 27 endpoints; the agent exposes 5 local management endpoints.

## Server authentication and access

The server uses port `8080` by default. All routes below except `POST /api/auth/token` require:

```http
Authorization: Bearer <token>
```

- **Admin** requires an administrator login token.
- **Admin/API** accepts an administrator login token or an issued API token. Ownership and organization restrictions still apply.
- **Public** does not require a token.

Administrator exam summaries can cover all organizations. Recording and PDF access continues to respect uploader ownership. API-token users can access only their own permitted records within their assigned organization.

## Server endpoints

### Authentication

| Method | Endpoint | Access | Purpose |
| --- | --- | --- | --- |
| POST | `/api/auth/token` | Public | Administrator password login; returns `accessToken`, `tokenType`, and `expiresAt`. |
| POST | `/api/auth/logout` | Admin | Revoke the current administrator login token. |

Login body (`application/json`):

```json
{"username":"admin","password":"<password>"}
```

### Organizations

| Method | Endpoint | Access | Purpose |
| --- | --- | --- | --- |
| GET | `/api/organizations` | Admin | List organizations with exam and issued-token counts. |
| GET | `/api/organizations/{id}` | Admin | Get one organization's details and counts. |
| POST | `/api/organizations` | Admin | Create an organization with an optional custom ID. |
| PUT | `/api/organizations/{id}` | Admin | Edit its name and/or ID while preserving linked records. |
| DELETE | `/api/organizations/{id}` | Admin | Delete an organization with no exams or issued tokens; otherwise return `409`. |

Create body (`application/json`):

```json
{"id":"clinic-01","name":"Example Clinic"}
```

Omit `id` to generate a UUID. Custom IDs use 1-36 ASCII letters, digits, hyphens, or underscores and must start with a letter or digit. Names use 1-150 characters. IDs and names must be unique.

Edit body (`application/json`):

```json
{"id":"clinic-02","name":"Updated Clinic"}
```

The route contains the current ID. Omit the body's `id` to retain it; `name` is required. ID changes preserve linked exams, issued tokens (including revoked tokens), PDF history, and delivery records. Existing COS keys remain unchanged. Update upload agents or integrations configured with the old organization ID.

### API tokens

| Method | Endpoint | Access | Purpose |
| --- | --- | --- | --- |
| GET | `/api/tokens` | Admin | List issued API tokens, usernames, organizations, expiration, and revocation state. |
| POST | `/api/tokens` | Admin | Issue an API token assigned to an organization. |
| DELETE | `/api/tokens/{id}` | Admin | Revoke an issued API token; returns `204`. |

Issue body (`application/json`):

```json
{"username":"uploader","orgId":"clinic-01","expiresAt":"2026-12-31T23:59:59Z"}
```

`username` uses 1-100 ASCII letters, digits, periods, underscores, or hyphens. `expiresAt` is optional and defaults to eight hours from issuance; an explicit value must be in the future.

Provide either `orgId` for an existing organization or `organizationName` to create an organization with an automatically generated ID:

```json
{"username":"uploader","organizationName":"Example Clinic"}
```

Token issuance returns `201` with the issued token in the `token` field. Login returns the administrator token in `accessToken`.

### Exams

| Method | Endpoint | Access | Purpose |
| --- | --- | --- | --- |
| GET | `/api/exams` | Admin/API | List up to 100 exams visible to the caller. |
| GET | `/api/exams/recent` | Admin/API | Get the latest 20 visible exams by exam time, including authorized recordings, artifact metadata, and delivery state. |
| GET | `/api/exams/history?page=0` | Admin/API | Get exam history with zero-based pagination and 20 exams per page. |

History returns:

```json
{"items":[],"page":0,"pageSize":20,"total":0}
```

Each history/recent item contains `exam`, `recordings`, and `delivery`. Negative pages are rejected; pages beyond the end return an empty `items` array.

### Analysis jobs and artifacts

| Method | Endpoint | Access | Purpose |
| --- | --- | --- | --- |
| POST | `/api/jobs` | Admin/API | Upload a recording ZIP and submit it for analysis; returns `202`. |
| GET | `/api/jobs` | Admin/API | List up to 100 jobs owned by the caller. |
| GET | `/api/jobs/{id}` | Admin/API | Get job status, errors, and separate input/output artifact metadata. |
| POST | `/api/jobs/{id}/retry` | Admin/API | Retry an owned failed job using its retained ZIP; returns `202`. |
| GET | `/api/jobs/{id}/input/download` | Admin/API | Get a temporary signed download URL for the recording XML. |
| GET | `/api/jobs/{id}/inputs/{artifactId}/download` | Admin/API | Get a temporary signed download URL for a specific authorized input artifact. |
| GET | `/api/jobs/{id}/outputs/{artifactId}/download` | Admin/API | Get a temporary signed download URL for an analysis result or generated report. |

Upload uses `multipart/form-data`:

| Field | Required | Meaning |
| --- | --- | --- |
| `file` | Yes | Recording ZIP containing an XML and any referenced waveform files. |
| `type` | No | `AUTO` (default), `REST`, or `STRESS`. |
| `examId` | No | Select a compatible exact-stem PDF-only placeholder or the identical existing recording. |
| `orgId` | For a new administrator exam | Organization ID. API tokens use their assigned organization. |

Each distinct XML recording has its own exam. Identical XML/waveform reuploads by the same user in the same organization reuse the existing exam/job. Recording filenames follow `patientName-yyyyMMdd-HHmmss-age岁-gender.xml` or `patientName-yyyyMMdd-HHmmss-gender-age岁.xml`. Source PDFs accept either order with `.pdf`; the XML and PDF must use exactly the same complete filename stem, including age/gender order.

Job submission and details return `job`, `inputs`, and `outputs`. Active-job retries leave the current job unchanged; completed/discarded jobs return `409`. Retrying a failed recording requires its retained ZIP.

Download endpoints return JSON containing a signed URL rather than streaming the file:

```json
{"url":"https://<signed-download-url>"}
```

### Source PDFs

| Method | Endpoint | Access | Purpose |
| --- | --- | --- | --- |
| POST | `/api/pdfs` | Admin/API | Upload a source PDF; match it to an exact-filename-stem XML in the organization; returns `202`. |
| GET | `/api/pdfs` | Admin/API | List up to 100 source PDF uploads owned by the caller within the permitted organization scope. |
| GET | `/api/pdfs/{id}` | Admin/API | Get PDF status, matched job ID, and detected analysis type. |
| GET | `/api/pdfs/{id}/download` | Admin/API | Get a signed URL for the current stored source PDF; returns `409` while awaiting XML or storage. |
| GET | `/api/pdfs/{id}/versions` | Admin/API | List current and historical source-PDF versions, newest receipt first. |
| GET | `/api/pdfs/{id}/versions/{versionId}/download` | Admin/API | Get a signed URL for an authorized stored PDF version. |

Upload uses `multipart/form-data` with required `file` (PDF) and optional `examId` and `orgId`. Organization rules match recording uploads. Source filenames use the same format as recording XMLs with the `.pdf` extension.

PDFs can arrive before or after XMLs. Type is determined by the exact matching XML. Changed PDF bytes replace the current version while retaining private history; identical current bytes reuse the existing PDF. Source PDFs remain distinct from generated report PDFs. Downloads return `{"url":"..."}`.

### Delivery monitoring

| Method | Endpoint | Access | Purpose |
| --- | --- | --- | --- |
| GET | `/api/deliveries` | Admin | Return delivery enablement, the endpoint without credentials/query string, waiting/retrying counts, and the latest 20 notifications. |

The response contains `enabled`, `endpoint`, `waiting`, `retrying`, and `recent`.

## Upload Agent local APIs

The separate Windows Upload Agent normally listens at `http://localhost:9001`. Its local management UI/API has no login and binds to loopback by default. These routes belong to the agent, not the analysis server.

| Method | Endpoint | Purpose |
| --- | --- | --- |
| GET | `/api/status` | Return agent version, readiness, masked settings, upload counts, and scan state. |
| PUT | `/api/settings` | Save server, organization, token, and watched-folder settings. |
| POST | `/api/check` | Test submitted server/token/organization settings without saving them. |
| GET | `/api/uploads` | List the latest 20 local upload records. |
| POST | `/api/uploads/{id}/retry` | Retry an upload that has not succeeded; otherwise return `409`. |

Settings/check requests use JSON. A blank token field retains the saved token. Status/settings responses do not expose the full saved token. The connection-check response contains `ok`, `httpStatus`, and `message`; inspect `ok` rather than relying only on the request's HTTP status.

## Outbound exam delivery

When enabled, the server POSTs JSON to the configured `DELIVERY_ENDPOINT`. This is an outbound integration, not an additional server route. The payload contains:

- `schemaVersion`, `deliveryId`, `attempt`, `queuedAt`, and `sentAt`.
- `exam`, including demographics, recording filename stem, and organization.
- `recording`, including analysis type, processing status, uploader, and timing.
- `artifacts`, including roles, filenames, sizes, COS keys/URLs, and temporary signed download URLs.

The server sends `Content-Type: application/json; charset=utf-8` and `Accept: application/json`. If `DELIVERY_TOKEN` is configured, it adds `Authorization: Bearer <delivery-token>`.

The receiver must return an HTTP `2xx` response with this JSON acknowledgement:

```json
{"status":"OK","examId":"<matching-exam-id>"}
```

Failures, invalid acknowledgements, and acknowledgements for another exam are retried with exponential backoff.

## Implementation references

- [Server API overview](../README.md#api)
- Server controllers: `src/main/java/com/cib/workflow/auth`, `jobs`, and `delivery`.
- Server authorization: `src/main/java/com/cib/workflow/auth/SecurityConfig.java`.
- Agent routes: `upload-agent/internal/agent/web.go`.
- Delivery payload: `src/main/java/com/cib/workflow/delivery/ExamDeliveryPayload.java`.
