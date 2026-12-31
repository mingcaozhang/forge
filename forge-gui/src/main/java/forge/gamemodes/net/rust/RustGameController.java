package forge.gamemodes.net.rust;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import forge.game.card.CardView;
import forge.game.phase.PhaseType;
import forge.game.player.PlayerView;
import forge.game.spellability.SpellAbilityView;
import forge.game.spellability.StackItemView;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.DrawOfferMessage;
import forge.gamemodes.match.NextGameDecision;
import forge.gamemodes.match.YieldController;
import forge.gamemodes.match.YieldStateSnapshot;
import forge.gamemodes.match.YieldUpdate;
import forge.interfaces.IDevModeCheats;
import forge.interfaces.IGameController;
import forge.interfaces.IMacroSystem;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.game.player.actions.PlayerAction;
import forge.player.AutoYieldStore;
import forge.util.ITriggerEvent;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;

public final class RustGameController implements IGameController {

    private final RustClient client;
    private final YieldController yieldController = new YieldController(null);
    private final IMacroSystem macros = new NoOpMacroSystem();
    private volatile Runnable onActionSent;
    private volatile java.util.Set<Integer> allowedCardIds;
    private volatile java.util.Set<Integer> allowedPlayerIds;
    private volatile java.util.Set<Integer> allowedStackItemIds;
    private volatile PlayerView endTurnPlayer;
    private volatile boolean undoOnCancelArmed;
    private volatile boolean attackStagingArmed;
    private volatile java.util.Set<Integer> stagedAttackCardIds = java.util.Set.of();
    private volatile boolean blockStagingArmed;
    private volatile boolean payManaMode;

    public RustGameController(final RustClient client) {
        this.client = client;
    }

    void setOnActionSent(final Runnable onActionSent) {
        this.onActionSent = onActionSent;
    }

    /**
     * Restricts card/player/stack clicks to the active prompt's legal candidates.
     * Forge's Swing {@code VZone} forwards every left/right click on any card
     * panel to {@link #selectCard}, even while deciding Keep/Mulligan or
     * inspecting non-playable cards; filtering here turns stray clicks into
     * harmless no-ops instead of sending illegal actions to the Rust server.
     */
    void setAllowedSelections(final java.util.Set<Integer> cards,
                              final java.util.Set<Integer> players,
                              final java.util.Set<Integer> stackItems) {
        this.allowedCardIds = cards;
        this.allowedPlayerIds = players;
        this.allowedStackItemIds = stackItems;
    }

    /**
     * Arms the pass-priority "End Turn" state: while armed, {@link
     * #selectButtonCancel()} dispatches {@code SetAutoPassUntilEndOfTurn(true)}
     * for the given player followed by {@code Ok} (pass priority) instead of a
     * stray {@code Cancel}, mirroring native Java's
     * {@code InputPassPriority.onCancel} → {@code autoPassUntilEndOfTurn}.
     * The session clears the arm when a new prompt surfaces.
     */
    void armEndTurnOnCancel(final PlayerView player) {
        this.endTurnPlayer = player;
    }

    /** Disarms the pass-priority "End Turn" state (stale after the next prompt or action). */
    void clearEndTurnOnCancel() {
        this.endTurnPlayer = null;
    }

    /**
     * Arms the pass-priority "Undo (n)" state: while armed, {@link
     * #selectButtonCancel()} dispatches {@code UndoLastAction} instead of the
     * End Turn sequence, mirroring native {@code
     * InputPassPriority.showNormalPrompt}'s undo branch (the engine rewinds
     * while it still has undo-stack entries). The session arms this while a
     * pass-priority prompt surfaces with {@code undoCount > 0} and clears it
     * with any new prompt.
     */
    void armUndoOnCancel() {
        this.undoOnCancelArmed = true;
    }

    /** Disarms the pass-priority "Undo (n)" state (stale after the next prompt or action). */
    void clearUndoOnCancel() {
        this.undoOnCancelArmed = false;
    }

