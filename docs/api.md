# API

This page lists the HTTP endpoints the backend exposes. On your machine the base URL is `http://localhost:8080`.

Routes `/api/v1/health`, `/api/v1/auth/refresh`, and `/api/v1/auth/logout` are public (along with Google OAuth2 login at `/oauth2/authorization/google`). Everything else expects a header in this form:

`Authorization: Bearer <accessToken>`

Use the refresh token only on `/api/v1/auth/refresh` and `/api/v1/auth/logout`.

## Public routes

| Method | Path | What it does |
| --- | --- | --- |
| GET | `/api/v1/health` | Returns a simple up status. |
| POST | `/api/v1/auth/refresh` | Rotates tokens. Body field is `refreshToken`. |
| POST | `/api/v1/auth/logout` | Clears the stored refresh token. Body field is `refreshToken`. |

## Authenticated routes

| Method | Path | What it does |
| --- | --- | --- |
| GET | `/api/v1/auth/me` | Returns the logged-in user. |
| POST | `/api/v1/documents` | Uploads a file (`multipart/form-data` field `file`) and starts async ingestion (`202 Accepted`). |
| GET | `/api/v1/documents` | Lists the user's documents (paginated). |
| GET | `/api/v1/documents/{id}` | Returns document status and metadata. |
| DELETE | `/api/v1/documents/{id}` | Deletes a document and its vectors. |
| POST | `/api/v1/chat/stream` | Streams chat status, answer tokens, and (for non-refusals) citations as server-sent events. |
| GET | `/api/v1/chat/sessions` | Lists the user's sessions. You can pass a `search` query. |
| GET | `/api/v1/chat/history/{sessionId}` | Returns messages in that session. |
| DELETE | `/api/v1/chat/history/{sessionId}` | Deletes that session. |
| POST | `/api/builder/stream` | Streams standalone HTML UI generation or edits as server-sent events. |

### Streaming chat events

`POST /api/v1/chat/stream` emits optional `status` events, then a `meta` event containing only `sessionId`, followed by live `token` events. A completed non-refusal answer emits a JSON-array `citations` event immediately before `done`. Empty-context and model refusals omit `citations`. If generation errors mid-stream, an `error` event is sent and the stream closes without `citations` or `done`.
