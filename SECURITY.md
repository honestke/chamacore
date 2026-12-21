# Security

## Reporting a vulnerability

Please use a private GitHub security advisory ("Report a vulnerability") rather than a
public issue. Expect a reply within 3 working days.

## Controls

| Area | Control | Where |
|---|---|---|
| Authentication | OIDC bearer JWTs only: issuer and audience are checked, and a token without a subject is refused. The service is stateless, with no sessions or cookies | `SecurityConfig`, `group/Api.kt` |
| Default deny | Only `/api/**` (authenticated) and the two M-Pesa callbacks are reachable; every other path is denied | `SecurityConfig` |
| Authorisation | Every group action looks up the caller's membership first. Outsiders get 404, so they cannot learn that a group exists. Roles are checked per action, and members see only their own statements and loans | `Access`, `Payments`, `GroupApi` |
| Separation of duties | Two different officials must approve a loan, and borrowers cannot approve their own. Only the treasurer records cash or pays out loans. Only the chair reads the audit trail | `Payments.decide`, `Payments.disburse` |
| Ledger integrity | Deferred database triggers refuse any entry that doesn't sum to zero, has no lines, or touches another group's accounts. Journal, decisions, receipts and audit rows are append-only: UPDATE, DELETE and TRUNCATE raise errors | `V1__schema.sql` |
| Exactly-once money | Every posting has a unique `(group, idempotency key)`. M-Pesa uses the TransID; cash postings and payouts need an `Idempotency-Key` header. Postings in a group are serialised by an advisory lock, so balance checks cannot race | `Ledger.post` |
| M-Pesa callbacks | Secret token in the path, compared in constant time; caller address must be on Safaricom's list; shortcode must match. Refusals are audited. The address comes from Tomcat's RemoteIpValve, which trusts `X-Forwarded-For` only from internal proxies | `MpesaController`, `application.yml` |
| Input validation | Bean Validation on every request. Amounts are exact decimals: at most 2 places, positive, and capped at KES 1,000,000. TransID and account references are matched against strict patterns | `Api.kt`, `Money`, `AccountRef` |
| Data minimisation | Phone numbers are shown to officials only. Errors are problem details with no stack traces or SQL. The audit log keeps only the first 40 characters of an unmatched reference | `GroupApi`, `ErrorHandler` |
| Headers | `Content-Security-Policy: default-src 'none'`, `X-Frame-Options: DENY`, `nosniff`, `no-referrer` | `SecurityConfig` |
| Events | Transactional outbox: an event is written only if the money moved, and it is sent at least once with an `eventId` for de-duplication. Kafka producer uses `acks=all` and idempotence | `Outbox`, `OutboxRelay` |
| Network (Azure) | PostgreSQL has no public endpoint (VNet-integrated, private DNS, TLS required). Management port 8081 is not on the ingress. Event Hubs is reachable only with a Send/Listen key held in Key Vault | `infra/main.bicep` |
| Secrets | Key Vault with RBAC and purge protection; read through a managed identity; never in the image, the parameters file or the repository | `infra/` |
| Runtime | Non-root (UID 10001) JRE image. Compose runs it with a read-only root, all capabilities dropped and `no-new-privileges` | `Dockerfile`, `docker-compose.yml` |
| Supply chain | Dependabot for Gradle, Actions and Docker. CI builds the image and checks that it runs as non-root and refuses unauthenticated access | `.github/` |

## Known limits

- **Database role.** The app connects as the database owner, so the append-only triggers
  are the last line of defence. A production deployment should run Flyway as the owner
  and the app as a role with only `SELECT, INSERT` on ledger tables and no `TRUNCATE`.
- **Callback addresses.** Safaricom's address list changes from time to time. Keep
  `MPESA_ALLOWED_CIDRS` current, or the callbacks will be refused (and audited as such).
- **SMS sender.** The included sender only logs. Plug in a real provider, and keep message
  text free of balances if phones are shared.