    /**
     * Arms the declare-attackers staging mirror: while armed, {@link
     * #selectCard} toggles the clicked candidates into {@code
     * stagedAttackCardIds} — mirroring the Rust session's {@code
     * stage_attackers} (the wire carries no staging state) — so the ATTACK
     * prompt's second button reads "Call Back" vs "Alpha Strike" and
     * {@link #selectButtonCancel()} dispatches Cancel ("Call Back") with
     * attackers staged or Alpha Strike with nothing staged, like native
     * {@code InputAttack}. The session arms this while the ATTACK prompt shows
     * (keeping the mirror across re-emits) and clears it with any other prompt.
     */
    void armAttackStaging() {
        this.attackStagingArmed = true;
    }

    /** Disarms the staging mirror and forgets the staged attackers. */
    void clearAttackStaging() {
        this.attackStagingArmed = false;
        this.stagedAttackCardIds = java.util.Set.of();
    }

    /** Whether at least one attacker is mirrored as staged for the ATTACK prompt. */
    boolean hasStagedAttackers() {
        return !stagedAttackCardIds.isEmpty();
    }

    /**
     * Arms the declare-blockers staging route: while armed, {@link
     * #selectCard} and {@link #selectPlayer} dispatch through {@link
     * #sendControlAction} so blocker clicks never clear the prompt UI for a
     * frame — the server re-emits the BLOCK prompt with the updated CombatView
     * (staged/planned blockers feed the session's "Call Back" button), and a
     * cleared-then-repopulated prompt would flicker. The session arms this
     * while the BLOCK prompt shows and clears it with any other prompt.
     */
    void armBlockStaging() {
        this.blockStagingArmed = true;
    }

    /** Disarms the declare-blockers staging route (any other prompt or torn-down prompt UI). */
    void clearBlockStaging() {
        this.blockStagingArmed = false;
    }

    /**
     * Whether an ATTACK-prompt click stages this card in the mirror: only the
     * human's own battlefield creatures toggle as attackers. The Rust server
     * also lists opponent planeswalkers in the ATTACK prompt's cardCandidates
     * as defender clicks (CR 508.1b; session/combat.rs {@code stage_attackers})
     * — those set the session's current attack defender server-side and must
     * not be confused with staged attackers. A card whose controller has not
     * resolved yet is treated as the human's so tracker lag cannot silently
     * disable staging (the live server always sends Controller for every card).
     */
    private static boolean isOwnBattlefieldAttackCandidate(final CardView card) {
        if (card.getZone() != ZoneType.Battlefield) {
            return false;
        }
        final PlayerView controller = card.getController();
        return controller == null || controller.getId() == RustGameSession.HUMAN_SEAT;
    }

    /**
     * Arms PayMana mode while the Rust server's PAY_MANA prompt is up:
     * {@link #selectCard} and {@link #useMana} then skip the prompt-clearing
     * hook, because the server re-emits the PAY_MANA prompt (via a snapshot)
     * after every source tap and floating-mana spend — wiping the prompt UI
     * in between would flicker it away until the re-emit arrives. The session
     * arms this while the PAY_MANA prompt shows and clears it with any other
     * prompt or a torn-down prompt UI.
     */
    void armPayMana() {
        this.payManaMode = true;
    }

    /** Disarms PayMana mode (any other prompt or a torn-down prompt UI). */
    void clearPayMana() {
        this.payManaMode = false;
    }

    @Override
    public YieldController getYieldController() {
        return yieldController;
    }

    @Override
    public void useMana(final byte color) {
        final JsonElement useMana = objectAction("UseMana", fields(
                new String[]{"color"},
                new JsonElement[]{new JsonPrimitive(color)}
        ));
        if (payManaMode) {
            // The server keeps the PAY_MANA prompt up for a floating-mana
            // spend (the mana stays in the pool until Ok casts), so don't
            // clear the payment prompt UI prematurely.
            sendControlAction(useMana);
        } else {
            sendAction(useMana);
        }
    }

    @Override
    public void undoLastAction() {
        sendAction(unitAction("UndoLastAction"));
    }

    @Override
    public void selectPlayer(final PlayerView playerView, final ITriggerEvent triggerEvent) {
        final java.util.Set<Integer> allowed = allowedPlayerIds;
        if (playerView == null || (allowed != null && !allowed.contains(playerView.getId()))) {
            return;
        }
        final JsonElement selectPlayer = objectAction("SelectPlayer", fields(
                new String[]{"player"},
                new JsonElement[]{new JsonPrimitive(playerView.getId())}
        ));
        if (payManaMode || attackStagingArmed || blockStagingArmed) {
            // Defender clicks during ATTACK staging re-emit the prompt via a
            // snapshot, so keep the prompt UI up (see selectCard).
            sendControlAction(selectPlayer);
        } else {
            sendAction(selectPlayer);
        }
    }

