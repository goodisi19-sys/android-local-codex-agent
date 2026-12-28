# GitHub host integration

Use `AndroidKeystoreTokenStore(applicationContext)` as both token UI storage and `GitHubTokenProvider`; call `save()` only after the user deliberately pastes a PAT, and `clear()` on disconnect. Never put a PAT in a model prompt, tool result, exception, analytics, or log. The token can be classic or fine-grained; minimum useful scopes are read-only repository metadata/content/actions plus `contents:write` for branch creation and `actions:write` for workflow dispatch. Avoid requesting write scopes until those features are explicitly enabled.

Construct `GitHubClient(tokenStore, approvals = gate)`. `identity`, `repositories`, `file`, and `workflowRuns` are read operations. `createBranch` and `dispatchWorkflow` require `GitHubApprovalGate.consume` to return true for the exact typed mutation; default is `DenyWritesByDefault`. A host gate should show repo, ref/workflow, and dispatch inputs to the user and consume a fresh, one-use approval. Do not auto-approve, reuse an approval, or treat generic app permission as consent. There is intentionally no push, merge, delete, or arbitrary HTTP API.

`downloadArtifact` accepts an artifact ID obtained from the selected repository's Actions runs. It follows at most one API redirect, checks HTTPS and a narrow GitHub/Azure artifact-host allowlist, and sends no Authorization header to the artifact host. It is size limited (50 MiB default; 200 MiB maximum). API calls use the fixed `api.github.com` origin, disable redirects, have bounded timeouts and response sizes.

Example:

```kotlin
val tokenStore = AndroidKeystoreTokenStore(applicationContext)
val github = GitHubClient(tokenStore, approvals = userApprovalGate)
val me = github.identity()
val repos = github.repositories()
val source = github.file(RepoRef("owner", "repo"), "README.md")
```
