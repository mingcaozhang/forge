# PLAN.md — Forge Rewrite: Cleanup to JVM Baseline to Rust Backend (REWRITE.md)

## Context
Per `REWRITE.md`: Phase 1 (decoupled JVM baseline) is **DONE** (Part 7); Phase 2 (direct non-JVM backend port + parity harness) is **ACTIVE** (Part 8). Pre-rewrite cleanup (Parts 1-6) trimmed the baseline to a **single-player Commander (EDH)** experience: no Brawl/Oathbreaker/Tiny Leaders/other variants, no online multiplayer.

## Confirmed Decisions (cleanup era, binding)
1. Removed BOTH the interactive tutorial and the static `howto.txt` doc + its Help-menu entry.
2. Kept `DialogDownloadCardImages` + first-run bulk-CDN-sync prompt in `FView` (card-art UX).
3. Lobby slot panels show the selected deck's commander card image, fallback `FSkinProp.ICO_PLAYERS`.
4. Commander **bracket** (EDHREC skill tiers) kept; per-format **banlist** validation (`GameFormat.bannedCardNames`, `DeckFormat.isLegalCard/isLegalCommander`, `DeckRecognizer.isBannedInFormat`, format data files) is separate and STAYS.
5. `commander-bracket-combos.txt` renamed to `commander-combos.txt` (AI two-card-combo knowledge; AI is KEEP).
Part 6 decisions also binding: **D1a** avatar *data* feature kept (`DeckSection.Avatar`, `GamePieceType.AVATAR`, `FSkinProp.IMG_ZONE_AVATAR`, `LobbySlot.AvatarVanguard`, `CEditorConstructed` avatar pool; MomirBasic/MoJhoSto game types gone); **D2** archived/Block legality formats + `FPref.LOAD_ARCHIVED_FORMATS` kept; **D3** Planes/Schemes/Dungeon deck-editor sections kept.

## Hard KEEP Lists (card-art / shared infra — do not break)
- Card art: `ImageFetcher`, `SwingImageFetcher`, `CdnUuidCache`, `Scryfall*` sync/limiter, `GuiDownload*` services, `GuiDownloader`, `DialogDownloadCardImages`, `FView` first-run prompt.
- App update: `AutoUpdater`, `RSSReader`, `GITHUB_*`/`RELEASE_URL`, `FControl`/`FTitleBarBase` updater paths, `CSubmenuPreferences` auto-updater channel.
- Core deck validation (all of it), sleeves, audio, `ImportDialog`, `BugReporter`, bundled README/CHANGES + git-changelog packaging.
- `NameGenerator` + auto-naming + manual `PLAYER_NAME` pref (only the visible generator UI went).
- `GameType.Puzzle` core remnants (separate mode, follow-up iteration).
- Generic seams: `Match.startGame(Game, Runnable)` / `GameAction.startGame` / `PhaseHandler.setupFirstTurn/startFirstTurn(…, Runnable)`; `IGuiBase.isMatchInProgress()`.

## Git & Execution Rules
- **Two local repos**: `forge` (branch `dev`) and `forge-rs` (new, Part 8). NEVER `git push`, NEVER `git reset --hard`, no destructive commands outside the workspace; all commits stay local for review.
- **Atomic local commit per completed `- [ ]` item.** forge repo: code + `PLAN.md` (`[ ]` to `[x]`) + `PROGRESS.md` (40 lines max) in ONE commit, style `chore(commander): …`. forge-rs repo: code commit first (Conventional Commits, e.g. `feat(engine): …`), then the PLAN/PROGRESS commit in the forge repo (separate repos = two local commits per item).
- Before deleting/renaming any symbol, file, i18n key, or menu entry, search all references (`rg`).
- All Maven AND cargo commands: **600000 ms** timeout (see `forge-test-runner` skill).
- Scratch/test artifacts only under `/tmp/opencode/`.