    @Override
    public boolean selectCard(final CardView cardView, final List<CardView> otherCardViewsToSelect, final ITriggerEvent triggerEvent) {
        final java.util.Set<Integer> allowed = allowedCardIds;
        if (cardView == null || (allowed != null && !allowed.contains(cardView.getId()))) {
            return false;
        }
        JsonArray otherCards = new JsonArray();
        final java.util.Set<Integer> sent = new java.util.HashSet<>();
        final java.util.Set<Integer> staging = new java.util.HashSet<>();
        sent.add(cardView.getId());
        if (isOwnBattlefieldAttackCandidate(cardView)) {
            staging.add(cardView.getId());
        }
        if (otherCardViewsToSelect != null) {
            for (CardView other : otherCardViewsToSelect) {
                if (other != null && (allowed == null || allowed.contains(other.getId()))) {
                    otherCards.add(other.getId());
                    sent.add(other.getId());
                    if (isOwnBattlefieldAttackCandidate(other)) {
                        staging.add(other.getId());
                    }
                }
            }
        }
        if (attackStagingArmed) {
            // Mirror the session's stage_attackers toggle (a click stages, a
            // re-click recalls) so the ATTACK prompt's second button tracks the
            // staging across re-emits like native InputAttack. Only the human's
            // own battlefield cards toggle: the ATTACK prompt also offers
            // opponent planeswalkers as defender clicks (CR 508.1b —
            // stage_attackers sets the session's current attack defender
            // server-side), and those must never enter the attacker mirror.
            final java.util.Set<Integer> next = new java.util.HashSet<>(stagedAttackCardIds);
            for (final int id : staging) {
                if (!next.remove(id)) {
                    next.add(id);
                }
            }
            stagedAttackCardIds = java.util.Set.copyOf(next);
        }
        final JsonElement selectCard = objectAction("SelectCard", fields(
                new String[]{"card", "otherCards"},
                new JsonElement[]{new JsonPrimitive(cardView.getId()), otherCards}
        ));
        if (payManaMode || attackStagingArmed || blockStagingArmed) {
            // Tapping a mana source re-emits the PAY_MANA prompt via a
            // snapshot, and ATTACK/BLOCK staging clicks re-emit the prompt
            // with the updated CombatView, so keep the prompt UI up instead of
            // clearing it for a frame (native InputPayMana/InputAttack/
            // InputBlock keep the prompt through each click).
            sendControlAction(selectCard);
        } else {
            sendAction(selectCard);
        }
        return true;
    }

    @Override
    public void selectButtonOk() {
        if (attackStagingArmed) {
            // Ok confirms the staged attackers (an empty staging skips combat);
            // the session consumes or clears the staging either way.
            stagedAttackCardIds = java.util.Set.of();
        }
        sendAction(unitAction("Ok"));
    }

    @Override
    public void selectButtonCancel() {
        if (undoOnCancelArmed) {
            // Native InputPassPriority: while the engine can rewind, the
            // second button undoes the last action instead of ending the turn.
            this.undoOnCancelArmed = false;
            undoLastAction();
            return;
        }
        final PlayerView endTurnPlayer = this.endTurnPlayer;
        if (endTurnPlayer != null) {
            this.endTurnPlayer = null;
            sendYieldUpdate(new YieldUpdate.SetAutoPassUntilEndOfTurn(endTurnPlayer, true));
            sendAction(unitAction("Ok"));
            return;
        }
        if (attackStagingArmed) {
            // Native InputAttack.onCancel: with attackers staged, Cancel recalls
            // them all (the session clears the staging); with nothing staged it
            // alpha strikes instead.
            final boolean staged = !stagedAttackCardIds.isEmpty();
            stagedAttackCardIds = java.util.Set.of();
            sendAction(unitAction(staged ? "Cancel" : "AlphaStrike"));
            return;
        }
        sendAction(unitAction("Cancel"));
    }

