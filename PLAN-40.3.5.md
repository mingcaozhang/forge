# PLAN-40.3.5 — `ApiType` dispatch long tail

Split out of `PLAN.md` item **40.3.5** ("The 206 `ability/effects/*` classes") on 2026-12-20.
That item tracked **298 batches, all DONE, no gaps**, but the batches ported the
`StaticAbilities$` / `ReplacementEffects$` **token** vocabulary. This file tracks the other
vocabulary the item title refers to: the `ApiType` effect dispatch.

## Scope (measured, not estimated)

- `crates/forge-data/src/ability.rs` declares **202** `ApiType` variants (lines 61-264).
- Only **31** are referenced as `ApiType::X` anywhere in `crates/forge-live/src/`.
- Of the **171** unreferenced variants, **160** are used by at least one card in
  `forge-gui/res/cardsfolder/` — **13,497 card-instances** in total.
- **11** unreferenced variants are dead (zero cards): `Bond`, `ClassLevelUp`, `Encode`, `Haunt`, `Mutate`, `PlayLandVariant`, `ChangeZoneResolve`, `CompanionChoose`, `InternalLegendaryRule`, `InternalIgnoreEffect`, `InternalRadiation`.
- The 121 variants whose identifier appears **nowhere** in `forge-live` account for
  **7,157** card-instances. The other **39** have their name present somewhere but carry no
  `ApiType::X` arm; those are marked *verify* below and may already be handled under another
  spelling.

## Rules

- **One batch = one `- [ ]` checkbox = one atomic local commit.** forge-rs code commit first
  (Conventional Commits, `feat(live): …`, with a `Deferred:` paragraph and a `Tests:` line),
  then a single-line `docs:` commit in forge carrying this file + `PROGRESS.md`.
- Work in **frequency order**, highest card count first. Never `git push`.
- Gate every batch: RUSTGATE (`export FORGE_RS_FORGE_ROOT=/home/ming/Projects/forge` first) and
  LIVE-PARITY, 600000 ms timeouts; `cargo fmt --all` before writing neuter probes. Java GATE
  (`mvn test -pl forge-gui-desktop,forge-baseline -am … -T 1C`) runs at **tier boundaries** and
  whenever a batch touches something the Java side consumes — a forge-live-only change cannot
  regress it, and LIVE-PARITY is the cross-language contract.
- Prove non-vacuity with a neuter probe (mutate, expect failure, restore byte-for-byte in a
  `finally:`) before committing. A probe that breaks *nothing* means the arm is untested, not
  that the code is right — add the discriminating test before moving on.
- Next verified-free test id **3020**, seed **406** (as of forge-rs `b904eb3`).

## Batches (160, frequency order, 13497 card-instances)

### Tier 1 — 100+ cards — 34 variants, 10448 card-instances

- [ ] `Cleanup` — 3081 cards (e.g. `spelljack`) — *verify*: name seen in `state.rs:22`, no `ApiType::Cleanup` arm
- [ ] `Counter` — 540 cards (e.g. `soulsworn_jury`) — *verify*: name seen in `ai.rs:325`, no `ApiType::Counter` arm
- [x] `Scry` — 455 cards (e.g. `stonebound_mentor`) — forge-rs `b904eb3`: `ApiType::Scry` arm +
  `RealCard::scry_triggers` + `queue_scry_triggers`. **PARTIAL**: no player choice (takes the
  fixture split, keep-everything-on-top, so the library reorder is a no-op); the AI predicate
  `ComputerUtil.scryWillMoveCardToBottomOfLibrary` is unported; `ReplacementType.Scry` and
  `incScryThisTurn` are unported; `ScryNum$ X` (17 cards) scores 0. 6 tests, ids 3014-3019.
