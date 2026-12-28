# Core API for the Android UI

Package: `io.localcodex.agent.core` (no Android/UI dependencies).

1. Construct `LocalChatClient("http://127.0.0.1:<port>/v1/chat/completions", modelId, token?)`. The optional token is sent only in the HTTP Authorization header; the client never logs it or includes it in model messages. Only localhost HTTP is accepted.
2. Set the workspace root to an app-owned directory and create `WorkspaceTools(root)`. Only relative paths under that root are available. Reads are bounded and common credential-shaped values are masked. There is deliberately no shell or app-control tool.
3. Give measured `BackendOutcome` values to `ModelRouter.choose(...)`; use only actual test results. `acceleratorProven` is evidence metadata, not inferred from a requested backend.
4. Construct `BoundedAgentLoop(client, workspace)` and call `run(userText)`. It returns `AgentTurn`. Render `MESSAGE`/`FINAL` text. For `NEEDS_CONFIRMATION`, show the exact `ConfirmationRequest.summary` in the UI and require a user tap. On explicit approval, call `loop.confirm(confirmation.token)` directly. The opaque token is issued for the frozen exact payload, valid for 120 seconds and consumed once. The model is not called again during confirmation. Call `loop.reject(token)` on rejection, dismissal, or cancellation. Keep the same loop and workspace instance for confirmation. The workspace synchronizes confirmation/revocation, checks cancellation immediately before atomic replacement, and rejects stale file state. A revocation that wins the lock prevents commit; after the commit finishes it cannot undo the write.
5. Treat all model text as untrusted display content. Do not execute it as code/HTML. Agent loop caps tool rounds and file output; the confirmation UI is outside model control.

This is core-only. Host app wiring, Android permissions, UI, local model runtime loading, and instrumentation/device verification remain the integrating app's responsibility.

## Scoped repository tools

Host injects a `ScopedAgentTools` in the loop constructor using the explicitly selected repository and development branch. Model cannot choose destination, credentials, branch, URL, or arbitrary endpoints. Supported operations: list, read path, prepare one full file commit, prepare one workflow dispatch. Read adapter entries must be redacted and bounded by host; model data is labeled untrusted. Mutation adapter returns `ScopedMutation(preview, commit, revoke)` with immutable captured inputs; complete destination preview must identify selected repository/branch and stale-state checks, and callback must check cancellation before submitting the remote mutation. Core adds exact payload preview, random one-use 120-second token, same `confirm(token,cancelled)` direct execution and `reject(token)` revocation. After submit, network failure is ambiguous; never assert success unless remote confirms. Revocation callback runs on rejection, expired use/pruning, aborted preparation, or completion.

## Bounded workspace discovery

- `{"type":"tool","tool":"workspace.list","arguments":{"path":""}}` lists visible immediate children in the selected workspace directory, returning exact workspace-relative paths; empty path or `.` selects workspace root.
- `{"type":"tool","tool":"workspace.search","arguments":{"path":"","query":"literal text"}}` recursively searches small, valid UTF-8 files within the selected directory (literal, case-sensitive, no regex). Reports exact relative path, one-based line number and redacted excerpt.
- Discovery never follows symlinks, never exposes hidden or known credential paths, and refuses path traversal. It examines at most 192 entries, 6 nested levels, 64 KiB/file and 256 KiB combined content, 20 results and 600 UTF-8 content bytes (+ fixed limit notice). Result limits are explicitly marked. Best-effort credential masking is not a general detector of all secrets; do not put secret files in the agent workspace.
- Read-only tools need no mutation confirmation. Cancellation is checked during traversal and reads; model receives bounded results labeled untrusted, without executable or network operations.

`repo.status` accepts exactly empty arguments and returns a bounded, redacted, untrusted summary of the host-selected branch's status. Adapter default reports unavailable. No raw workflow logs, no additional branch or repository parameters, and no mutations.

### Confirm and continue

`confirmAndContinue(token, cancelled, paused)` consumes the single-use token, performs the frozen mutation once, then resumes the same sanitized transcript using only the remaining original model-call budget. The verified host result is appended as untrusted data; each new mutation requires a fresh exact confirmation. Legacy `confirm` remains commit-only. Display `AgentTurn.verifiedActionResults` independently even when continuation errors or is cancelled. Reject, expiry and a new task clear pending state. There is no automatic retry of ambiguous network mutations.

`VerifiedActionJournal` stores a bounded ledger (128 latest) of redacted host-confirmed results using task identity and one-way receipt ID, not approval token. Write synchronously after a successful host operation and before any model continuation. Duplicate receipt IDs are idempotent and conflicting data rejected. Persistence failure is separate from operation success; restore shows records only, never replays mutations. A process kill in the interval before the journal write may still leave uncertain external state; investigate GitHub instead of retrying automatically. UI binds exact dialog ID to the pending token and clears stale/expired approvals. A task exhausting its model-call budget is PARTIAL, even if its final approved action succeeded.