    @Override
    public void selectAbility(final SpellAbilityView sa) {
        selectAbilityId(sa.getId());
    }

    /** Sends {@code SelectAbility} for a synthetic 1-based ability or mode index. */
    void selectAbilityId(final int abilityId) {
        sendAction(objectAction("SelectAbility", fields(
                new String[]{"ability"},
                new JsonElement[]{new JsonPrimitive(abilityId)}
        )));
    }

    @Override
    public void selectStackItem(final StackItemView item) {
        final java.util.Set<Integer> allowed = allowedStackItemIds;
        if (item == null || (allowed != null && !allowed.contains(item.getId()))) {
            return;
        }
        sendAction(objectAction("SelectStackItem", fields(
                new String[]{"item"},
                new JsonElement[]{new JsonPrimitive(item.getId())}
        )));
    }

    @Override
    public void nextGameDecision(final NextGameDecision decision) {
        sendAction(objectAction("NextGameDecision", fields(
                new String[]{"decision"},
                new JsonElement[]{new JsonPrimitive(decision.name())}
        )));
    }

    @Override
    public boolean mayLookAtAllCards() {
        return false;
    }

    @Override
    public String getActivateDescription(final CardView card) {
        return null;
    }

    @Override
    public void concede() {
        sendAction(unitAction("Concede"));
    }

    @Override
    public void drawOfferAction(final DrawOfferMessage.Action action) {
        sendAction(objectAction("DrawOffer", fields(
                new String[]{"action"},
                new JsonElement[]{new JsonPrimitive(action.name())}
        )));
    }

    @Override
    public IDevModeCheats cheat() {
        return IDevModeCheats.NO_CHEAT;
    }

    @Override
    public boolean canPlayUnlimitedLands() {
        return false;
    }

    @Override
    public void alphaStrike() {
        if (attackStagingArmed) {
            // The menu/dock/shortcut alpha strike stages everything and confirms
            // at once; the staging is consumed like the Ok path.
            stagedAttackCardIds = java.util.Set.of();
        }
        sendAction(unitAction("AlphaStrike"));
    }

    @Override
    public void reorderHand(final CardView card, final int index) {
        sendControlAction(objectAction("ReorderHand", fields(
                new String[]{"card", "index"},
                new JsonElement[]{new JsonPrimitive(card.getId()), new JsonPrimitive(index)}
        )));
    }

    @Override
    public void requestResync() {
        // The Rust server answers `RequestResync` by re-emitting the current
        // prompt as a fresh snapshot. Silent actions — a floating-mana spend
        // whose pool update is a bare delta, or an undo with nothing recorded —
        // leave no prompt to settle on, so the parity driver re-offers the stop
        // with this exactly as `act_quiet` falls back to `request_resync`.
        sendAction(unitAction("RequestResync"));
    }

    @Override
    public void setShouldAutoYield(final String key, final boolean autoYield, final boolean isAbilityScope) {
        String storageKey = yieldController.setShouldAutoYield(key, autoYield, isAbilityScope);
        sendYieldUpdateToServer(new YieldUpdate.CardAutoYield(storageKey, autoYield));
    }

    @Override
    public void setDisableAutoYields(final boolean disable) {
        yieldController.setDisableAutoYields(disable);
        sendYieldUpdateToServer(new YieldUpdate.SetDisableYields(disable));
    }

    @Override
    public void setTriggerDecision(final String key, final AutoYieldStore.TriggerDecision decision, final boolean isAbilityScope) {
        String storageKey = yieldController.setTriggerDecision(key, decision, isAbilityScope);
        sendYieldUpdateToServer(new YieldUpdate.TriggerDecision(storageKey, decision));
    }

    @Override
    public void setDisableAutoTriggers(final boolean disable) {
        yieldController.setDisableAutoTriggers(disable);
        sendYieldUpdateToServer(new YieldUpdate.SetDisableTriggers(disable));
    }

    @Override
    public void applyYieldUpdate(final YieldUpdate update) {
        yieldController.apply(update);
    }

    @Override
    public void sendYieldUpdate(final YieldUpdate update) {
        applyYieldUpdate(update);
        sendYieldUpdateToServer(update);
    }

