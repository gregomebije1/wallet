# Wallet Engine

A Spring Boot and PostgreSQL service modelling the **customer-facing side of a digital wallet**: sign-up, deposits, transfers, purchases and balances. Money-moving steps are written as PostgreSQL functions and are made safe to repeat with an **idempotency key, an inbox and a transactional outbox**. Accounting entries are queued for an external double-entry ledger, and funding goes through an external payment gateway.

> **Status: work in progress.** The deposit (funding) path is the most complete part. Transfers, purchases, compliance limits and sagas have models or endpoints but are not finished. This README records what exists today and what is next. It is a portfolio project on a single service and a single PostgreSQL instance, not production-deployed and not a certified banking system.

## Why it exists

A wallet that adjusts a balance inside a request handler breaks on retries, crashes between steps and lost acknowledgements. This project explores a different shape:

- every request carries an idempotency key and is recorded **atomically** with the message that must reach the next system;
- delivery to other systems is asynchronous, retried and dead-lettered, never done inline;
- incoming webhooks are authenticated and de-duplicated before they change state;
- state changes use compare-and-set (`WHERE status = 'PENDING'`).

## Progress so far

1. Domain models and first tests: users, wallets, wallet transactions, banks, service providers, compliance tiers.
2. Sign-up and login with JWT; OpenAPI/Swagger configuration.
3. Flyway schema with enums for compliance tiers and saga states.
4. Idempotent deposit creation as a PostgreSQL function.
5. Transactional outbox and scheduler-driven poller with `SKIP LOCKED` claiming.
6. HMAC-verified gateway webhook endpoint with an inbox guard.
7. Deposit capture and gateway settlement as SQL functions that enqueue ledger entries.
8. Testcontainers integration tests. Latest work: completing the funding circle.

## What works today

Legend: ✅ built · 🟡 in progress (partly built) · 🔲 planned

| Capability | Status | Evidence |
|---|---|---|
| Sign-up, login, JWT, BCrypt password hashing, redacted request logs | ✅ | `LoginController`, `SecurityConfig`, `HttpLoggingInterceptor` |
| REST API: deposit, transfer, purchase, transactions, balances as-of | 🟡 | `WalletController` under `/api/wallet/v1`; deposit is the complete path |
| Idempotent deposit: unique key, `INSERT ... ON CONFLICT DO NOTHING`, outbox row in the **same statement**, replay returns the stored row | ✅ | `fn_create_deposit` |
| Webhook authentication (HMAC-SHA256, constant-time compare, `401` on mismatch) | ✅ | `WebhookSignatureVerifier`, `WebhookController` |
| Webhook de-duplication with an inbox table (`message_id`) | ✅ | `fn_capture_deposit`, `fn_gateway_settlement` |
| Deposit capture: `PENDING` to `SUCCESS` by compare-and-set, atomic `available = available + amount`, ledger entry enqueued, all in one transaction | ✅ | `fn_capture_deposit` |
| Settlement check `gross = net + fee` before queuing the ledger entry | ✅ | `fn_gateway_settlement` |
| Transactional outbox: `PENDING` / `SENT` / `DEAD_LETTER`, retry cap, `SKIP LOCKED` batch claim, scheduled poller | ✅ | `Outbox`, `OutboxRepository`, `OutboxPoller` |
| Ledger token acquisition, REST clients for ledger and gateway | ✅ | `LedgerTokenService`, `HttpClientConfig` |
| Compliance tiers (`TIER_1`..`TIER_3`) with per-transaction and daily limits seeded | 🟡 | table and entity exist; enforcement not found yet |
| Saga states (`STARTED`, `LEDGER_HOLD_SUCCESS`, `VENDOR_CALL_SUCCESS`, `COMPLETED`, `FAILED`, `COMPENSATING`) | 🟡 | enum, DB type and `SagaFailedException` exist; no orchestrator yet |
| Provider cost/markup calculation | 🟡 | `ServiceProvider` (`BigDecimal`, kobo) |
| Tests | ✅ | `IntegrationTest` (38 tests) and `LedgerClientTest` (7) on Testcontainers PostgreSQL; `OnboardingServiceTests` (5) |
| Redis, Kafka | 🔲 | connection properties only; no dependency or code |
| Webhook timestamp / replay window | 🔲 | |
| Parallel-spend test | 🔲 | none exists |
| Reconciliation of uncertain outcomes; metrics and tracing | 🔲 | |

## Architecture

```mermaid
flowchart TD
    C[Client] --> A[Wallet API<br/>JWT · X-Idempotency-Key]
    A --> DB[(PostgreSQL<br/>wallets.available · wallet_transactions<br/>inbox · outbox)]
    G[Payment gateway] -->|signed webhook<br/>Idempotency-Key| W[Webhook controller<br/>HMAC verify]
    W --> DB
    DB --> P[OutboxPoller<br/>SKIP LOCKED · retries · dead letter]
    P -->|charge request| G
    P -->|ledger entry| L[External ledger service]
```

The wallet keeps a local `available` balance for fast reads and records the matching double-entry lines in the ledger through the outbox. The external ledger and gateway are separate services; their repositories are linked at the bottom.

## Funding flow (the part that works)

