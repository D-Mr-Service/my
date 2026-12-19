# Agent test report

## Current branch baseline

Repository: `D-Mr-Service/my`, branch `arena/2df51729-my`, base commit `371cdffb043eb0a40231bf30e76b7fc560c838d0`.

## This change

- Attempted `mvn -Pagent-tests -pl apps -am test` from `my/`.
- Result: not run; command failed immediately because `mvn` is unavailable (`/bin/bash: mvn: command not found`).
- No claim of compilation or test success is made.

## Manual checks

- Confirmed all six password fields in `my/apps/src/main/resources/application.yml` now use distinct environment-variable references.
- Confirmed existing web research skill definition remains and the existing calculator skill definition is added to the built-in catalog.
- Added regression assertions for default-deny `ToolPolicy`, rejecting project write declarations without an executable readback mapping, preventing a mismatched write/read target from becoming an observed-repair episode, and checkpoint reads across a key rotation. These tests have not run because Java and Maven are unavailable.
- Security change only makes the two-argument `ToolPolicy` constructor deny writes by default. Explicit `writes=true` callers remain possible and full task-scoped authorization still needs implementation.