    /**
     * Ships the GUI's initial skip-phase pill states and persistent yield prefs
     * to the Rust server in one {@code SeedFromClient} message without clearing
     * the active prompt UI.
     */
    public void seedYieldStateOnHost(final Map<PlayerView, EnumSet<PhaseType>> skipPhases) {
        sendYieldUpdateToServer(new YieldUpdate.SeedFromClient(yieldController.buildClientSnapshot(skipPhases)));
    }

    @Override
    public void setYieldPref(final FPref pref, final String value) {
        sendYieldUpdateToServer(new YieldUpdate.SetYieldPref(pref, value));
    }

    @Override
    public IMacroSystem macros() {
        return macros;
    }

    private void sendAction(final JsonElement action) {
        final Runnable hook = onActionSent;
        if (hook != null) {
            hook.run();
        }
        client.sendAction(action);
    }

    /**
     * Sends a non-prompt-consuming control update (phase-stop toggle, yield
     * seed, hand reorder) without clearing the currently displayed prompt UI.
     */
    private void sendControlAction(final JsonElement action) {
        client.sendAction(action);
    }

    private void sendYieldUpdateToServer(final YieldUpdate update) {
        sendControlAction(objectAction("Yield", fields(
                new String[]{"update"},
                new JsonElement[]{yieldActionPayload(update)}
        )));
    }

    private static JsonElement yieldActionPayload(final YieldUpdate update) {
        if (update instanceof YieldUpdate.SetMarker marker) {
            return fields(
                    new String[]{"SetMarker"},
                    new JsonElement[]{fields(
                            new String[]{"phaseOwner", "phase", "atOrPastAtClick"},
                            new JsonElement[]{
                                    new JsonPrimitive(marker.phaseOwner().getId()),
                                    new JsonPrimitive(marker.phase().name()),
                                    new JsonPrimitive(marker.atOrPastAtClick())
                            }
                    )}
            );
        }
        if (update instanceof YieldUpdate.ClearMarker marker) {
            return fields(
                    new String[]{"ClearMarker"},
                    new JsonElement[]{fields(
                            new String[]{"player"},
                            new JsonElement[]{new JsonPrimitive(marker.player().getId())}
                    )}
            );
        }
        if (update instanceof YieldUpdate.StackYield yield) {
            return fields(
                    new String[]{"StackYield"},
                    new JsonElement[]{fields(
                            new String[]{"player", "active", "respectsInterrupts"},
                            new JsonElement[]{
                                    new JsonPrimitive(yield.player().getId()),
                                    new JsonPrimitive(yield.active()),
                                    new JsonPrimitive(yield.respectsInterrupts())
                            }
                    )}
            );
        }
        if (update instanceof YieldUpdate.SetAutoPassUntilEndOfTurn update1) {
            return fields(
                    new String[]{"SetAutoPassUntilEndOfTurn"},
                    new JsonElement[]{fields(
                            new String[]{"player", "active"},
                            new JsonElement[]{
                                    new JsonPrimitive(update1.player().getId()),
                                    new JsonPrimitive(update1.active())
                            }
                    )}
            );
        }
        if (update instanceof YieldUpdate.CardAutoYield yield) {
            return fields(
                    new String[]{"CardAutoYield"},
                    new JsonElement[]{fields(
                            new String[]{"cardKey", "active"},
                            new JsonElement[]{
                                    new JsonPrimitive(yield.cardKey()),
                                    new JsonPrimitive(yield.active())
                            }
                    )}
            );
        }
        if (update instanceof YieldUpdate.TriggerDecision decision) {
            return fields(
                    new String[]{"TriggerDecision"},
                    new JsonElement[]{fields(
                            new String[]{"storageKey", "decision"},
                            new JsonElement[]{
                                    new JsonPrimitive(decision.storageKey()),
                                    new JsonPrimitive(decision.decision().name())
                            }
                    )}
            );
        }
        if (update instanceof YieldUpdate.SetDisableYields update1) {
            return fields(
                    new String[]{"SetDisableYields"},
                    new JsonElement[]{fields(
                            new String[]{"disabled"},
                            new JsonElement[]{new JsonPrimitive(update1.disabled())}
                    )}
            );
        }
        if (update instanceof YieldUpdate.SetDisableTriggers update1) {
            return fields(
                    new String[]{"SetDisableTriggers"},
                    new JsonElement[]{fields(
                            new String[]{"disabled"},
                            new JsonElement[]{new JsonPrimitive(update1.disabled())}
                    )}
            );
        }
        if (update instanceof YieldUpdate.SkipPhase skipPhase) {
            return fields(
                    new String[]{"SkipPhase"},
                    new JsonElement[]{fields(
                            new String[]{"turnPlayer", "phase", "skip"},
                            new JsonElement[]{
                                    new JsonPrimitive(skipPhase.turnPlayer().getId()),
                                    new JsonPrimitive(skipPhase.phase().name()),
                                    new JsonPrimitive(skipPhase.skip())
                            }
                    )}
            );
        }
        if (update instanceof YieldUpdate.SetYieldPref pref) {
            return fields(
                    new String[]{"SetYieldPref"},
                    new JsonElement[]{fields(
                            new String[]{"pref", "value"},
                            new JsonElement[]{
                                    new JsonPrimitive(pref.pref().name()),
                                    new JsonPrimitive(pref.value())
                            }
                    )}
            );
        }
        if (update instanceof YieldUpdate.SeedFromClient seed) {
            return fields(
                    new String[]{"SeedFromClient"},
                    new JsonElement[]{fields(
                            new String[]{"snapshot"},
                            new JsonElement[]{yieldStateSnapshot(seed.snapshot())}
                    )}
            );
        }
        return new JsonPrimitive("ClearAbilityOrders");
    }

