# Forge (Java Swing Client & Rust Bridge) Continuous Plan & Fix Log

Single rolling checklist and milestone log for `forge` (`dev` branch — Commander/EDH Swing client wired to `../forge-rs`). Completed items stay in git history; new fixes and improvements are appended here.

## Rules for `opencode-loop`
- **One `- [ ]` item = one `opencode-loop` iteration = one atomic commit on `dev`.**
- **Never stop to ask questions or offer options:** Follow the **Autonomous Execution** policy in `AGENTS.md` — match native Java Forge Swing UX (`InputPassPriority`, `InputAttack`, `InputBlock`, `InputPayMana`, `InputSelectTargets`) and the `../forge-rs` wire contract (`../forge-rs/crates/forge-protocol/src/`), verify builds/tests pass, check off the item, and commit.
- **Keep this file lean:** Flip `- [ ]` to `- [x]` only (or append at most a 1-line note); put detailed summaries in git commit messages. Never create new root `.md` files.
- **Targeted test command while iterating:**
  - `mvn test -pl forge-gui -am -Dtest=RustProtocolAdapterShould,RustSwingOverlayShould,RustLiveServerBridgeShould -Dsurefire.failIfNoSpecifiedTests=false` (timeout 600s)
- **Full verification gate before committing the final item of a sprint:**
  - `mvn package -DskipTests -T 1C`
  - `mvn test -T 1C`
  - Zero Checkstyle violations on modified Java files.

---

## Completed Milestones (See `git log`)
- **Commander-Only Trim & DeltaSync:** Removed non-Commander mobile/adventure/draft/quest modules, stabilized `DeltaSyncManager` & `AbstractGuiGame` network sync, built Java parity harness (`forge-baseline`).
- **Rust Swing Bridge (`SB1`–`SB11`, `0ad5b8b7`):** Full `RustGameSession` / `RustGameController` / `RustStateDecoder` / `RustGameLauncher` wiring, End Turn / Yield / Phase Stop sync, `CombatView` + `Counters` + `EntityAttachedTo` + `Keywords` + `GameLog` decoding, `TargetingOverlay` stack-arrow null-safety, native button/prompt parity, and live-binary `RustLiveServerBridgeShould`.
- **Swing UX & Rust Bridge Live-Play Fixes #1 (`SU1`–`SU4`, `22fa8b0f`):** `SELECT_PLAYER` (`AnyTarget`) creature targeting, non-pass-priority-only off-tabletop modal picker, initial `PAY_MANA` support, live `CombatView` attack/block sync, stale Trackable property clearing, and 2–4 player `RustGameLauncher`.
- **Swing UX & Rust Bridge Live-Play Fixes #2 (`SU5`–`SU9` + hotfixes, `cf868ef4`):** Paper-first card editions (never Arena `Type=Online` unless Arena-only) & token guard, incremental zone/mana/life/card updates (deferred until `notifyViewOpened`, eliminating `setGameView` board flash), native `PAY_MANA` `Auto`/`Cancel` & pass-priority `Undo (n)`, flicker-free `ATTACK`/`BLOCK` staging with `Call Back` + `Blocking` reset, 2–4 player Commander pods from `GameLobby`, and 22/22 live-binary E2E tests.

---

## Active Sprint: Full Rules Parity Swing Bridge Polish (`SU10`–`SU11`)

- [ ] **SU10 — Real Token Artwork Lookup, Multi-Mode Choice Support & Eliminated-Player Pod Display (`RustGameSession.java`, `RustStateDecoder.java`, `RustProtocolAdapterShould.java`):** (1) In `RustGameSession.applyRealCardIdentity`, when `isToken(...)` is true (still never consulting the paper-card DB!), resolve real Forge token artwork (`ImageKey`) from `StaticData.instance().getAllTokens()` by matching token name/subtypes (e.g., Treasure, Clue, Food, Blood, Soldier, Goblin, Beast, Angel, Construct) so tokens display real token art instead of blank card backs. (2) Ensure `RustGameSession.surfacePrompt()` and `surfaceChoiceDialog()` handle `CHOOSE_MODE` / `SELECT_ABILITY` / `CONFIRM` (`UnlessCost$`) / `SELECT_CARD` (graveyard/exile/top-of-library `MayPlay` & `Sac`/`Discard` cost prompts) cleanly — including revealing top-of-library cards in Swing when `MayLookAt$` exposes them and handling `SELECT_CARD` multi-pick (`minCount > 1`, e.g., `Discard<2/Card>` / `tapXType<3/...>`) smoothly via the tabletop or picker. (3) Decode `PlayerView.HasLost` (or `Lost` flag emitted by `forge-rs` `E10` CR 800.4a elimination) in `RustStateDecoder` so eliminated seats in 3–4 player Commander pods display cleanly while the remaining seats keep playing. Add regression tests in `RustProtocolAdapterShould.java`.
- [ ] **SU11 — 4-Player Commander Pod & Full-Rules Live-Binary E2E Suite (`RustLiveServerBridgeShould.java`):** Extend `RustLiveServerBridgeShould.java` against the updated `forge-server` (`E1`–`E12`) covering: (1) a 4-player Commander pod (`RustGameLauncher` with 4 seats, player elimination CR 800.4a continuing the 3-player game, multi-opponent combat); (2) `Mind Stone` mana-vs-draw ability picker & Treasure token sacrifice-for-mana; (3) `Rhystic Study` `UnlessCost$` Yes/No prompt; (4) `K:Flash` (`Orcish Bowmasters`) cast on opponent's turn + instant-speed activated ability (`Strip Mine` / `Scavenging Ooze`) in response; and (5) `Walking Ballista` `SubCounter` targeted activation. Run `mvn package -DskipTests -T 1C` and `mvn test -T 1C` (600s timeout) with zero Checkstyle violations before committing.

---

## Backlog (Not Queued Yet — Plain Bullets)
- **Next-Gen Native/Multiplayer UI (Future):** Standalone Godot 4 / native desktop UI embedding `forge-engine` directly for zero-latency single-player and TCP/URL multiplayer with local deck import.
