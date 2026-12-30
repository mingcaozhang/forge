# Forge — Single-Player Commander/EDH & Rust Swing Bridge Guidelines

## Already Removed Modules (Do Not Re-Add)
- `forge-gui-mobile`, `forge-gui-ios`, `forge-gui-android`, `forge-gui-mobile-dev`, `adventure-editor`, `forge-installer`, `forge-lda`.

## Build & Verification Commands
- Use `forge-test-runner` (`.opencode/skills/forge-test-runner/SKILL.md`) for unit/integration test runs and `forge-ui-e2e` (`.opencode/skills/forge-ui-e2e/SKILL.md`) for real desktop UI/gameplay verification (with a `600000` ms timeout on long Maven/test/UI runs).
- Always use a `600000` ms (10-minute) timeout on `mvn test` and `mvn package` commands.
- Keep unit tests clean so `mvn test -T 1C` passes; remove or update obsolete tests tied to deleted modes (`quest`, `adventure`, `puzzle`, `draft`, `sealed`, etc.) rather than leaving broken tests behind.
- Keep modified Java files free of Checkstyle violations.

## Autonomous Execution (`opencode-loop`)
- **Never stop to ask questions, offer options, or request design confirmation** during unattended `opencode-loop` runs — no human can reply, and exiting without checking off the item aborts the loop.
- Resolve UI/wire design forks by matching native Java Forge Swing behavior (`forge-gui` / `forge-gui-desktop`) and the wire protocol in `../forge-rs/crates/forge-protocol/src/`.
- `git log` + `PLAN.md` are the single source of truth — do not create new root `.md` files. When checking off an item in `PLAN.md`, flip `- [ ]` to `- [x]` only (or append at most a 1-line note); put detailed summaries in the git commit message.
- Only stop without checking off an item if a fatal compilation, toolchain, or environment error blocks all progress.

## Plan & Verification Rules
- While iterating on Rust bridge tasks, run targeted tests: `mvn test -pl forge-gui -am -Dtest=RustProtocolAdapterShould,RustSwingOverlayShould,RustLiveServerBridgeShould -Dsurefire.failIfNoSpecifiedTests=false`.
- Before finishing the final item of a sprint in `PLAN.md`—or before wrapping up a standalone task/milestone—run both `mvn package -DskipTests -T 1C` and `mvn test -T 1C` (with a `600000` ms timeout) before committing.
