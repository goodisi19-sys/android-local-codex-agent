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

## Reviewed mutations and run-scoped artifacts
For UI integration prefer the concrete preview API over the legacy injected callback:
- `prepareBranch(repo, branch, fromBranch)`, `prepareCommit(repo, branch, path, content, message)`, `prepareDispatch(repo, workflow, branch, inputs)` perform only reads and return immutable preview values. Display **every** field except the opaque token; commit preview includes the full old and new bounded UTF-8 contents and base file SHA. Branch and dispatch previews contain the reviewed commit SHA.
- Retain the same client and preview in trusted host state (never pass the token to the model). On an explicit user button tap call `executeApproved(preview.token)`; rejection calls `rejectPreview(preview.token)`. A token is consumed exactly once, expires after five minutes, and a new preview invalidates the last one.
- Main/master and the repository's API-reported default branch are prohibited targets. A stale SHA or conflict fails closed; never auto-retry a write. A branch default or branch head might change remotely between validation and execution; GitHub rulesets are recommended to protect production branches.
- `artifacts(repo, runId)` lists artifacts of exactly one run. Use `downloadRunArtifactToFile(repo, runId, artifactId, appPrivateDirectory, target)` to stream to a new file under app-private storage. It validates run membership, expiry, reported size and redirect host, sends no bearer to redirect, never extracts or installs the artifact, and deletes incomplete temp files. `downloadRunArtifact` is the bounded in-memory alternative for small artifacts.

Commit reviews now include `branchHeadSha`: display it with `baseSha` (file blob SHA). Initial read uses the exact branch head SHA and the approval operation revalidates the named branch's exact ref and unchanged head immediately before submitting the Contents API write. Any changed head requires a fresh review. The Contents API still uses the blob SHA for atomic same-file concurrency. GitHub itself is the final authority; unrelated concurrent branch updates occurring after preflight cannot be excluded atomically by the Contents API.