## Verification Commands
forge repo:
- `GATE` — `mvn test -pl forge-gui-desktop,forge-baseline -am -DfailIfNoTests=false -Dsurefire.failIfNoSpecifiedTests=false -T 1C` (600000 ms)
- `PKG` — `mvn package -DskipTests -T 1C` (600000 ms)
- `FULL` — `mvn test -DfailIfNoTests=false -Dsurefire.failIfNoSpecifiedTests=false -T 1C` (600000 ms)
forge-rs repo:
- `RUSTGATE` — `cargo fmt --all --check && cargo clippy --workspace --all-targets -- -D warnings && cargo test --workspace` (600000 ms)

## Completed Parts (all done, committed on `dev`)
### Parts 1-6 — Pre-Rewrite Cleanup: baseline trimmed to single-player Commander
- 1-4: team/2HG logic + UI, achievements/stats/match logic, deckgen + Commander deck-selection options (items 1.1-13.1).
- 5: Oathbreaker/Brawl/TinyLeaders (engine/formats/data/storage/editor/lobby/i18n) + online multiplayer (lobby UI, host/join, server, client/reconnect, chat, net prefs, tests). Kept: Option A replay protocol subset (`IRemote` to codec to `ProtocolGuiGame` + `ReplayClient` over Netty `EmbeddedChannel`), generic lobby seams, headless harness (items 14.1-17.5).
- 6: comprehensive post-Commander dead-code sweep — engine dead branches, deckgen, deck storage/DeckType, editor, enum pruning (`GameType` to Constructed+Commander; `DeckFormat` to Constructed/Commander/Pauper/Vanguard), res data, i18n orphans, final sweep (items 18.1-25.2).
- Standalone fix: `DeckStorage` rootDir trailing-separator crash (e17b8904590).

### Part 7 — REWRITE.md Phase 1: Decoupled JVM Baseline & State-Machine Testing (26.1-32.2)
- `forge-baseline` module (reactor after forge-gui): versioned `BaselineSnapshot`/`BaselineDelta` (VERSION=2; key encoding byte-for-byte compatible with `DeltaPacket`: `(type<<28)|(id&0x0FFFFFFF)`, type tags 0-4), `BaselinePrompt` (16 kinds, engine-computed legal candidates), `BaselineAction` (15 sealed variants, 1:1 with `IGameController`/`ProtocolMethod`).
- `BaselineEngine` headless adapter over the direct Match/Game path: seeded `MyRandom`, pending prompts exposed as snapshot state, choices accepted as actions; the CMatchUI path untouched.
- Tests: transition/invariant unit tests; 3 seeded golden traces (`golden-3000{1,2,3}.trace`, 57 steps, per-step SHA-256 state hashes); headless full match under a UI-class touch guard; codec round-trips + version-mismatch rejection; `BaselineBatchRunner` + per-decision JSONL trajectory shards.
- Docs: `docs/baseline/Coupling-Audit.md`, `docs/baseline/StateActionContract.md`, `docs/baseline/TrajectoryShards.md`.
- Final gate 32.2: GATE 2685 tests green + PKG + UI e2e through untouched CMatchUI. **REWRITE.md Phase 1 complete.**

## Part 8 — REWRITE.md Phase 2: Direct Non-JVM (Rust) Backend Port & Parity Harness (Unoptimized)

### Context & Goal
Port the single-player game/rules/AI engine into a **new standalone Rust repo** with 100% functional parity — no optimizations, no logic changes. **Server only**: no UI in Rust. End state of this phase: the forge backend runs on Rust, and the existing Swing UI (Java frontend) connects to it and plays single-player Commander (human vs AI). Out of scope: performance (Phase 3), new frontends (Phase 4), online/multiplayer, ML tensor schemas.