- [ ] `ChooseCard` — 439 cards (e.g. `stinging_study`) — *verify*: name seen in `actions.rs:8032`, no `ApiType::ChooseCard` arm
- [ ] `CopyPermanent` — 392 cards (e.g. `sun_blessed_guardian_furnace_blessed_conqueror`)
- [ ] `RepeatEach` — 364 cards (e.g. `sivriss_nightmare_speaker`)
- [ ] `SetState` — 349 cards (e.g. `sun_blessed_guardian_furnace_blessed_conqueror`)
- [ ] `ImmediateTrigger` — 337 cards (e.g. `soldevi_sentry`)
- [ ] `GainControl` — 334 cards (e.g. `systems_override`) — *verify*: name seen in `matcher.rs:662`, no `ApiType::GainControl` arm
- [ ] `PutCounterAll` — 313 cards (e.g. `sentry_bot`)
- [ ] `CopySpellAbility` — 260 cards (e.g. `summon_g_f_cerberus`)
- [ ] `Surveil` — 249 cards (e.g. `shattered_wings`)
- [ ] `MakeCard` — 214 cards (e.g. `sliver_weftwinder`)
- [ ] `RemoveCounter` — 206 cards (e.g. `sin_unending_cataclysm`) — *verify*: name seen in `?`, no `ApiType::RemoveCounter` arm
- [ ] `DigUntil` — 188 cards (e.g. `smeagol_helpful_guide`)
- [ ] `Clone` — 185 cards (e.g. `synth_infiltrator`) — *verify*: name seen in `matcher.rs:229`, no `ApiType::Clone` arm
- [ ] `ChooseType` — 183 cards (e.g. `serras_emissary`)
- [ ] `PeekAndReveal` — 170 cards (e.g. `sorin_the_mirthless`)
- [ ] `GenericChoice` — 167 cards (e.g. `shorecrasher_elemental`)
- [ ] `ReplaceEffect` — 165 cards (e.g. `sustaining_spirit`)
- [ ] `Fight` — 154 cards (e.g. `skophos_maze_warden`) — *verify*: name seen in `mulligan_ai.rs:388`, no `ApiType::Fight` arm
- [ ] `Investigate` — 151 cards (e.g. `survive_the_night`)
- [ ] `Bookkeeping` — 150 cards (e.g. `storrev_devkarin_lich`)
- [ ] `SacrificeAll` — 148 cards (e.g. `satya_aetherflux_genius`)
- [ ] `RollDice` — 141 cards (e.g. `sylvan_shepherd`)
- [ ] `AlterAttribute` — 136 cards (e.g. `studious_first_year_rampant_growth`)
- [ ] `ChooseColor` — 136 cards (e.g. `swirling_spriggan`)
- [ ] `ChoosePlayer` — 134 cards (e.g. `sandstone_oracle`)
- [ ] `StoreSVar` — 131 cards (e.g. `strategy_schmategy`)
- [ ] `UntapAll` — 129 cards (e.g. `scourge_of_the_throne`)
- [ ] `Branch` — 121 cards (e.g. `strixhaven_stadium`) — *verify*: name seen in `land_planner.rs:1`, no `ApiType::Branch` arm
- [ ] `Seek` — 121 cards (e.g. `spectacle_of_destruction`) — *verify*: name seen in `?`, no `ApiType::Seek` arm
- [ ] `NameCard` — 105 cards (e.g. `sorcerous_spyglass`)
- [ ] `Proliferate` — 100 cards (e.g. `steady_progress`)

### Tier 2 — 50-99 cards — 21 variants, 1354 card-instances

- [ ] `Reveal` — 87 cards (e.g. `singe_mind_ogre`) — *verify*: name seen in `actions.rs:25652`, no `ApiType::Reveal` arm
- [ ] `FlipCoin` — 85 cards (e.g. `setzer_wandering_gambler`)
- [ ] `RevealHand` — 77 cards (e.g. `stray_from_history`) — *verify*: name seen in `?`, no `ApiType::RevealHand` arm
- [ ] `TapAll` — 77 cards (e.g. `sleep`)
- [ ] `Amass` — 73 cards (e.g. `shagrat_loot_bearer`)
- [ ] `Phases` — 73 cards (e.g. `spectral_adversary`) — *verify*: name seen in `state.rs:39`, no `ApiType::Phases` arm
- [ ] `Goad` — 70 cards (e.g. `sifa_grent`) — *verify*: name seen in `actions.rs:23035`, no `ApiType::Goad` arm
- [ ] `AddTurn` — 67 cards (e.g. `savor_the_moment`)
- [ ] `DamageResolve` — 67 cards (e.g. `self_destruct`)
- [ ] `Shuffle` — 66 cards (e.g. `soldier_of_fortune`) — *verify*: name seen in `mulligan.rs:83`, no `ApiType::Shuffle` arm
- [ ] `BecomeMonarch` — 65 cards (e.g. `staunch_throneguard`) — *verify*: name seen in `?`, no `ApiType::BecomeMonarch` arm
- [ ] `Repeat` — 60 cards (e.g. `strategy_schmategy`) — *verify*: name seen in `?`, no `ApiType::Repeat` arm
- [ ] `AddPhase` — 59 cards (e.g. `scourge_of_the_throne`)
- [ ] `ChooseNumber` — 59 cards (e.g. `scrying_glass`)
- [ ] `MultiplyCounter` — 56 cards (e.g. `she_hulk_attorney_at_law`)
- [ ] `Nothing` — 54 cards (e.g. `surveillance_monitor`) — *verify*: name seen in `matcher.rs:920`, no `ApiType::Nothing` arm
- [ ] `Debuff` — 53 cards (e.g. `sentry_oak`) — *verify*: name seen in `actions.rs:37523`, no `ApiType::Debuff` arm
- [ ] `Protection` — 53 cards (e.g. `stave_off`) — *verify*: name seen in `ai.rs:643`, no `ApiType::Protection` arm
- [ ] `Connive` — 52 cards (e.g. `scurrilous_sentry`)
- [ ] `LosesGame` — 51 cards (e.g. `strixhaven_stadium`)
- [ ] `TapOrUntap` — 50 cards (e.g. `sewer_veillance_cam`)

