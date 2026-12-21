# ChamaCore

[![CI](https://github.com/honestke/chamacore/actions/workflows/ci.yml/badge.svg)](https://github.com/honestke/chamacore/actions/workflows/ci.yml)

Core banking for chamas (savings groups). Members pay contributions and loan
repayments through an M-Pesa paybill. Officials approve and pay out loans, and
every shilling moves through a double-entry ledger that the database itself
keeps balanced and append-only.

**Stack:** Kotlin 2.5 · Spring Boot 4.2 · JDK 25 (virtual threads) · PostgreSQL 18 · Kafka ·
Azure Container Apps, Database for PostgreSQL (private network), Event Hubs, Key Vault, in Bicep.

## What a group gets

- **Contributions by M-Pesa.** A member pays to the paybill with account
  `<GROUP CODE>.<member no>`, for example `MWANGAZA.4`. The payment lands in their
  savings exactly once, even when Safaricom retries the callback.
- **Loans with checks and balances.** A member can borrow up to their savings ×
  the group's multiple. Two officials must approve, and nobody can approve their own loan.
  The treasurer pays out only if the group has the cash. Interest is flat, monthly, and
  rounded half up to the cent.
- **Repayments by M-Pesa:** account `<GROUP CODE>.<member no>.LOAN`. Paying
  more than the loan balance puts the extra into the member's savings.
- **No lost money.** A payment for an unknown member goes to a suspense account. A
  payment for an unknown group is kept as an unmatched receipt for follow-up.
- **Statements and an audit trail.** Each member sees their own statement. Officials see
  the group's trial balance, and the chair sees who did what and when.
- **Events.** Every money movement is published to Kafka (`chama.events`, keyed by group)
  through a transactional outbox. A consumer sends members an SMS receipt.

## How it fits together

```
 Safaricom C2B ──► /mpesa/c2b/{token}/confirmation ─┐
                                                    ├─► Ledger (PostgreSQL) ──► outbox ──► Kafka / Event Hubs ──► SMS, reporting
 Members & officials ──► /api/** (OIDC bearer JWT) ─┘        │
                                                             └─ triggers: balanced, same-group, append-only
```

| Package | Responsibility |
|---|---|
| `ledger` | Accounts, journal entries and lines; idempotent posting under a per-group advisory lock; balances and statements |
| `group` | Groups, members, roles (chair, treasurer, secretary, member); the REST API |
| `loan` | Contributions, the loan lifecycle, repayments |
| `mpesa` | C2B validation and confirmation callbacks; account-number parsing |
| `events` | Outbox, relay to Kafka, notification consumer |
| `audit` | Append-only audit log |

## API

All `/api` endpoints need a bearer JWT from your OIDC provider. The token's `sub` is the
user's identity. Amounts are in shillings with up to two decimals.

| Method and path | Who |
|---|---|
| `POST /api/groups` | Anyone signed in; they become chair |
| `GET /api/groups/{id}` | Members |
| `GET /api/groups/{id}/members` | Members (phone numbers shown to officials only) |
| `POST /api/groups/{id}/members` | Chair, secretary |
| `POST /api/groups/{id}/contributions` | Treasurer (cash), `Idempotency-Key` header required |
| `GET /api/groups/{id}/members/{memberId}/statement` | That member, officials |
| `GET /api/groups/{id}/balances` | Officials |
| `GET /api/groups/{id}/audit` | Chair |
| `GET /api/groups/{id}/loans`, `POST …/loans` | Members (members see only their own) |
| `POST …/loans/{loanId}/decisions` | Officials, not on their own loan |
| `POST …/loans/{loanId}/disbursement` | Treasurer, `Idempotency-Key` header required |
| `POST /api/groups/{id}/repayments` | Treasurer (cash), `Idempotency-Key` header required |

Errors are RFC 9457 problem details with a stable `code`, such as `over_limit`,
`insufficient_funds`, `already_decided` or `overpayment`.

## Run it locally

You need JDK 25, Gradle 9.9 and Docker.

```bash
docker compose up -d                      # PostgreSQL and Kafka
export OIDC_ISSUER_URI=https://<your-keycloak>/realms/chamacore
export MPESA_CALLBACK_TOKEN=$(openssl rand -hex 32)
gradle bootRun
```

To run the whole stack in containers, use `docker compose --profile full up --build`.
Health and metrics are on port 8081, which is never published.

```bash
gradle check    # unit and integration tests on real PostgreSQL and Kafka (Testcontainers), 80% coverage gate
```

### Settings

| Variable | Default | Meaning |
|---|---|---|
| `DATABASE_URL`, `DATABASE_USER`, `DATABASE_PASSWORD` | local | PostgreSQL |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | Kafka (or Event Hubs with the `azure` profile) |
| `OIDC_ISSUER_URI`, `OIDC_AUDIENCE` | | Token issuer and required audience |
| `MPESA_SHORTCODE` | | Your paybill; callbacks for other shortcodes are refused |
| `MPESA_CALLBACK_TOKEN` | **required** | 32+ random characters, used in the callback URL path |
| `MPESA_ALLOWED_CIDRS` | Safaricom's published addresses | Who may call the callbacks |

## Deploy to Azure

```bash
az group create -n chamacore -l southafricanorth
export CHAMACORE_DB_PASSWORD=... CHAMACORE_MPESA_TOKEN=$(openssl rand -hex 32)
az deployment group create -g chamacore --parameters infra/main.bicepparam
```

This creates a user-assigned managed identity and a virtual network. PostgreSQL Flexible
Server runs on a private subnet with TLS required. Event Hubs (Standard, Kafka
protocol) gets the `chama.events` hub. Key Vault uses RBAC and purge protection, and the
app reads its secrets from there through the identity. The Container Apps environment runs
the app with probes on port 8081 and scales from 1 to 5 replicas. The deployment outputs
the C2B confirmation URL to register with Safaricom.

## Security

See [SECURITY.md](SECURITY.md) and the [threat model](docs/threat-model.md). Each threat
in the model is linked to the test that proves its control.

## License

Proprietary. All rights reserved.
