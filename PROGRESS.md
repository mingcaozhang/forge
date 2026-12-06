# Forge Commander Refactor — Progress Notes

## Baseline facts (verified)
- Working branch: `dev` (both repos). Never `git push`; keep commits local. forge-rs: Conventional Commits code commit first, then PLAN/PROGRESS commit in forge.
- `rg --type java` matches `.properties` too — use `--glob '*.java'` for Java-only ref checks.
- GATE: `mvn test -pl forge-gui-desktop,forge-baseline -am -DfailIfNoTests=false -Dsurefire.failIfNoSpecifiedTests=false -T 1C`. Final gates add PKG: `mvn package -DskipTests -T 1C`. 600000 ms timeout on Maven AND cargo runs.
- Stale `target/` once caused false `NoClassDefFoundError` failures — `mvn clean` fixes (clean before debugging untouched-class NCFs).
- `Game`/`Match` live in `forge-game/src/main/java/forge/game/` (NOT `mage/core`); engine + forge-gui are Swing-free except `AutoUpdater`.
- RUSTGATE (forge-rs): `cargo fmt --all --check && cargo clippy --workspace --all-targets -- -D warnings && cargo test --workspace` (set `FORGE_RS_FORGE_ROOT=/home/ming/Projects/forge`). Edition 2024. Scratch under `/tmp/opencode/` only.

## In progress
- **Phase 40 (Real-Deck Full-Parity, all 34,481 cards bit-for-bit)** — ACTIVE. Prove `forge-live` replays every card in real Commander decks byte-for-byte via a real-deck parity harness (identical canonical per-step state SHA-256 + action tokens). Acceptance = all 34,481 cards replay clean. PLAN.md Part 10, dependency-ordered: 40.0 Oracle (Java real-deck reports) → 40.1 Timing/structure (mulligan, **summoning sickness + haste**, both-turn priority, phase clock, SBA) → 40.2 Harness wiring (`LiveEngine` `ParityEngine` + `RealGame::canonical_state`, single-card sweep) → 40.3 Ability engine (206 effects, long tail) → 40.4 breadth (tokens/auras/equipment/planeswalkers/combat) → 40.5 coverage to 34,481 + final gate. The 40.2 harness depends on the real phase clock, so 40.1.x lands first.
    - **40.1.2 (DONE — summoning sickness + haste, Rust-only):** `RealCard` += `entered_this_turn` (set true in `resolve_one` for creatures, cleared in `begin_turn` for the active player's battlefield+command). New `RealCard::is_haste()` (reads `K:` keywords, mirrors `is_flying`) + `can_attack()` = `!entered_this_turn || is_haste()`. `declare_attackers` rejects sick non-haste via new `LiveError::SummoningSick`; `play_ai_turn` step 5 filters `can_attack()`; `place_on_battlefield` test-helper sets the flag false (pre-placed = ready). Added `Spike Jester` ({B}{R} 3/1 Haste, `s/spike_jester.txt`) to the `testutil` AI deck (now 97 = 96 main + Nahiri). Tests: fresh-cast Grizzly is sick (`Err(SummoningSick)`), ready after a full turn (`Ok`), Haste Jester attacks on entry (`Ok`). **Deck-count blast radius:** `testutil` AI_DECK 96→97 → updated `deck.rs` count asserts (97/96) + `ai.rs` conservation (`97 + 83`). `real_session.rs` uses its OWN inline decks (unaffected). RUSTGATE green (fmt/clippy/test; 41 forge-live tests). forge-rs `3793e2f`.

## Recently completed
- **Phase 39 (Real-Game Rust Engine) COMPLETE** — 39.1–39.8.7 all DONE (RUSTGATE+GATE+PKG green): `forge-live` real cards/mana/combat/win/commander + full MTG priority + counterspell + exotic costs (phyrexian/X/hybrid) + pumps + targeted spells + Flying. Server real mode via `FORGE_LIVE=1` (`forge-server::real_session::RealSession`); GUI `RustGameSession` resolves real card `Name`→art key. Full GUI live E2E verified (real Scryfall art, 200/200 `c:` keys, real turns to terminal, 0 NPEs); `CMatchUI` untouched. See PLAN.md Part 9.

## Active caveats / follow-ups
- **Summoning sickness was an MVP gap** (creatures used to attack on entry) — now fixed in 40.1.2 (no attack/untap on entry unless Haste).
- **Next (40.1.x order):** 40.1.1 mulligan → 40.1.3 both-turn priority → 40.1.4 real phase clock (Untap/Upkeep/Draw/Main1/Combat/Main2/End, sorcery speed, mana burn, hand limit) → 40.1.5 SBA. Then 40.2 harness wiring.
- `real_session.rs` test decks are independent inline copies (`HUMAN_DECK_SPEC`/`AI_DECK_SPEC`, 178 total) — editing `testutil.rs` decks does NOT affect them; keep counts in sync only within `forge-live` tests.
- DB `ManaCost:` is source of truth (e.g. `Lightning Bolt`=`R`, `Grizzly Bears`=`1 G`, `Spike Jester`=`B R` + `K:Haste`) — use DB values, don't "fix".
- Baseline key encoding: lower 28 bits are a SIGNED id (bit 27 = sign); ids above `0x07FFFFFF` don't round-trip (real ids are small).