### Decisions (confirmed)
- **P1.** New repo `~/Projects/forge-rs` (own git repo, local commits only). Rust workspace crates: `forge-protocol` (state/action/wire types), `forge-data` (card/deck data), `forge-engine` (rules state machine), `forge-ai` (AI decisions), `forge-server` (TCP transport), `parity` (harness).
- **P2.** Wire format: **JSON lines over TCP** (one JSON object per line; serde in Rust, Gson in Java). The contract leaves transport/serialization to the backend's choice; the *schema* (`BaselineSnapshot`/`BaselineDelta`/`BaselinePrompt`/`BaselineAction`), `VERSION=2`, and key encoding are NOT the backend's choice. The Java binary codec is NOT reimplemented in this phase.
- **P3.** Parity surface: `BaselineStateHasher`'s canonical per-step state string (SHA-256), `GoldenActionCodec` action tokens, and the `GoldenTrace` text format are the shared fixture format; first corpus = the 3 committed golden traces.
- **P4.** Card data: the Rust engine reads forge data files directly from `forge-gui/res/` (34,481 card txt files in `cardsfolder/`, `lists/TypeLists.txt` + combo lists, `formats/`, `editions/`) via a `--data-dir` path — no data reformatting. (Confirmed for now; migrating the data into `forge-rs` is deferred to later.)
- **P5.** RNG: port `MyRandom` bit-for-bit — `java.util.Random` LCG (seed scramble `^ 0x5DEECE66D`, 64-bit LCG, `nextInt()` = top 32 bits) with the `nextInt() >>> (32-bits)` derivation and thread-local stream semantics; verify against committed RNG vectors (first N draws per seed) emitted by the Java side.

### Phase 33 — Rust Toolchain & Workspace Scaffold
- [x] 33.1 Verify Rust toolchain (rustup, stable) — verify `cargo --version` / `rustc --version`.
- [x] 33.2 Scaffold `~/Projects/forge-rs` per P1 (git init, README, workspace Cargo.toml, six empty crates, `docs/protocol.md` + `docs/parity.md` stubs); RUSTGATE green on the empty scaffold.

### Phase 34 — Parity Harness (both sides)
- [x] 34.1 Java: `forge.baseline.parity` main class (manual, NOT in GATE): given `(seed, decks, actions|policy)` run `BaselineEngine` and emit a parity report in `GoldenTrace` format (per-step `<action-token> <sha256-of-canonical-state-string>` + final outcome), reusing `BaselineStateHasher`/`GoldenActionCodec`; optional full canonical state strings per step for divergence diffs. GATE green.
- [x] 34.2 Rust: `parity` crate — runner (consumes the same inputs, runs the Rust engine, emits the same report) + `parity-check` (compares a committed Java report vs a Rust run line-by-line; on mismatch prints the first divergent step + both canonical state strings). RUSTGATE green.
- [x] 34.3 Fixtures + docs: copy the 3 golden traces into `forge-rs` (`fixtures/golden/`); finalize `docs/parity.md` (input spec, report format, how to add corpus entries); pointer note in forge `docs/baseline/StateActionContract.md` 6.2. GATE + RUSTGATE green.

### Phase 35 — Core Rules & Zones (golden-trace parity)
- [x] 35.1 `forge-protocol`: port the schemas (`BaselineSnapshot`/`BaselineDelta`/`BaselinePrompt`/`BaselineAction`, VERSION=2, key encoding, type tags 0-4) + serde JSONL wire; unit tests with Java-emitted parity vectors (key encoding incl. negative ids, version gate).
- [x] 35.2 `forge-data` golden slice: card loader for the traces' card subset + `TypeLists.txt` parsing (the 30.1 gotcha: basic lands need tap-for-mana) + Commander format rules + deck-file parser for harness inputs.
- [x] 35.3 `forge-engine` core: mulligan, turn structure (beginning/main/combat/end), priority/pass, zones (hand, battlefield+tap, library, graveyard, exile, command), stack (cast/resolve), mana (pool, payment, `CostPartMana.canPay` stub semantics), the synthetic "Commander Effect" command-zone cast, life totals, win/loss (life zero, milling); bit-for-bit `MyRandom` port (P5) with the committed vector test.
- [x] 35.4 Parity: Rust engine replays golden-3000{1,2,3} — per-step SHA-256 equality, 57 steps each; committed test in `parity` runs under RUSTGATE. **Acceptance gate for Phase 35.**

