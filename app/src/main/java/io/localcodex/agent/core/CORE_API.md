# Core API for the Android UI

Package: `io.localcodex.agent.core` (no Android/UI dependencies).

1. Construct `LocalChatClient("http://127.0.0.1:<port>/v1/chat/completions", modelId, token?)`. The optional token is sent only in the HTTP Authorization header; the client never logs it or includes it in model messages. Only localhost HTTP is accepted.
2. Set the workspace root to an app-owned directory and create `WorkspaceTools(root)`. Only relative paths under that root are available. Reads are bounded and common credential-shaped values are masked. There is deliberately no shell or app-control tool.
3. Give measured `BackendOutcome` values to `ModelRouter.choose(...)`; use only actual test results. `acceleratorProven` is evidence metadata, not inferred from a requested backend.
4. Construct `BoundedAgentLoop(client, workspace)` and call `run(userText)`. It returns `AgentTurn`. Render `MESSAGE`/`FINAL` text. For `NEEDS_CONFIRMATION`, show the exact `ConfirmationRequest.summary` in the UI and require a user tap. On explicit approval, call `loop.confirm(confirmation.token)` directly. The opaque token is issued for the frozen exact payload, valid for 120 seconds and consumed once. The model is not called again during confirmation. Call `loop.reject(token)` on rejection, dismissal, or cancellation. Keep the same loop and workspace instance for confirmation. The workspace synchronizes confirmation/revocation, checks cancellation immediately before atomic replacement, and rejects stale file state. A revocation that wins the lock prevents commit; after the commit finishes it cannot undo the write.
5. Treat all model text as untrusted display content. Do not execute it as code/HTML. Agent loop caps tool rounds and file output; the confirmation UI is outside model control.

This is core-only. Host app wiring, Android permissions, UI, local model runtime loading, and instrumentation/device verification remain the integrating app's responsibility.
