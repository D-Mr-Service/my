# Review 44 implementation tracking

This repository checkout is being updated incrementally against the supplied review. A design recommendation is not treated as implemented. The current increment only addresses a few first-stage items; the other items remain open. No claim is made that all 44 findings are fixed.

| Item | Status in this increment | Notes |
|---|---|---|
| 01 | Partially addressed | Removed plaintext values from application.yml; rotate any credentials that may have been live and inspect external history/backups. |
| 02 | Partially addressed | Checkpoint and sensitive-alias ciphers accept a new primary encryption key plus a protected legacy decrypt key; new writes use the primary. Configuration falls back to the prior model-config/database key unless `AGENT_DATA_ENCRYPTION_KEY` is set. Persistent model/embedding/network settings do not yet share this keyring, and migration/restore has not been run. |
| 03 | Partially addressed | Default ToolPolicy constructor now denies writes. No immutable task authorization lifecycle is yet wired through execution. |
| 04 | Partially addressed | Registration now isolates non-legacy write tools whose declared identity/verify/dedup contract has no executable readback plan mapping the same identity. Regression coverage added. Business-side idempotency guarantees and unknown-result reconciliation remain adapter responsibilities and are not established by this validation. |
| 05 | Partially addressed | Workflow repair learning now requires a matching shared identity argument between the write and baseline read; regression coverage rejects write B/read A. Relational cross-object verification rules are not implemented. |
| 06 | Open | Chat-store sensitive data encryption/redaction and retention not implemented. |
| 07–14 | Open | Unified directory/project registration and related validation not implemented. |
| 15 | Partially addressed | Existing calculator skill body is included while retaining web-research; fixed catalog-size checks now expect 22 and assert both IDs. Tests could not run because Java/Maven are unavailable. |
| 16–44 | Open | Not addressed by this increment. |

## Files changed

- `my/apps/src/main/resources/application.yml`
- `my/apps/src/main/java/com/exchange/dmr/cn/agent/security/tool/ToolPolicy.java`
- `my/apps/src/main/java/com/exchange/dmr/cn/agent/skill/store/ManagedSkills.java`
- `docs/agent/CHANGELOG.md`
- `docs/agent/INSTALL.md`
- `docs/agent/TEST-REPORT.md`

## Verification

See [TEST-REPORT.md](TEST-REPORT.md). Build and tests remain unverified. No production database, middleware, model, or external business project was accessed.
