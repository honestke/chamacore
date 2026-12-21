# Changelog

## 0.1.0 — 2026-12-21

First release.

- **Ledger:** double-entry, with balance, group and append-only rules enforced by the database.
- **Groups and access:** members, four roles and OIDC authentication.
- **Money in:** contributions, by cash through the treasurer or by M-Pesa paybill (C2B validation and confirmation).
- **Loans:** savings-based limits, two-official approval, payouts checked against cash, repayments by cash or M-Pesa.
- **Reporting:** member statements, trial balance, chair's audit trail.
- **Events:** Kafka through a transactional outbox, plus SMS receipts.
- **Delivery:** container image, Docker Compose stack, Azure infrastructure in Bicep.
- **CI:** tests on real PostgreSQL and Kafka with an 80% coverage gate (currently 93%), Bicep lint, and a container smoke test.
