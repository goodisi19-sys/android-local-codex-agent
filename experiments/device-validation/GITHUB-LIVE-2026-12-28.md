# Actual GitHub client evidence

Run 52329566386 at ff40c80d87814fb263341bdc78eceb25f45b97d9, all jobs success. Before fix, diagnostic 52329219712 failed both read-only and sandbox-write prior to HTTP with safe category invalid-token-validation. Official GitHub stateless installation tokens changed in 2026; source https://blog.github.com/changelog/2026-10-02-stateless-github-app-installation-tokens-rolled-out/ . Shared opaque header safety validation accepts the new ghs_ format without decoding, rejects whitespace/control/non-ASCII, retains legacy guard, redacts the entire token and validates Keystore reads/writes. 46/46 focused unit tests passed.

Actual HTTPS tests of production Kotlin GitHub client via JVM:
- fixed source branch and main SHA baseline; exact tree snapshot;
- one-time branch approval and creation; duplicate confirmation rejected;
- revoked commit proposal cannot write; exact approved commit succeeds once on dedicated dev/ci-sandbox/52329566386;
- actual blob SHA and file contents confirmed; separate readback of fixture commit ff9ca212f9d942abf1b3f69f8316d84b63c682c8;
- one-commit comparison, non-force operation; main and source branch unchanged;
- actual exact Actions run listing and jobs, read-only client refuses non-opt-in durable dispatch workflow;
- actual small artifact download and exact zip content.

No live workflow dispatch or release tested: main has no workflow definition; durable dispatch uses strict opt-in workflow/nonce and was tested with fake HTTP only. No Android Keystore device evidence; JVM client transport tests are separate from physical Android. Short-lived CI token never recorded or output, no user credentials in logs or repo.