### Tier 3 — 20-49 cards — 39 variants, 1299 card-instances

- [ ] `SetLife` — 49 cards (e.g. `sanctum_of_serra`) — *verify*: name seen in `actions.rs:41278`, no `ApiType::SetLife` arm
- [ ] `ManaReflected` — 47 cards (e.g. `sasaya_orochi_ascendant_sasayas_essence`) — *verify*: name seen in `state.rs:1283`, no `ApiType::ManaReflected` arm
- [ ] `Venture` — 46 cards (e.g. `shortcut_seeker`)
- [ ] `WinsGame` — 45 cards (e.g. `simic_ascendancy`)
- [ ] `ChangeTargets` — 44 cards (e.g. `shunt`)
- [ ] `Explore` — 44 cards (e.g. `seekers_squire`) — *verify*: name seen in `actions.rs:37987`, no `ApiType::Explore` arm
- [ ] `Draft` — 42 cards (e.g. `slimefoot_thallid_transplant`)
- [ ] `ExchangeControl` — 39 cards (e.g. `shifting_grift`)
- [ ] `ReplaceDamage` — 39 cards (e.g. `sphere_of_purity`) — *verify*: name seen in `actions.rs:44982`, no `ApiType::ReplaceDamage` arm
- [ ] `ReplaceToken` — 39 cards (e.g. `stridehangar_automaton`)
- [ ] `Earthbend` — 38 cards (e.g. `solid_ground`)
- [ ] `ManifestDread` — 38 cards (e.g. `stay_hidden_stay_silent`)
- [ ] `PutSticker` — 38 cards (e.g. `scampire`)
- [ ] `ReplaceCounter` — 38 cards (e.g. `shang_chi_martial_mentor`)
- [ ] `Discover` — 37 cards (e.g. `scalesoul_gnome`) — *verify*: name seen in `actions.rs:47421`, no `ApiType::Discover` arm
- [ ] `Poison` — 37 cards (e.g. `sabertooth_cobra`) — *verify*: name seen in `state.rs:1962`, no `ApiType::Poison` arm
- [ ] `Empower` — 36 cards (e.g. `solve_for_disappointment`)
- [ ] `RearrangeTopOfLibrary` — 35 cards (e.g. `sage_of_epityr`)
- [ ] `Fog` — 34 cards (e.g. `sunstone`) — *verify*: name seen in `state.rs:1487`, no `ApiType::Fog` arm
- [ ] `Incubate` — 34 cards (e.g. `sunder_the_gateway`)
- [ ] `TwoPiles` — 34 cards (e.g. `saurons_ransom`)
- [ ] `Vote` — 34 cards (e.g. `selvalas_stampede`) — *verify*: name seen in `state.rs:2312`, no `ApiType::Vote` arm
- [ ] `Manifest` — 33 cards (e.g. `soul_strike_technique`) — *verify*: name seen in `?`, no `ApiType::Manifest` arm
- [ ] `MoveCounter` — 33 cards (e.g. `simic_guildmage`) — *verify*: name seen in `?`, no `ApiType::MoveCounter` arm
- [ ] `ReplaceMana` — 30 cards (e.g. `reality_twist`) — *verify*: name seen in `actions.rs:34750`, no `ApiType::ReplaceMana` arm
- [ ] `Clash` — 29 cards (e.g. `sentry_oak`)
- [ ] `EachDamage` — 29 cards (e.g. `solar_blaze`)
- [ ] `RemoveFromCombat` — 29 cards (e.g. `shakedown_heavy`)
- [ ] `MustBlock` — 27 cards (e.g. `sisters_of_stone_death`) — *verify*: name seen in `state.rs:1625`, no `ApiType::MustBlock` arm
- [ ] `PermanentCreature` — 27 cards (e.g. `stitched_drake`)
- [ ] `AssembleContraption` — 23 cards (e.g. `steamflogger_temp`)
- [ ] `Learn` — 23 cards (e.g. `study_break`)
- [ ] `TakeInitiative` — 23 cards (e.g. `seasoned_dungeoneer`)
- [ ] `OpenAttraction` — 22 cards (e.g. `step_right_up`)
- [ ] `Radiation` — 22 cards (e.g. `struggle_for_project_purity`)
- [ ] `Abandon` — 21 cards (e.g. `reality_is_mine_to_control`)
- [ ] `Intensify` — 21 cards (e.g. `summitfest_closing_ceremony`)
- [ ] `RemoveCounterAll` — 20 cards (e.g. `sporogenesis`)
- [ ] `ReplaceSplitDamage` — 20 cards (e.g. `shaman_en_kor`) — *verify*: name seen in `actions.rs:3502`, no `ApiType::ReplaceSplitDamage` arm