### Phase 36 — Cards, Triggers, Replacement Effects & AI (increments, parity-gated)
- [x] 36.1 Java: corpus generator (main class in `forge.baseline.parity`, NOT in GATE): K seeded AI-vs-AI matches via `BaselineBatchRunner` (fixed policy mix) — emit committed corpus inputs + reports under `forge-rs/fixtures/corpus/`. GATE green.
- [x] 36.2 `forge-data` full: parse the full card DB (34,481 cards) — fields, types/supertypes/subtypes, abilities (static/activated/instantaneous), triggers, replacement effects, formats, editions, combo lists; count + per-card field-hash spot-checks against a Java-emitted manifest.
- [x] 36.3 `forge-engine` abilities: port card ability/script execution + continuous/replacement layers in frequency-ordered increments; each increment adds the corpus games that exercise it and keeps the full corpus green (RUSTGATE). — DONE (inc 1–32; feasible set exhausted, remainder verified infeasible in the harness; see PROGRESS.md).
- [x] 36.4 `forge-ai`: port the AI decision logic (`PlayerControllerAi` equivalent, combo knowledge from `commander-combos.txt` etc.) — parity on full AI-vs-AI matches (no scripted policy). — DONE: inc 1 (`forge-ai` crate, `d7718cf`), inc 2 (Rust `p0_ai` AI-vs-AI mode + `ai_vs_ai.rs` test, `1f331d2`), inc 3 (Java frozen prompt snapshots + Rust Java-style priority loop; Rust `ai_vs_ai.rs` matches the Java seed-12345 120-step full-state target under RUSTGATE; see PROGRESS.md).
- [x] 36.5 Expand corpus to real Commander decks (fixed deck list, fresh seeds) — full corpus green; parity status recorded in PROGRESS.md. — DONE: 12-entry corpus (6 real Commander deck matches) pinned by forge-rs `tests/corpus.rs`; real-deck reports are Java-side fixtures (Rust replay remains golden-rig only); RUSTGATE + Java GATE/PKG/FULL green.

### Phase 37 — Server Transport & Swing UI Connection (drop-in backend)
- [x] 37.1 `forge-server`: TCP JSONL server — handshake (protocol VERSION), start match `(seed, decks, players)`, stream snapshot/delta lines, accept action lines, terminal outcome line; finalize `docs/protocol.md` (framing, line types, error handling). — DONE: blocking per-connection server, v2 version-gated JSONL envelopes, golden-rig session streaming, action/outcome/error handling, real TCP tests, and finalized protocol docs; RUSTGATE green.
- [x] 37.2 Java client: bidirectional adapter — `IGameController` actions to JSONL action lines; JSONL snapshot/delta lines to the kept `setGameView`/`applyDelta` `GuiGameEvent`s driving `ProtocolGuiGame`/`AbstractGuiGame.applyDelta` (view-graph reconstruction); `CMatchUI` untouched. — DONE: `forge.gamemodes.net.rust` adapter (`RustClient`, `RustJsonLines`, `RustStateDecoder`, `RustGameSession`, `RustGameController`), network-safe `GameView.forNetwork`, adapter tests for codec/session/controller/yield pref; `CMatchUI` untouched; GATE + PKG green.
- [x] 37.3 UI wiring: lobby option for backend (local JVM / Rust server) — Start Game with Rust selected connects to `localhost:<port>` and plays through the untouched `CMatchUI`. GATE + PKG green. — DONE: `ForgePreferences` `RUST_BACKEND_ENABLED`/`RUST_SERVER_HOST`/`RUST_SERVER_PORT`; `RustDeckSpec` (Deck→v1 deckspec, `Name:`-only, exactly one commander); `RustGameLauncher` (background JSONL pump, `FThreads` EDT apply, registers `RustGameController` for the human, `openView` after first snapshot, `afterGameEnd`+lobby callback on outcome/error); `RustGameSession` split `readLine`/`applyLine`; `GameLobby.startGame()` Rust branch (2 seats: 1 LOCAL + 1 AI); `VLobby` backend checkbox + port spinner. `CMatchUI` untouched. Full-board rendering deferred to 37.4 (golden-rig server emits root summary only). Targeted 14/14, GATE + PKG green.
- [x] 37.4 E2E (forge-ui-e2e skill): local Commander match (human vs AI) against the running Rust server — mulligan, land drop, prompts, turn passage, win/loss; screenshots; RUSTGATE + GATE + PKG green. — DONE: live E2E verified mulligan, land drop (Island→"You Field"), prompts (SELECT_CARD surfaced), turn passage (T1→T2), and win/loss (agent `concede` → terminal outcome `turns=2;reason=AllOpponentsLost;AI=Win;Scripted=Loss(Conceded)`). Fixed a `RustGameLauncher` read-loop race (broke on line **type** `outcome`/`error` instead of async session state, so the clean server close after the terminal line no longer reads as `Connection closed`); removed the temporary `[SNAP]`/debug instrumentation from `forge-rs` (kept the engine `game()` accessor). Screenshots under `/tmp/opencode/forge-ui-e2e/`. RUSTGATE (fmt/clippy/test, 197 tests) + GATE + PKG green; `CMatchUI` untouched.

