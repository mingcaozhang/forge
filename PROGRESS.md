# Forge Commander Refactor — Progress Notes

## Baseline facts (verified)
- Working branch: `dev` (both repos). Never `git push`; keep commits local. forge-rs: Conventional Commits code commit first, then PLAN/PROGRESS commit in forge.
- `rg --type java` matches `.properties` too — use `--glob '*.java'` for Java-only ref checks.
- GATE: `mvn test -pl forge-gui-desktop,forge-baseline -am -DfailIfNoTests=false -Dsurefire.failIfNoSpecifiedTests=false -T 1C`. Final gates add PKG: `mvn package -DskipTests -T 1C`. 600000 ms timeout on Maven AND cargo runs.
- `AiReportScenarioTest` is flaky under full-parallel GATE (green in isolation / rerun).
- Stale `target/` once caused 364 false `NoClassDefFoundError` failures; `mvn clean` fixes — if GATE fails with NoClassDefFound on untouched classes, clean before debugging.
- `Game`/`Match` live in `forge-game/src/main/java/forge/game/` (NOT `mage/core`); engine is Swing-free, forge-gui is Swing-free except `AutoUpdater`.
- Java parity CLI (manual, 34.1): from `forge-baseline/` build the cp (`mvn -q -pl forge-baseline -am dependency:build-classpath -Dmdep.outputFile=cp.txt -Dmdep.includeScope=runtime`, then `java -cp "target/classes:$(cat cp.txt)" forge.baseline.parity.ParityRunner --seed 30001 --deck src/test/resources/golden/golden-rig-1.deckspec --deck src/test/resources/golden/golden-rig-2.deckspec --policy fixed [--full-state] [--out f]`); it resolves `../forge-gui/res` relative to the module dir; DELETE the `cp.txt` scratch files in module dirs afterwards.
- RUSTGATE (forge-rs): `cargo fmt --all --check && cargo clippy --workspace --all-targets -- -D warnings && cargo test --workspace`. Edition 2024 (let-chains OK). Scratch files under `/tmp/opencode/` only.

## Recently completed
- **36.4 inc 3 (Java↔Rust AI-vs-AI parity)** — DONE. Added Java frozen prompt snapshots (`AiPromptPlayerController`, `AiPromptLobbyPlayer`, `BaselineEngine` snapshot emission, `ParityRunner --ai --full-state`) and captured the seed-12345 120-step full-state target. Rust `Engine::with_p0_ai` now drives both players through a Java-style priority loop (`first_priority`, `advance_ai`, action/pass/stack/phase transitions; first-turn untap prompt, T1 draw skip, later draw/end-of-turn prompts, silent cleanup, turn increment leaving cleanup). `ai_vs_ai.rs` asserts the 120 Rust hashes equal the Java target and that a different seed diverges. RUSTGATE green after `cargo fmt --all` (workspace fmt/clippy/test); Maven GATE + `mvn -q package -DskipTests -T 1C` green.
- **36.4 inc 2 (AI-vs-AI mode, no scripted policy)** — DONE. `forge-engine` gains a `p0_ai` mode: player 0 is driven through `forge_ai::Ai` exactly like player 1, with `Engine::with_p0_ai(seed, bool)`. Existing scripted/replay constructors remain unchanged. `ai_vs_ai.rs` proves deterministic, non-trivial, seed-sensitive AI matches. forge-rs `1f331d2`.
- **36.4 inc 1 (forge-ai crate)** — DONE. Extracted golden-rig AI decision logic into `forge-ai` with no dependency on `forge-engine`; `forge-engine` depends one-way on `forge-ai`. `Ai` exposes `play_land`, `cast_bear`, `maybe_attack` over minimal view types. forge-rs `d7718cf`.
- **36.3 COMPLETE (inc 1–32)** — DONE. Ported the frequency-ordered feasible ability set: stack triggers, continuous/replacement effects, and observable keyword/static P-T effects. Verified remainder infeasible/unobservable in the fixed-policy golden-rig harness (double damage not a keyword, first strike unobservable, enters tapped not representable, no-event replacements, non-observable keywords, absent exotic replacement sources).
- **36.2 (full card DB)** — DONE. Java manifest generator + Rust `forge-data::carddb` full parser verify the 34,481-card field-hash manifest byte-for-byte; key gotcha: multiword subtypes come from `Constant.MultiwordTypes` populated by `CardEdition.Reader` before card parsing.

## Active caveats / follow-ups
- Phase 2 (Part 8) state: 33.1-36.4 DONE; next is 36.5 (expand corpus to real Commander decks with a fixed deck list/fresh seeds, full corpus green).
- Java AI parity target was captured locally at `/tmp/opencode/forge-parity/java_ai_120.txt`; if regenerated, use `ParityRunner --seed 12345 --deck golden-rig-1.deckspec --deck golden-rig-2.deckspec --ai --prompt-cap 120 --full-state`.
- Phase 1 (Part 7) COMPLETE; gotchas are in `docs/baseline/` (Coupling-Audit, StateActionContract, TrajectoryShards) — consult those rather than old notes here.
- Baseline key encoding: lower 28 bits are a SIGNED id (bit 27 = sign); ids above `0x07FFFFFF` do not round-trip (real ids are small). `DeltaPacket` has NO schema VERSION constant (baseline carries `BaselineFormat.VERSION`); keep `ReplayRecorder`/`ReplayClient` wire-compatible.
- `BaselineEngine.ensureStaticData` bootstrap creates temp dirs per JVM run (leaks a few empty dirs; acceptable headless/test use).
- i18n scan method: keys = `grep -E '^[A-Za-z0-9_]+=' en-US.properties | cut -d= -f1`; zero-ref = no `rg -F --glob '*.java'` hit AND no non-Java hit outside PLAN/PROGRESS.