### Tier 4 — 5-19 cards — 35 variants, 335 card-instances

- [ ] `SkipPhase` — 18 cards (e.g. `shisato_whispering_hunter`)
- [ ] `ChangeText` — 17 cards (e.g. `spectral_shift`)
- [ ] `DayTime` — 15 cards (e.g. `sunstreak_phoenix`)
- [ ] `Airbend` — 13 cards (e.g. `glider_staff`)
- [ ] `Detain` — 13 cards (e.g. `stormcage_containment_facility`)
- [ ] `SkipTurn` — 13 cards (e.g. `ral_zarek_guest_lecturer`)
- [ ] `VillainousChoice` — 13 cards (e.g. `sycorax_commander`)
- [ ] `DigMultiple` — 12 cards (e.g. `selective_adaptation`)
- [ ] `Endure` — 12 cards (e.g. `sandskitter_outrider`)
- [ ] `AddOrRemoveCounter` — 11 cards (e.g. `sigurd_jarl_of_ravensthorpe`)
- [ ] `Balance` — 11 cards (e.g. `restore_balance`)
- [ ] `Cloak` — 11 cards (e.g. `sleuth_instructor`)
- [ ] `ControlPlayer` — 11 cards (e.g. `sorin_markov`)
- [ ] `ProtectionAll` — 11 cards (e.g. `samite_elder`)
- [ ] `ChangeCombatants` — 10 cards (e.g. `stormforged_armor`)
- [ ] `EndOfTurn` — 10 cards (e.g. `slave_of_bolas`) — *verify*: name seen in `actions.rs:47656`, no `ApiType::EndOfTurn` arm
- [ ] `GainControlVariant` — 10 cards (e.g. `scrambleverse`)
- [ ] `Recruit` — 10 cards (e.g. `sound_the_trumpets`)
- [ ] `TimeTravel` — 10 cards (e.g. `rotating_fireplace`)
- [ ] `EndTurn` — 9 cards (e.g. `sundial_of_the_infinite`)
- [ ] `Assimilate` — 8 cards (e.g. `death_is_irrelevant`)
- [ ] `ExchangeLife` — 8 cards (e.g. `soul_conduit`)
- [ ] `Heist` — 8 cards (e.g. `grave_expectations`)
- [ ] `Unattach` — 8 cards (e.g. `stolen_uniform`) — *verify*: name seen in `actions.rs:12736`, no `ApiType::Unattach` arm
- [ ] `GainOwnership` — 7 cards (e.g. `darkpact`)
- [ ] `Meld` — 7 cards (e.g. `gisela_the_broken_blade_brisela_voice_of_nightmares`)
- [ ] `Blight` — 6 cards (e.g. `sinister_gnarlbark`) — *verify*: name seen in `actions.rs:6886`, no `ApiType::Blight` arm
- [ ] `ChooseEvenOdd` — 6 cards (e.g. `gollum_riddle_master`)
- [ ] `ControlSpell` — 6 cards (e.g. `sudden_substitution`)
- [ ] `LookAt` — 6 cards (e.g. `smoke_teller`) — *verify*: name seen in `?`, no `ApiType::LookAt` arm
- [ ] `AssignGroup` — 5 cards (e.g. `regnas_sanction`)
- [ ] `BecomesBlocked` — 5 cards (e.g. `dazzling_beauty`)
- [ ] `BlankLine` — 5 cards (e.g. `path_of_the_enigma`)
- [ ] `ChooseDirection` — 5 cards (e.g. `teyo_geometric_tactician`)
- [ ] `DrainMana` — 5 cards (e.g. `drain_power`)