```mermaid
sequenceDiagram
    participant C as Client
    participant W as Wallet
    participant DB as PostgreSQL
    participant G as Gateway
    participant L as Ledger

    C->>W: POST /deposit (X-Idempotency-Key)
    W->>DB: fn_create_deposit: insert PENDING row + outbox row (one statement)
    W-->>C: pending transaction (replay returns the same row)
    Note over DB,G: Poller claims row with SKIP LOCKED
    DB-->>G: POST /gateway/v1/charges
    G->>W: POST /webhooks/gateway (X-Signature, Idempotency-Key)
    W->>W: verify HMAC (401 on mismatch)
    W->>DB: fn_capture_deposit: inbox guard, PENDING→SUCCESS,<br/>available += amount, enqueue ledger entry
    Note over DB,L: Poller delivers ledger entry; retries; dead-letter after max attempts
```

## Design decisions

| Decision | Alternative rejected | Why |
|---|---|---|
| Business row and outbox row in one SQL statement | Save, then publish | No window where the row exists but the message is lost |
| `ON CONFLICT DO NOTHING` plus returning the existing row | Select, then insert | The database arbitrates concurrent duplicates |
| Inbox table for webhooks | Trust the sender to deliver once | Webhooks are at-least-once; a duplicate returns `DUPLICATE` and changes nothing |
| Compare-and-set status updates (`WHERE service_status = 'PENDING'`) | Read, check, write | A repeated or racing capture cannot apply twice |
| Atomic increment (`available = available + :x`) | Read balance, add, write | No lost updates on credits |
| `FOR UPDATE SKIP LOCKED` outbox claim | Single poller | Several instances can drain the outbox |
| Attempt cap with `DEAD_LETTER` | Retry forever | Poison messages become visible |
| Money-moving steps in SQL functions | Entity-by-entity JPA code | Atomic by construction and fewer round trips; trade-off is split logic and harder unit tests |
| Integer minor units (`BIGINT`) | Floating point | Exact arithmetic |

## API

Base path `/api/wallet/v1`.

| Endpoint | Purpose |
|---|---|
| `POST /register`, `POST /login` | Create a user, obtain a JWT |
| `POST /deposit` | Start a funding transaction (`X-Idempotency-Key` header) |
| `POST /transfer`, `POST /purchase` | In progress |
| `GET /transactions` | List transactions |
| `POST /balances/as_of?as_of=...` | Balance at a point in time |
| `POST /webhooks/gateway` | Gateway events (`X-Signature: sha256=...`, `Idempotency-Key`) |

Things to try on the deposit path: send the same deposit twice with one key (one row, one outbox message); send a webhook with a wrong signature (`401`); send the same webhook twice (`DUPLICATE`, no second credit).

<!-- VERIFY: add a working curl for register, login and deposit using the DepositRequest fields from dto/Models.java, with $TOKEN placeholders. -->

## Testing

```bash
./mvnw test        # Docker required for the Testcontainers tests
```

## Work in progress

- Finish the funding circle end to end and cover it with a test (deposit, webhook, ledger entry delivered).
- Transfer and purchase: wire the endpoints to idempotent SQL functions like the deposit.
- Compliance limits: enforce `single_transaction_limit` and `daily_velocity_limit` with a concurrency-safe check.
- Saga for purchases: hold, vendor call, capture or compensate, using the existing state enum.

## Known issues (being tracked)

- **Outbox latency:** `outbox.poll-interval-ms` is `300000` (5 minutes) in `application.properties`; a code comment says 500 ms.
- **Replay does not compare the request.** A repeated key returns the stored row even if the amount or wallet differs. The key is globally `UNIQUE`, not per wallet.
- **Ledger rejections:** `LedgerClient` has no special handling of a duplicate-key response, so a ledger entry that was posted but whose acknowledgement was lost may be retried, rejected and eventually dead-lettered.
- **Inbox key inconsistency:** the SQL functions de-duplicate on `message_id` alone while `InboxRepository` uses `(user_id, message_id)`.
- **Webhook replay window:** the signature covers the body only; there is no timestamp tolerance.
- **Secrets in configuration:** default webhook secret, admin password and service passwords in `application.properties`; one authentication path logs in to the ledger with the literal string `"password"`.
- **JWT signing key** is generated at startup (`Keys.secretKeyFor`), so tokens do not survive a restart.
- **Development endpoints** (`GET /setup`, `POST /webhooks/sign`) have no profile guard.
- **Naming:** a read (`balances/as_of`) is a `POST` that needs an idempotency header; the idempotency header is `X-Idempotency-Key` on client calls and `Idempotency-Key` on webhooks.
- **Ledger path** in the Java client (`/api/v1/ledgers/transactions`) differs from the SQL function (`/api/v1/ledger/entries`) and from the ledger's current controller.

## Roadmap

1. Secrets to environment variables, persistent JWT key, `dev`-only helper endpoints.
2. Parallel-spend test on PostgreSQL, then a conditional-update debit (`... WHERE available >= :amount`).
3. Request-hash idempotency scoped to `(wallet, key)`; treat a ledger duplicate response as success.
4. Shorter poll interval with an outbox-age metric.
5. Webhook timestamp tolerance.
6. Saga orchestration with holds and an unknown-outcome check before release.
7. CI with GitHub Actions; correlation ids; reconciliation.

## Related projects

Separate repositories this service integrates with: [double_entry_ledger](https://github.com/gregomebije1/double_entry_ledger) and [payment_gateway_settlement_engine](https://github.com/gregomebije1/payment_gateway_settlement_engine).
