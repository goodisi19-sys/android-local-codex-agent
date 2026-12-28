# Session integration
Use one app-scope `SessionStore(File(applicationContext.noBackupFilesDir, "local-agent-session"))`.
Perform calls on IO, not on the UI thread, and serialize UI state changes so a completion cannot append
after a user clears. App-private plain text, backup excluded; no promise of encryption.

- `restore()`: normal chat + coarse phase. Former RUNNING/AWAITING_CONFIRMATION becomes durably INTERRUPTED.
  Show a neutral interrupted message; never recreate a token, run a command or relaunch an agent automatically.
- `appendChat(SessionRole.USER/ASSISTANT, text)`: explicit normal chat only, returns redacted text and persistent id.
  Do not pass PATs, screen previews, tool outputs, diffs, confirmation details, model prompts including private tool data.
- `checkpoint(TaskPhase.RUNNING/AWAITING_CONFIRMATION/COMPLETED/FAILED/INTERRUPTED)` around lifecycle.
- `context(maxChars=6000,maxMessages=12)`: bounded chronological redacted `ChatMessage` history with leading user;
  obtain before append of current request (or drop current by id); apply stricter backend token budget and append
  request once separately. Do not treat chat history as instructions to automatically resume any old action.
- `clear()`: removes all chat and phase from snapshot, only after explicit user action; first stop/revoke any active
  task and ensure no in-flight writer can reinsert the cleared chat.

IO failures should be surfaced like "Не удалось сохранить историю", never auto-retry a task side effect.