### Tier 5 — 1-4 cards — 31 variants, 61 card-instances

- [ ] `UnlockDoor` — 4 cards (e.g. `ghostly_dancers`)
- [ ] `BidLife` — 3 cards (e.g. `illicit_auction`)
- [ ] `Block` — 3 cards (e.g. `false_orders`) — *verify*: name seen in `ai.rs:197`, no `ApiType::Block` arm
- [ ] `ExchangeLifeVariant` — 3 cards (e.g. `tree_of_perdition`)
- [ ] `HealDamage` — 3 cards (e.g. `dr_mccoy_surly_surgeon`)
- [ ] `Regeneration` — 3 cards (e.g. `knight_of_the_holy_nimbus`) — *verify*: name seen in `state.rs:147`, no `ApiType::Regeneration` arm
- [ ] `ReverseTurnOrder` — 3 cards (e.g. `time_distortion`)
- [ ] `Subgame` — 3 cards (e.g. `shahrazad`)
- [ ] `ActivateAbility` — 2 cards (e.g. `drain_power`)
- [ ] `ChangeSpeed` — 2 cards (e.g. `spikeshell_harrier`)
- [ ] `ChangeX` — 2 cards (e.g. `glava_five_advents_mage`)
- [ ] `ChooseSector` — 2 cards (e.g. `space_beleren`)
- [ ] `EndCombatPhase` — 2 cards (e.g. `mandate_of_peace`)
- [ ] `ExchangePower` — 2 cards (e.g. `serene_master`)
- [ ] `ExchangeTextBox` — 2 cards (e.g. `deadpool_trading_card`)
- [ ] `FlipOntoBattlefield` — 2 cards (e.g. `falling_star`)
- [ ] `GameDrawn` — 2 cards (e.g. `divine_intervention`)
- [ ] `LosePerpetual` — 2 cards (e.g. `racketeer_boss`)
- [ ] `RemoveFromMatch` — 2 cards (e.g. `blacker_lotus`)
- [ ] `ReorderZone` — 2 cards (e.g. `search_for_survivors`)
- [ ] `SwitchBlock` — 2 cards (e.g. `sorrows_path`)
- [ ] `AdvanceCrank` — 1 cards (e.g. `clock_of_doooooooooooom`)
- [ ] `Camouflage` — 1 cards (e.g. `camouflage`) — *verify*: name seen in `state.rs:2593`, no `ApiType::Camouflage` arm
- [ ] `ClaimThePrize` — 1 cards (e.g. `pick_a_beeble`)
- [ ] `ExchangeControlVariant` — 1 cards (e.g. `cultural_exchange`)
- [ ] `ExchangeZone` — 1 cards (e.g. `darkpact`)
- [ ] `MultiplePiles` — 1 cards (e.g. `whims_of_the_fates`)
- [ ] `PermanentNoncreature` — 1 cards (e.g. `bridge_from_below`)
- [ ] `RemoveFromGame` — 1 cards (e.g. `awol`)
- [ ] `RestartGame` — 1 cards (e.g. `karn_liberated`)
- [ ] `TapOrUntapAll` — 1 cards (e.g. `turnabout`)

## Excluded

- **Dead variants (11)** — declared but used by zero cards; port only if a future card needs
  them: `Bond`, `ClassLevelUp`, `Encode`, `Haunt`, `Mutate`, `PlayLandVariant`, `ChangeZoneResolve`, `CompanionChoose`, `InternalLegendaryRule`, `InternalIgnoreEffect`, `InternalRadiation`.
- **Already wired (31)** — referenced as `ApiType::X` in `forge-live`; not batches here.

## Gap B — `StaticAbilities$` / `ReplacementEffects$` tokens (deferred)

The 298 `PLAN.md` 40.3.5 batches covered the token vocabulary, but **107 distinct tokens are
never mentioned** in `PLAN.md` / `PROGRESS.md`. All are used by at least one card; 92 of them
are single-card tokens (the highest frequency is 4: `CantCast`, `CantPhaseIn`). Tracked here
so they are not lost, but deliberately **not** part of the frequency-ordered work above.

