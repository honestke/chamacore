# Threat model

**Assets:** members' money and its record (the ledger), loan decisions, members' phone
numbers, and the M-Pesa callback secret.

**Trust boundaries:**
- the internet and the API (OIDC tokens);
- Safaricom and the callbacks (path token, address list);
- the app and PostgreSQL;
- the app and Kafka.

Every control below is proved by a test that runs in CI against real PostgreSQL and Kafka.

| # | Threat (STRIDE) | Control | Test |
|---|---|---|---|
| 1 | **S** A caller with no token, or a forged one, uses the API | JWT resource server, default deny | `GroupsTest` · the API needs a signed-in user; `scripts/smoke.sh` |
| 2 | **I** An outsider finds or reads a group | Membership check first; 404 for non-members | `GroupsTest` · the creator becomes chair and other people cannot even see the group |
| 3 | **I** Members harvest each other's phone numbers | Phones shown to officials only | `GroupsTest` · phone numbers are visible to officials only |
| 4 | **E** A member makes themselves an official, or adds a second chair | Chair and secretary only; one chair | `GroupsTest` · only the chair and secretary add members, and there is one chair |
| 5 | **T** A member records money they never paid | Only the treasurer records cash; amounts are validated | `LedgerTest` · members cannot record money, and amounts are checked |
| 6 | **R** A double submit or retry pays twice | Idempotency key per posting | `LedgerTest` · the treasurer records contributions, once per idempotency key |
| 7 | **T** Someone edits or deletes history in the database | Append-only triggers | `LedgerTest` · the database refuses edits and deletes of posted money |
| 8 | **T** A bug or direct SQL creates money or moves it between groups | Deferred balance and same-group triggers | `LedgerTest` · the database refuses unbalanced and cross-group entries |
| 9 | **R** An official denies an action | Audit trail of every money action | `LedgerTest` · every money action is in the chair's audit trail |
| 10 | **I** Members read others' statements or loans | Own-only unless an official | `LedgerTest` · members see their own statement only; `LoanTest` · members see only their own loans, officials see all |
| 11 | **E** An official lends to themselves | Two approvals, never your own; one rejection ends it | `LoanTest` · officials cannot approve their own loans, and one rejection ends a request |
| 12 | **T** A loan is paid out unapproved, twice, or with money the group lacks | Approval, idempotency and cash checks under a lock | `LoanTest` · full loan life - limit, two approvals, disbursement, repayment |
| 13 | **S** A forged M-Pesa callback credits a member | Constant-time token, address list, shortcode; refusals audited | `MpesaTest` · callbacks need the secret token, a Safaricom address and our shortcode |
| 14 | **T** Safaricom retries cause double credit | TransID is the idempotency key | `MpesaTest` · a payment is recorded exactly once, even when Safaricom retries |
| 15 | **D** A mistyped account loses the money | Suspense account and unmatched receipts | `MpesaTest` · money is never lost - unknown members go to suspense, unknown groups are kept as receipts |
| 16 | **T** Malformed callbacks corrupt the ledger | Strict patterns; nothing is posted on refusal | `MpesaTest` · malformed callbacks are refused without touching the ledger |
| 17 | **I** Errors leak SQL or stack traces | Problem details only; security headers | `GroupsTest` · responses carry security headers and errors do not leak internals |
| 18 | **R** Events are lost, or sent for money that didn't move | Transactional outbox, at-least-once delivery with an event id | `EventsTest` · money movements are published to Kafka through the outbox, keyed by group |
| 19 | **I** Database or metrics are reachable from the internet | Private PostgreSQL; port 8081 not on the ingress | `infra/main.bicep`, CI Bicep lint; `scripts/smoke.sh` |

## Residual risks

- The app's database login owns the schema (see [SECURITY.md](../SECURITY.md)).
- Anyone holding both the callback token and an address on Safaricom's list could post
  callbacks. Rotate the token through Key Vault if it leaks, then re-register the URL.
- An official with legitimate access can still record false cash receipts. The audit
  trail, two-person loan approval and member statements make this detectable, not impossible.
