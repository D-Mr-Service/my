# Agent platform changes

## Unreleased

- Removed plaintext passwords from `my/apps/src/main/resources/application.yml`; configure `DB_PASSWORD`, `REDIS_PASSWORD`, `ELASTICSEARCH_PASSWORD`, `RABBITMQ_PASSWORD`, `PYTHON_DEV_PASSWORD`, and `PYTHON_DEPLOYMENT_PASSWORD` in the deployment secret environment. No secret rotation or credential validity check was performed here.
- Changed the default `ToolPolicy(records, task)` constructor to deny writes. Callers that explicitly pass `writes=true` retain the legacy explicit override; task authorization is not yet fully propagated from user intent and this does not replace a complete authorization design.
- Registered the existing calculator skill body in the built-in skill catalog, retaining `web-research`, and updated fixed catalog-size assertions to 22 with explicit skill-ID checks.
- Tightened workflow repair evidence association: baseline reads must match a shared target identity argument with the write, with a regression assertion for mismatched targets.
- Non-legacy project write declarations are now isolated at registration unless the write tool provides an executable readback plan for the declared verifier and identity.

## Validation

See [TEST-REPORT.md](TEST-REPORT.md). Changes are not yet fully validated because Maven is not installed in this environment.