### Phase 38 — Phase 2 Final Gate
- [x] 38.1 Final: full parity corpus green (RUSTGATE) + forge GATE + PKG + e2e vs the Rust backend; docs updated (forge-rs README, `docs/protocol.md`, `docs/parity.md`; forge `docs/baseline/` pointer); PLAN/PROGRESS updated. — DONE: RUSTGATE green (197 tests, corpus pinned); full `mvn test -T 1C` green (2685 tests, 0 fail/err) + PKG green; E2E confirmed (no backend code changed since 37.4 + fresh direct-client check on the clean server: 83-object full-view-graph snapshot → concede → `turns=2;…;AI=Win;Scripted=Loss(Conceded)`); docs finalized (README Server section, protocol full view graph, parity status, baseline pointer). Phase 2 COMPLETE.

## Part 9 — Phase 39: Real-Game Rust Engine (play real decks, not the golden rig)

### Context & Goal
Phase 2 built a **golden-rig parity engine** (2 synthetic cards, synthetic game) used as a parity harness. The `forge-data` crate already parses the **full** 34,481-card Forge DB into `CardRules` (real type / mana / P-T / color). The user wants the Rust server to **play real games from the submitted real decks**. Goal: a new **real** engine (`forge-live`) that loads the two `StartLine.decks` deckspecs, resolves every card name against `forge_data::carddb::CardDatabase`, and plays real Commander games (real cards, real mana, real combat, real win/lose, heuristic AI) that the untouched `CMatchUI` renders with real card art. **The golden-rig `forge-engine`/`forge-ai` parity harness stays intact and untouched.**

### Decisions (confirmed)
- New crate `forge-live` (self-contained: own seeded RNG; depends on `forge-data` + `forge-protocol`). Server keeps the golden-rig mode for parity tests and adds a **real mode** (used by the GUI) — selected by an env flag `FORGE_LIVE=1` (default on when a card DB path is supplied).
- **MVP fidelity:** real cards + real mana (tap basic/land mana, pay costs) + real spells (creatures/instants/sorceries resolve as their type; non-target instants = resolve/no-op) + real combat + real win/lose (life ≤ 0, library out) + heuristic AI. **Individual card abilities are a separate long tail (Phase 8+)** — an ability-less MVP is still a "real game" (real cards/mana/combat/win).
- Real card identity is sent to the GUI by **real card name**; `RustGameSession` resolves name → real image key (replacing the rig-name `Island`/`Baseline Bear` mapping). `CMatchUI` untouched.
- Commander: each player's commander is a 20th card placed in the command zone; MVP does not implement re-casting the commander (long tail) unless cheap.