    private static JsonObject yieldStateSnapshot(final YieldStateSnapshot snapshot) {
        JsonObject result = new JsonObject();
        result.add("cardYields", stringArray(snapshot.cardYields()));
        result.add("abilityYields", stringArray(snapshot.abilityYields()));
        result.add("cardTriggerDecisions", triggerDecisionMap(snapshot.cardTriggerDecisions()));
        result.add("abilityTriggerDecisions", triggerDecisionMap(snapshot.abilityTriggerDecisions()));
        result.addProperty("autoYieldsDisabled", snapshot.autoYieldsDisabled());
        result.addProperty("autoTriggersDisabled", snapshot.autoTriggersDisabled());

        JsonObject skipPhases = new JsonObject();
        for (Map.Entry<PlayerView, EnumSet<PhaseType>> entry : snapshot.skipPhases().entrySet()) {
            skipPhases.add(String.valueOf(entry.getKey().getId()), stringArray(entry.getValue().stream().map(PhaseType::name).toList()));
        }
        result.add("skipPhases", skipPhases);

        JsonObject prefOverrides = new JsonObject();
        for (Map.Entry<FPref, String> entry : snapshot.prefOverrides().entrySet()) {
            prefOverrides.addProperty(entry.getKey().name(), entry.getValue());
        }
        result.add("prefOverrides", prefOverrides);
        return result;
    }

    private static JsonArray stringArray(final Iterable<String> values) {
        JsonArray array = new JsonArray();
        for (String value : values) {
            array.add(value);
        }
        return array;
    }

    private static JsonObject triggerDecisionMap(final Map<String, AutoYieldStore.TriggerDecision> values) {
        JsonObject result = new JsonObject();
        for (Map.Entry<String, AutoYieldStore.TriggerDecision> entry : values.entrySet()) {
            result.addProperty(entry.getKey(), entry.getValue().name());
        }
        return result;
    }

    private static JsonElement unitAction(final String name) {
        return new JsonPrimitive(name);
    }

    private static JsonObject objectAction(final String variant, final JsonObject fields) {
        JsonObject action = new JsonObject();
        action.add(variant, fields);
        return action;
    }

    private static JsonObject fields(final String[] names, final JsonElement[] values) {
        JsonObject object = new JsonObject();
        for (int i = 0; i < names.length; i++) {
            object.add(names[i], values[i]);
        }
        return object;
    }

    private static final class NoOpMacroSystem implements IMacroSystem {

        @Override
        public void addRememberedAction(final PlayerAction action) {
        }

        @Override
        public void setRememberedActions() {
        }

        @Override
        public void nextRememberedAction() {
        }

        @Override
        public String playbackText() {
            return null;
        }
    }
}
