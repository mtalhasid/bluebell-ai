# Bluebell AI

A multi-tenant RAG assistant with cited answers, hybrid retrieval, and a live UI Builder. Built with Java, Spring Boot, Vector DB, and Groq.

**Live demo:** [usebluebell.ai.studio](https://usebluebell.ai.studio)

## Overview

Bluebell gives each user a private knowledge base built from their documents. Ask questions, explore cited passages, and follow up in context. Its UI Builder turns prompts into interactive interfaces you can preview and refine.

| Area | Stack |
| --- | --- |
| Runtime | Java 21, Spring Boot 4 |
| Authentication | Google OAuth2, JWT |
| Database | PostgreSQL |
| Retrieval and cache | Vector DB (hybrid dense + keyword, with a dense relevance gate), Redis |
| AI and parsing | Groq, Apache Tika |

## Demo

### Chat and RAG

Upload documents and ask questions about them.

<img src="docs/recordings/main.gif" width="100%" alt="Bluebell chat demo">

### Sources and citations

Review cited passages from uploaded documents.

<img src="docs/recordings/sources.gif" width="100%" alt="Cited sources demo">

### UI Builder

Generate and edit a live HTML interface.

<img src="docs/recordings/ui-builder.gif" width="100%" alt="UI Builder demo">

## Features

- **Grounded, multi-tenant RAG:** answers use the current user's documents, with optional per-document scope.
- **Hybrid retrieval:** a dense score gate enforces the 0.65 relevance threshold, then dense and keyword search rank the accepted chunks.
- **Verifiable answers:** citations link responses to retrieved passages, and a refusal guardrail makes the assistant decline when sources don't support an answer.
- **Context-aware follow-ups:** recent conversation is used to resolve references and search with a standalone question.
- **Answer controls:** choose Short, Auto, or Detailed. Short and Auto cost 1 daily credit, and Detailed costs 3.
- **Live chat:** status steps and answer text stream as they are generated, followed by citations for supported answers. Past conversations can be searched and resumed.
- **Interactive UI Builder:** generate standalone HTML, preview it, inspect the code, and iterate with follow-up edits.
- **Async ingestion:** uploads return immediately and move through PENDING, PROCESSING, READY, or FAILED.

## Architecture

```mermaid
flowchart LR
  browser["Browser"] -->|JWT| api["Spring Boot API"]
  api --> postgres[("PostgreSQL")]
  api --> redis[("Upstash Redis")]
  api -->|Upload| ingestion["Parse and chunk"]
  ingestion --> vector[("Upstash Vector<br/>One namespace per user")]
  api -->|Question| vector
  vector -->|Ranked chunks| api
  api -->|Prompt and chunks| groq["Groq"]
  groq -->|Stream| api
  api -->|SSE| browser
```

## Design decisions

- **Upstash Vector with hosted embeddings:** no separate embedding API to run or rate-limit. Deleting a document removes its vectors by ID prefix.
- **Dense gate before hybrid ranking:** hybrid scores are rank-based (about 0.02 to 0.03), so they cannot measure relevance. The dense similarity score decides whether to answer, and hybrid search orders the chunks that pass.
- **Per-user namespaces:** each user's vectors live in their own namespace, so one user's questions never search another user's documents. Checked manually with two accounts.
- **Async ingestion with a status column, no message broker:** ingestion is a single background step, so a broker would add moving parts without a benefit.
- **No LangChain4j or Spring AI:** neither has an Upstash Vector adapter, and the pipeline is short enough to keep explicit.

## Results

Retrieval-only evaluation (no LLM calls) on a test corpus of four documents and 37 questions (26 relevant, 11 off-topic), with 800-character chunks, a 0.65 dense relevance threshold, and a 0.15 relative score cutoff.

| Mode | Hit@1 | Hit@3 | Hit@5 | MRR | Relevant blocked | Off-topic blocked | Latency p50 / p95 (ms) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Dense | 23/26 | 26/26 | 26/26 | 0.936 | 0/26 | 5/11 | 516 / 728 |
| Hybrid (dense gate + hybrid ranking) | 24/26 | 26/26 | 26/26 | 0.962 | 0/26 | 5/11 | 997 / 1543 |

Reports: [dense](docs/eval/retrieval-evaluation-20261201-145505-13453a28ca3a-answer-check.csv), [hybrid](docs/eval/retrieval-evaluation-20261201-145740-13453a28ca3a-answer-check.csv).

## Getting started

**Requirements:** Java 21 and Maven, or the Maven wrapper included in this repository.

Copy `.env.example` to `.env` and replace its placeholders with your own settings. The application reads:

| Variable | Purpose |
| --- | --- |
| `DB_URL`, `DB_USER`, `DB_PASSWORD` | Supabase PostgreSQL connection. Use the Session Pooler on port `5432`, not the Transaction Pooler on port `6543`. |
| `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD` | Upstash Redis connection over TLS. |
| `UPSTASH_VECTOR_REST_URL`, `UPSTASH_VECTOR_REST_TOKEN` | Upstash Vector REST credentials. |
| `JWT_SECRET` | JWT signing key. Use at least 32 characters. |
| `GROQ_API_KEY` | Groq chat and UI Builder requests. |
| `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET` | Google OAuth2 credentials. |
| `CHAT_DAILY_LIMIT` | Per-user daily chat-credit budget (default: `10`). |
| `RAG_SIMILARITY_THRESHOLD` | Dense relevance threshold (default: `0.65`). |
| `RAG_RELATIVE_SCORE_CUTOFF` | Drop chunks more than this score difference below the top chunk (default: `0.15`). |

Start the application on Linux or macOS with `./mvnw spring-boot:run`, or on Windows with `.\mvnw.cmd spring-boot:run`. The API listens on `http://localhost:8080`. Check it with `GET /api/v1/health`.

To deploy, set the same environment variables in Render's service settings.

## Docs

| Document | Contents |
| --- | --- |
| [API](docs/api.md) | API routes and streaming events |
| [Infrastructure](docs/infrastructure.md) | Infrastructure provisioning notes (Terraform and Ansible) |

## Testing

For manual API testing, use [src/test/api.http](src/test/api.http).