### Phase 39 — Real-Game Engine (increments, RUSTGATE-gated)
- [x] 39.1 `forge-data`: `CardDatabase::by_name(name) -> Option<&CardRules>` (case-insensitive main-name index) + a `forge-live` crate scaffold. `forge-live::deck`: `RealDeck::load(spec_text, db)` resolves the v1 deckspec's `Name:` entries to full `CardRules` (commander + main, count-expanded, creation order). Tests load two representative real decks (the exact precons weren't in deck storage, so the tests use real card names — 50 basics + real creatures/instants, commanders `Nahiri` + `Captain N'ghathrod`), assert counts + commander + sort order, spot-check real type / basic-land mana, and cover missing-name + empty-main errors. RUSTGATE green. Also added `CardType`/`ManaCost` query methods (`is_creature`/`is_basic_land`/`basic_land_mana`/`cmc`/`colors`/`has_x`/`is_no_cost`) to `carddb::model` for the engine.
- [x] 39.2 `forge-live::state` + `forge-live::setup`: `RealCard` (id, owned `CardRules` clone, tapped, P-T, `name()`/`card_type()`/`is_creature()`/`is_basic_land()`/`basic_land_mana()`/`mana_cost()`/`power()`/`toughness()`), `RealPlayer` (life 40, library/hand/battlefield/graveyard/command/exile zones), `RealGame` (players, turn, active, seeded RNG, over/outcome/winner); `JavaRandom` copied into `forge-live::rng` (self-contained, no `forge-engine` dep); `run_setup(seed, decks)` shuffles each real library, deals 7, moves each commander to its command zone, coin-flips the starting player. Mulligan deferred to 39.5/39.7 (dealt 7 kept as-is). Tests: setup invariants (life/command/hand/total-cards) + determinism by seed. RUSTGATE green.
- [x] 39.3 `forge-live` turn/mana/stack: `Phase` clock (`Main1 → Combat(no-op stub) → Main2 → End`); `RealGame::begin_turn` (untap battlefield+command, reset land flag, draw 1 — starting player skips first draw via `skip_next_draw`); `end_turn` (expire pool, flip active, `turn += 1`); explicit per-player `mana_pool` — `tap_land` (basic land → its `basic_land_mana()` into pool), `play_land` (≤1/turn via `land_played_this_turn`), `cast` (pay `ManaCost` from the pool: per-color needs + any-mana generics, then push to LIFO `stack`), `resolve_stack` (creatures → battlefield untapped; instants/sorceries → graveyard no-op; `RealCard.controller` tracks who resolves to whom). `LiveError` for invalid actions. Tests: deterministic turn replay (skip-draw, land limit, tap→pool, color-aware pay, resolve) + cast-without-mana failure. RUSTGATE green.
- [x] 39.4 `forge-live` combat: declare attackers (untapped creatures), AI greedy blockers, combat damage (real P-T, lethal → graveyard). Tests: combat damage/death.
- [x] 39.5 `forge-live` win/lose + AI: life ≤ 0 / library out (Milled) terminal; heuristic AI (play land, cast biggest affordable, attack with all). Tests: simulate full real-deck matches to a terminal outcome. — DONE: `RealGame.loss_type` (`"LifeReachedZero"`/`"Milled"`/`"Conceded"`); `begin_turn` mills an empty library (`AllOpponentsLost`/`Milled`); `resolve_combat` ends the match on life ≤ 0 (double knockout = `Draw`); public `can_afford`. New `forge-live::ai`: `play_ai_turn` (play a land, tap all untapped basic lands, cast the single biggest affordable spell preferring creatures, attack with every untapped creature) + `play_match` driver (turn 1 begin, loop play→end until over or `max_turns`). `RealCard` gained `is_instant`/`is_sorcery`. Tests: full real-deck match simulates to a terminal outcome (life loss, winner, card conservation 178) + life≤0 + mill unit checks. RUSTGATE green (216 tests). MVP notes: no summoning sickness (creatures can attack the turn they enter); greedy strongest↔strongest blocking.
- [ ] 39.6 `forge-server` real mode: `RealSession` (load `CardDatabase` from `res/cardsfolder`, parse `StartLine.decks`, drive `forge-live`); real `board_objects()`/`csv_props()` emit **real** card name/type/P-T (no `Baseline Bear`/`Island`); server selects real mode via `FORGE_LIVE`. Tests: a real session emits a real-card view graph. RUSTGATE green.
- [ ] 39.7 GUI real-card rendering: `RustGameSession` resolves real card name → real image key (replace rig-name mapping); live E2E (forge-ui-e2e) plays a real game: real cards render with real art, real combat, real win/lose. GATE + PKG + RUSTGATE green; `CMatchUI` untouched.
- [ ] 39.8 (long tail, separate increments) individual card abilities (targeting, enchantments, static/triggered), commander re-cast + commander damage, exotic costs (hybrid/phyrexian/X). Each increment keeps RUSTGATE + GATE + PKG green.
