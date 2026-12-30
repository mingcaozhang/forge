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

---

## Active Sprint: Swing UX & Rust Bridge Live-Play Fixes (`SU1`–`SU4`)

- [ ] **SU1 — Fix `SELECT_PLAYER` (`AnyTarget`) Card Targeting & Stop Off-Tabletop Modal Hijack (`RustGameSession.java`, `RustProtocolAdapterShould.java`):** (1) In `RustGameSession.surfacePrompt()`'s `SELECT_PLAYER` arm, pass `resolveIntIds(prompt, "cardCandidates")` (not `Set.of()`) into `updateAllowedSelections(...)` and pass `resolveCardCandidates(prompt)` into `new Selection(cards, minCount, effectiveMax, targets, List.of(), cards)` so `Lightning Bolt` and any "any target" spell can click creatures/planeswalkers as well as players in Swing! (2) Restrict `hasOffTabletopCandidate` modal picking (`surfaceOffTabletopCardPicker`) so it ONLY fires on **non-pass-priority** `SELECT_CARD` prompts (e.g., Library search / Scry / Surveil / targeted Graveyard or Exile choice, where `!(optional && minCount == 0)` OR *all* candidates are off-tabletop) — never hijack normal Main Phase / response-window pass-priority stops just because a Flashback card sits in Graveyard or a `MayPlay` card sits in Exile! Add regression tests in `RustProtocolAdapterShould.java`.
- [ ] **SU2 — Interactive `PAY_MANA` UI Support, Clickable Mana Pool & Undo (`RustGameSession.java`, `RustGameController.java`, `RustProtocolAdapterShould.java`):** Add a dedicated `case "PAY_MANA"` arm in `RustGameSession.surfacePrompt()` matching native `InputPayMana`: allow clicking untapped mana sources from `cardCandidates` (`updateAllowedSelections` + `Selection.NONE` so cards aren't all highlighted unless needed), allow clicking floating mana pool icons (`CField` → `controller.useMana(byte)`), show the remaining mana prompt message (`gui.showPromptMessage`), and enable `OK` (auto-pay remaining if affordable) and `Cancel` (abort cast and undo payment taps). Ensure `RustGameController.selectCard` and `useMana` work cleanly during `PAY_MANA` without wiping the prompt prematurely. Add regression tests in `RustProtocolAdapterShould.java`.
- [ ] **SU3 — Live Combat Staging Arrows & Planeswalker Attacking (`RustGameSession.java`, `RustGameController.java`, `RustSwingOverlayShould.java`):** Ensure that during `ATTACK` and `BLOCK`, clicking a creature to stage/recall it stays synchronized with the Rust server's live `CombatView` snapshot: (1) trigger `gui.showCombat()` whenever `CombatView` updates (including staged attackers/blockers) so `TargetingOverlay` immediately paints red attack arrows and green block arrows on every click; (2) do NOT clear `attackStagingArmed` / `stagedAttackCardIds` on intermediate deltas before the re-emitted `ATTACK` snapshot arrives; (3) allow clicking opponent planeswalkers included in `cardCandidates` during `ATTACK` without confusing them with staged attacking creatures in `stagedAttackCardIds` (only own battlefield creatures toggle in `stagedAttackCardIds`). Add regression tests in `RustProtocolAdapterShould.java` and `RustSwingOverlayShould.java`.
- [ ] **SU4 — Clear Stale Trackable Properties, 2–4 Player `RustGameLauncher` & Live-Binary E2E Tests (`RustStateDecoder.java`, `RustGameLauncher.java`, `RustLiveServerBridgeShould.java`):** (1) Verify `RustStateDecoder` cleanly decodes empty `Counters: {}` (empty `Multiset`), empty `Keywords: []` (`KeywordCollectionView.EMPTY`), and null/absent `EntityAttachedTo` on deltas/snapshots so removed counters, stripped keywords, and detached Equipment/Auras vanish immediately in Swing. (2) Generalize `RustGameLauncher.openViewIfNeeded` so it registers all `PlayerView` seats present in `GameView.Players` (2–4 players for multiplayer Commander) instead of hardcoding only `HUMAN_SEAT` and `AI_SEAT`. (3) Extend `RustLiveServerBridgeShould.java` to verify real live-binary flows end-to-end (manual land tap, multi-color dual tap, auto-tap cast, `ATTACK` staging with `CombatView` arrows, and `AnyTarget` creature click), then run `mvn package -DskipTests -T 1C` and `mvn test -T 1C`.

---

## Backlog (Not Queued Yet — Plain Bullets)
- **Next-Gen Native/Multiplayer UI (Future):** Standalone Godot 4 / native desktop UI embedding `forge-engine` directly for zero-latency single-player and TCP/URL multiplayer with local deck import.
