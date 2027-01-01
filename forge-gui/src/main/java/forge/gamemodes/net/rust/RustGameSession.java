package forge.gamemodes.net.rust;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import forge.StaticData;
import forge.card.CardEdition;
import forge.card.CardRules;
import forge.card.CardTypeView;
import forge.card.ColorSet;
import forge.card.ICardFace;
import forge.card.mana.ManaCost;
import forge.game.GameEntityView;
import forge.game.GameLog;
import forge.game.GameLogEntry;
import forge.game.GameLogEntryType;
import forge.game.GameType;
import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.combat.CombatView;
import forge.game.keyword.KeywordCollectionView;
import forge.game.keyword.KeywordView;
import forge.game.phase.PhaseType;
import forge.game.player.PlayerView;
import forge.game.spellability.StackItemView;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.Selection;
import forge.gamemodes.net.DeltaPacket;
import forge.gui.interfaces.IGuiGame;
import forge.item.PaperCard;
import forge.player.PlayerZoneUpdate;
import forge.trackable.TrackableObject;
import forge.trackable.Tracker;
import forge.trackable.TrackableProperty;
import forge.trackable.TrackableTypes;
import forge.util.Localizer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class RustGameSession implements AutoCloseable {

    /** Seat the human plays; package-private so {@link RustGameController} can filter defender clicks. */
    static final int HUMAN_SEAT = 0;

    /** Zones whose cards are clickable on the tabletop; anything else needs a modal picker. */
    private static final java.util.Set<ZoneType> TABLETOP_ZONES = java.util.Set.of(
            ZoneType.Hand, ZoneType.Battlefield, ZoneType.Command);

    /**
     * Golden-rig names that have no real Forge card of the same name and must be
     * remapped before an image lookup. Real mode sends real card names directly,
     * so anything not listed here is resolved as-is.
     */
    private static final Map<String, String> RIG_TO_REAL_CARD = Map.of(
            "Baseline Bear", "Grizzly Bears"
    );
    private static final Map<String, CardMeta> REAL_CARD_META_CACHE = new ConcurrentHashMap<>();

    /**
     * Reverse {@link ZoneType#getTrackableProperty()} lookup so a changed player
     * zone-collection property maps back to the zone whose panel to refresh (SU6).
     */
    private static final Map<TrackableProperty, ZoneType> ZONE_BY_PROPERTY = buildZoneByProperty();

    private static Map<TrackableProperty, ZoneType> buildZoneByProperty() {
        final Map<TrackableProperty, ZoneType> byProperty = new EnumMap<>(TrackableProperty.class);
        for (final ZoneType zone : ZoneType.values()) {
            final TrackableProperty property = zone.getTrackableProperty();
            if (property != null) {
                byProperty.putIfAbsent(property, zone);
            }
        }
        return byProperty;
    }

    /**
     * Paper set types preferred for bridge art when several paper printings exist
     * (SU5): regular sets first, then anything else paper, then promo-ish prints
     * last. {@code ONLINE} sets are excluded from this ranking entirely and only
     * used as a fallback for truly Arena-only cards.
     */
    private static final Set<CardEdition.Type> PREFERRED_PAPER_TYPES = Set.of(
            CardEdition.Type.EXPANSION, CardEdition.Type.CORE, CardEdition.Type.COMMANDER,
            CardEdition.Type.DRAFT, CardEdition.Type.REPRINT);
    private static final Set<CardEdition.Type> AVOIDED_PAPER_TYPES = Set.of(
            CardEdition.Type.PROMO, CardEdition.Type.COLLECTOR_EDITION, CardEdition.Type.FUNNY);

    private record CardMeta(String imageKey, CardTypeView type, ManaCost manaCost, ColorSet colors, String oracleText) {
    }

    private final RustClient client;
    private final IGuiGame gui;
    private final RustGameController controller;

    private Tracker tracker;
    private GameView gameView;
    private long lastSequence = -1;
    private String humanName = "You";
    private String aiName = "AI";
    private boolean viewOpened;
    private int lastTurn = -1;
    private PhaseType lastPhase;
    private int lastActivePlayerId = -1;
    private List<Integer> lastStackIds = List.of();
    private List<String> lastCombatSignature;
    private String outcome;
    private String error;
    private JsonObject pendingPrompt;

    /**
     * Shadow baseline of the last applied line's decoded property maps per delta
     * key (SU6). A re-emitted snapshot (stray clicks, resyncs) carries the full
     * state of every object, so presence alone cannot mean "changed"; each line
     * is diffed against this baseline and only objects that actually differ drive
     * the incremental GUI update channels.
     */
    private final Map<Integer, Map<TrackableProperty, Object>> lastAppliedProps = new HashMap<>();

    /**
     * Packet/keys received before {@link #notifyViewOpened()} (the initial
     * snapshot arrives before {@code CMatchUI.openView} initializes {@code
     * sortedPlayers} and its {@code VField}/{@code VHand} views, so calling
     * {@code updateZones}/{@code updateLives}/{@code updateManaPool}/
     * {@code updateCards} earlier NPEs in {@code CMatchUI.getPlayerIndex}).
     * Flushed once when the view opens.
     */
    private DeltaPacket deferredPacket;
    private Set<Integer> deferredChangedKeys;

    public RustGameSession(final RustClient client, final IGuiGame gui) {
        this(client, gui, null);
    }

    public RustGameSession(final RustClient client, final IGuiGame gui,
                           final RustGameController controller) {
        this.client = client;
        this.gui = gui;
        this.controller = controller;
    }

    public void startMatch(final long seed, final String humanDeck, final String aiDeck,
                           final String humanName, final String aiName) {
        startMatch(
                seed,
                List.of(humanDeck, aiDeck),
                List.of(
                        new RustJsonLines.PlayerSpec(humanName, "human"),
                        new RustJsonLines.PlayerSpec(aiName, "ai")
                )
        );
    }

    /** Starts a 2-4 player Commander match on the Rust server (seat 0 human, remaining seats AI). */
    public void startMatch(final long seed, final List<String> decks,
                           final List<RustJsonLines.PlayerSpec> players) {
        if (players != null && !players.isEmpty()) {
            final String firstName = players.get(0).name();
            if (firstName != null && !firstName.isEmpty()) {
                this.humanName = firstName;
            }
            final List<String> oppNames = new ArrayList<>();
            for (int i = 1; i < players.size(); i++) {
                final String name = players.get(i).name();
                if (name != null && !name.isEmpty()) {
                    oppNames.add(name);
                }
            }
            if (!oppNames.isEmpty()) {
                this.aiName = String.join(", ", oppNames);
            }
        }
        RustJsonLines.RustLine firstLine = client.readLine();
        if (!"hello".equals(firstLine.type())) {
            throw RustProtocolException.invalidLine(firstLine.type());
        }
        client.sendHello();
        client.sendStart(seed, decks, players);
    }

    /** Reads one blocking line from the server. Intended to run off the EDT. */
    public RustJsonLines.RustLine readLine() {
        return client.readLine();
    }

    /** Applies one already-read line to the GUI. Intended to run on the EDT. */
    public void applyLine(final RustJsonLines.RustLine line) {
        switch (line.type()) {
            case "snapshot" -> applySnapshot(line.payload());
            case "delta" -> applyDelta(line.payload());
            case "outcome" -> outcome = line.payload().get("outcome").getAsString();
            case "error" -> error = line.payload().get("message").getAsString();
            default -> throw RustProtocolException.invalidLine(line.type());
        }
    }

    /** Reads one line and applies it. Convenience for single-threaded use. */
    public void applyNextLine() {
        applyLine(readLine());
    }

    /**
     * Marks the match screen open so subsequent snapshots/deltas drive turn,
     * phase, and incremental zone/card updates, and flushes any initial packet
     * that arrived before the view was opened.
     */
    public void notifyViewOpened() {
        viewOpened = true;
        if (deferredPacket != null) {
            final DeltaPacket packet = deferredPacket;
            final Set<Integer> changedKeys = deferredChangedKeys;
            deferredPacket = null;
            deferredChangedKeys = null;
            dispatchIncrementalUpdates(packet, changedKeys);
            recordAppliedProps(packet);
        }
    }

    /** Updates the turn header ("T:N [Commander]"), active phase pill, and stack panel when game state advances. */
    public void syncMatchChrome() {
        if (!viewOpened || gameView == null) {
            return;
        }
        final int turn = gameView.getTurn();
        final PhaseType phase = gameView.getPhase();
        final PlayerView active = gameView.getPlayerTurn();
        final int activeId = active != null ? active.getId() : -1;
        final boolean turnChanged = turn != lastTurn || activeId != lastActivePlayerId;
        final boolean phaseChanged = phase != lastPhase || activeId != lastActivePlayerId;
        if (active != null && turnChanged) {
            lastTurn = turn;
            lastActivePlayerId = activeId;
            gui.updateTurn(active);
        }
        if (phase != null && active != null && phaseChanged) {
            lastPhase = phase;
            lastActivePlayerId = activeId;
            gui.updatePhase(false);
        }
        final List<Integer> stackIds = new ArrayList<>();
        for (final StackItemView item : gameView.getStack()) {
            if (item != null) {
                stackIds.add(item.getId());
            }
        }
        if (!stackIds.equals(lastStackIds)) {
            lastStackIds = stackIds;
            gui.updateStack();
        }
        final List<String> combatSignature = combatSignature(gameView.getCombat());
        if (combatSignature != null && !combatSignature.equals(lastCombatSignature)) {
            lastCombatSignature = combatSignature;
            gui.showCombat();
            // Repaint the combatant card panels (Blocking defend shields and
            // TargetingOverlay red-attack/green-block arrows) so a click's
            // result renders immediately instead of waiting for the next
            // full refresh.
            final List<CardView> combatCards = combatCards(gameView.getCombat());
            if (!combatCards.isEmpty()) {
                gui.updateCards(combatCards);
            }
        }
    }

    /**
     * Stable per-attacker summary of the decoded combat bands (attacker id,
     * defender ref, blockers, planned blockers, each id-sorted) so re-decoding
     * an identical CombatView does not repaint. Null until a CombatView has
     * been decoded, and empty outside combat.
     */
    private static List<String> combatSignature(final CombatView combat) {
        if (combat == null) {
            return null;
        }
        final List<CardView> attackers = new ArrayList<>();
        combat.getAttackers().forEach(attackers::add);
        attackers.sort((a, b) -> Integer.compare(a.getId(), b.getId()));
        final List<String> signature = new ArrayList<>();
        for (final CardView attacker : attackers) {
            final GameEntityView defender = combat.getDefender(attacker);
            signature.add(attacker.getId()
                    + "->" + (defender == null ? "?" : (defender instanceof CardView ? "c" : "p") + defender.getId())
                    + " b" + cardIds(combat.getBlockers(attacker))
                    + " p" + cardIds(combat.getPlannedBlockers(attacker)));
        }
        return signature;
    }

    private static String cardIds(final Iterable<CardView> cards) {
        if (cards == null) {
            return "-";
        }
        final List<Integer> ids = new ArrayList<>();
        cards.forEach(card -> ids.add(card.getId()));
        ids.sort(Integer::compare);
        return ids.toString();
    }

    /**
     * The combatant card panels: attackers, their card defenders, committed
     * blockers, and planned blockers (deduped by instance) so a CombatView
     * change repaints Blocking shields and TargetingOverlay arrows.
     */
    private static List<CardView> combatCards(final CombatView combat) {
        final List<CardView> cards = new ArrayList<>();
        if (combat == null) {
            return cards;
        }
        final Set<CardView> seen = new HashSet<>();
        for (final CardView attacker : combat.getAttackers()) {
            addCombatCard(cards, seen, attacker);
            final GameEntityView defender = combat.getDefender(attacker);
            if (defender instanceof CardView defenderCard) {
                addCombatCard(cards, seen, defenderCard);
            }
            addCombatCards(cards, seen, combat.getBlockers(attacker));
            addCombatCards(cards, seen, combat.getPlannedBlockers(attacker));
        }
        return cards;
    }

    private static void addCombatCards(final List<CardView> cards, final Set<CardView> seen, final Iterable<CardView> candidates) {
        if (candidates == null) {
            return;
        }
        for (final CardView card : candidates) {
            addCombatCard(cards, seen, card);
        }
    }

    private static void addCombatCard(final List<CardView> cards, final Set<CardView> seen, final CardView card) {
        if (card != null && seen.add(card)) {
            cards.add(card);
        }
    }

    /** Whether the decoded combat already carries committed or planned blockers (a "Call Back" is meaningful). */
    private static boolean hasStagedOrPlannedBlockers(final CombatView combat) {
        if (combat == null) {
            return false;
        }
        for (final CardView attacker : combat.getAttackers()) {
            if (hasAnyCard(combat.getBlockers(attacker)) || hasAnyCard(combat.getPlannedBlockers(attacker))) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAnyCard(final Iterable<CardView> cards) {
        return cards != null && cards.iterator().hasNext();
    }

    public GameView getGameView() {
        return gameView;
    }

    public Tracker getTracker() {
        return tracker;
    }

    public long getLastSequence() {
        return lastSequence;
    }

    public String getOutcome() {
        return outcome;
    }

    public String getError() {
        return error;
    }

    private void applySnapshot(final JsonObject payload) {
        if (gameView == null) {
            int rootId = payload.get("gameView").getAsInt();
            tracker = new Tracker();
            gameView = GameView.forNetwork(rootId, tracker);
            gameView.set(TrackableProperty.GameType, GameType.Commander);
            gameView.set(TrackableProperty.IsCommander, true);
            gameView.set(TrackableProperty.Title, humanName + " vs " + aiName);
            gui.setGameView(gameView);
        }
        DeltaPacket packet = RustStateDecoder.decodeSnapshot(payload, tracker);
        applyRealCardIdentity(packet);
        final Set<Integer> changedKeys = computeChangedObjectKeys(packet);
        gui.applyDelta(packet);
        if (viewOpened) {
            dispatchIncrementalUpdates(packet, changedKeys);
            recordAppliedProps(packet);
        } else {
            deferredPacket = packet;
            deferredChangedKeys = changedKeys;
        }
        applyLogEntries(payload);
        lastSequence = packet.getSequenceNumber();
        pendingPrompt = extractPrompt(payload);
    }

    private void applyDelta(final JsonObject payload) {
        if (gameView == null) {
            throw RustProtocolException.invalidLine(payload.toString());
        }
        DeltaPacket packet = RustStateDecoder.decodeDelta(payload);
        applyRealCardIdentity(packet);
        final Set<Integer> changedKeys = computeChangedObjectKeys(packet);
        gui.applyDelta(packet);
        if (viewOpened) {
            dispatchIncrementalUpdates(packet, changedKeys);
            recordAppliedProps(packet);
        } else {
            deferredPacket = packet;
            deferredChangedKeys = changedKeys;
        }
        applyLogEntries(payload);
        lastSequence = packet.getSequenceNumber();
        pendingPrompt = null;
    }

    /**
     * Delta keys whose decoded property maps differ from the shadow baseline (SU6).
     * New objects always count as changed (the GUI just created or replaced them);
     * already-seen objects are compared property-by-property, so a re-emitted
     * snapshot whose state is identical to the last applied line yields nothing.
     */
    private Set<Integer> computeChangedObjectKeys(final DeltaPacket packet) {
        final Set<Integer> changed = new LinkedHashSet<>();
        changed.addAll(packet.getNewObjects().keySet());
        for (final Map.Entry<Integer, Map<TrackableProperty, Object>> entry : packet.getObjectDeltas().entrySet()) {
            if (!propsEqual(lastAppliedProps.get(entry.getKey()), entry.getValue())) {
                changed.add(entry.getKey());
            }
        }
        return changed;
    }

    /**
     * Dispatches the four incremental GUI update channels for the changed objects
     * of one decoded line (SU6), replacing the former per-line {@code setGameView}
     * re-drive that ran {@code refreshAllViews()} and tore down every PlayArea and
     * VHand (card flashing on each click). Turn/phase/stack/combat chrome stays
     * with {@link #syncMatchChrome()}.
     */
    private void dispatchIncrementalUpdates(final DeltaPacket packet, final Set<Integer> changedKeys) {
        if (changedKeys.isEmpty()) {
            return;
        }
        final List<PlayerZoneUpdate> zones = new ArrayList<>();
        final Set<PlayerView> lives = new LinkedHashSet<>();
        final Set<PlayerView> manaPools = new LinkedHashSet<>();
        final Set<CardView> cards = new LinkedHashSet<>();
        for (final int deltaKey : changedKeys) {
            final int objectType = DeltaPacket.getTypeFromDeltaKey(deltaKey);
            final int objectId = DeltaPacket.getIdFromDeltaKey(deltaKey);
            final Map<TrackableProperty, Object> previous = lastAppliedProps.get(deltaKey);
            final Map<TrackableProperty, Object> props = packetProps(packet, deltaKey);
            switch (objectType) {
                case DeltaPacket.TYPE_PLAYER_VIEW -> {
                    if (props == null) {
                        break;
                    }
                    final PlayerView player = tracker.getObj(TrackableTypes.PlayerViewType, objectId);
                    if (player == null) {
                        break;
                    }
                    // updateLives drives the details panel (life + poison counters),
                    // mirroring the native Poisoned/PlayerCounters events.
                    if (propertyChanged(previous, props, TrackableProperty.Life)
                            || propertyChanged(previous, props, TrackableProperty.Counters)) {
                        lives.add(player);
                    }
                    if (propertyChanged(previous, props, TrackableProperty.Mana)) {
                        manaPools.add(player);
                    }
                    for (final TrackableProperty prop : props.keySet()) {
                        final ZoneType zone = ZONE_BY_PROPERTY.get(prop);
                        if (zone != null && propertyChanged(previous, props, prop)) {
                            zones.add(new PlayerZoneUpdate(player, zone));
                        }
                    }
                }
                case DeltaPacket.TYPE_CARD_VIEW -> {
                    final CardView card = tracker.getObj(TrackableTypes.CardViewType, objectId);
                    if (card != null) {
                        cards.add(card);
                    }
                }
                case DeltaPacket.TYPE_CSV -> {
                    // A changed identity CSV (type line, mana cost, art, P/T) repaints
                    // its parent card; the CSV object id packs cardId * 16 + state.
                    final CardView card = tracker.getObj(TrackableTypes.CardViewType, objectId / 16);
                    if (card != null) {
                        cards.add(card);
                    }
                }
                default -> {
                    // GameView and StackItemView changes drive the match chrome
                    // (turn/phase/stack/combat) via syncMatchChrome, not these channels.
                }
            }
        }
        if (!zones.isEmpty()) {
            gui.updateZones(zones);
        }
        if (!manaPools.isEmpty()) {
            gui.updateManaPool(manaPools);
        }
        if (!lives.isEmpty()) {
            gui.updateLives(lives);
        }
        if (!cards.isEmpty()) {
            gui.updateCards(cards);
        }
    }

    /** Stores the applied line's property maps as the shadow baseline for the next comparison. */
    private void recordAppliedProps(final DeltaPacket packet) {
        for (final Map<Integer, Map<TrackableProperty, Object>> objects
                : List.of(packet.getNewObjects(), packet.getObjectDeltas())) {
            for (final Map.Entry<Integer, Map<TrackableProperty, Object>> entry : objects.entrySet()) {
                lastAppliedProps.put(entry.getKey(), new HashMap<>(entry.getValue()));
            }
        }
    }

    private static Map<TrackableProperty, Object> packetProps(final DeltaPacket packet, final int deltaKey) {
        final Map<TrackableProperty, Object> props = packet.getNewObjects().get(deltaKey);
        return props != null ? props : packet.getObjectDeltas().get(deltaKey);
    }

    /**
     * Subset comparison: every property the current line carries must match the
     * baseline canonically. The baseline may legitimately carry extra keys —
     * {@code RustStateDecoder.applyNewObjectDefaults} inflates new-object maps
     * with empty zone collections the wire never re-sends — so baseline-only
     * keys must not read as a change.
     */
    private static boolean propsEqual(final Map<TrackableProperty, Object> previous,
                                      final Map<TrackableProperty, Object> current) {
        if (previous == null || current == null) {
            return previous == null && current == null;
        }
        for (final Map.Entry<TrackableProperty, Object> entry : current.entrySet()) {
            if (!previous.containsKey(entry.getKey())
                    || !canonicalProp(entry.getValue()).equals(canonicalProp(previous.get(entry.getKey())))) {
                return false;
            }
        }
        return true;
    }

    private static boolean propertyChanged(final Map<TrackableProperty, Object> previous,
                                           final Map<TrackableProperty, Object> current,
                                           final TrackableProperty prop) {
        if (previous == null) {
            return true;
        }
        if (!current.containsKey(prop)) {
            return previous.containsKey(prop);
        }
        if (!previous.containsKey(prop)) {
            return true;
        }
        return !canonicalProp(previous.get(prop)).equals(canonicalProp(current.get(prop)));
    }

    /**
     * Canonical form of a decoded wire value for change comparison. The wire
     * protocol re-decodes card type lines, mana costs, and keyword sets into
     * fresh instances without value equality, and entity refs decode to {@code
     * int[]}; those are reduced to stable signatures. Everything else (strings,
     * numbers, enums, lists, maps, multisets, cached {@link ColorSet} metadata)
     * already compares by content or instance identity.
     */
    private static Object canonicalProp(final Object value) {
        if (value instanceof CardTypeView type) {
            return "type:" + type;
        }
        if (value instanceof ManaCost cost) {
            return "cost:" + cost;
        }
        if (value instanceof KeywordCollectionView keywords) {
            final List<String> names = new ArrayList<>();
            for (final KeywordView keyword : keywords) {
                names.add(keyword.original());
            }
            Collections.sort(names);
            return "keywords:" + names;
        }
        if (value instanceof int[] refs) {
            return Arrays.toString(refs);
        }
        return value;
    }

    /**
     * Ingests the once-only {@code logEntries} wire channel (each entry formatted
     * {@code "<TYPE>|<sourceCardId or -1>|<message>"}) into the game view's log so
     * the desktop VLog panel fills and updates live. Unknown entry types and
     * malformed lines are skipped rather than failing the match.
     */
    private void applyLogEntries(final JsonObject payload) {
        if (gameView == null) {
            return;
        }
        final GameLog gameLog = gameView.getGameLog();
        if (gameLog == null) {
            return;
        }
        final JsonElement entries = payload.get("logEntries");
        if (entries == null || !entries.isJsonArray()) {
            return;
        }
        for (final JsonElement entry : entries.getAsJsonArray()) {
            if (!entry.isJsonPrimitive()) {
                continue;
            }
            // Split on the first two '|' only — the message itself may contain '|'.
            final String[] parts = entry.getAsString().split("\\|", 3);
            if (parts.length < 3) {
                continue;
            }
            final GameLogEntryType type;
            try {
                type = GameLogEntryType.valueOf(parts[0]);
            } catch (IllegalArgumentException e) {
                continue;
            }
            final int sourceCardId;
            try {
                sourceCardId = Integer.parseInt(parts[1]);
            } catch (NumberFormatException e) {
                continue;
            }
            final CardView sourceCard = sourceCardId >= 0 && tracker != null
                    ? tracker.getObj(TrackableTypes.CardViewType, sourceCardId)
                    : null;
            gameLog.add(new GameLogEntry(type, parts[2], sourceCard));
        }
    }

    /**
     * Surfaces the pending human prompt on the EDT (or clears the prompt UI when
     * the engine is not blocked on the human). Called by the launcher after the
     * match view has been opened.
     */
    public void surfacePrompt() {
        if (tracker == null) {
            return;
        }
        // A new prompt (or the absence of one) invalidates any armed pass-priority
        // "End Turn"/"Undo (n)" state from a previous prompt.
        if (controller != null) {
            controller.clearEndTurnOnCancel();
            controller.clearUndoOnCancel();
        }
        final JsonObject prompt = pendingPrompt;
        pendingPrompt = null;
        if (prompt == null) {
            if (controller != null) {
                controller.clearAttackStaging();
                controller.clearBlockStaging();
            }
            clearPromptUi();
            return;
        }
        if (prompt.get("playerId").getAsInt() != HUMAN_SEAT) {
            if (controller != null) {
                controller.clearAttackStaging();
                controller.clearBlockStaging();
            }
            clearPromptUi();
            return;
        }
        final PlayerView human = tracker.getObj(TrackableTypes.PlayerViewType, HUMAN_SEAT);
        if (human == null) {
            return;
        }
        final String kind = prompt.get("kind").getAsString();
        if (controller != null) {
            if ("ATTACK".equals(kind)) {
                // Arm the declare-attackers staging mirror; re-emitted ATTACK
                // prompts keep it (the session's staging persists across
                // re-emits) so the second button tracks the staging.
                controller.armAttackStaging();
            } else {
                controller.clearAttackStaging();
            }
            if ("BLOCK".equals(kind)) {
                // Arm the declare-blockers staging route so blocker clicks
                // never clear the prompt UI for a frame; the "Call Back"
                // button tracks the server's CombatView, not a client mirror.
                controller.armBlockStaging();
            } else {
                controller.clearBlockStaging();
            }
            if ("PAY_MANA".equals(kind)) {
                // Arm PayMana mode so source taps and floating-mana clicks
                // skip the prompt-clearing hook: the server re-emits the
                // PAY_MANA prompt via a snapshot after every tap, and wiping
                // the prompt UI in between would flicker it away.
                controller.armPayMana();
            } else {
                controller.clearPayMana();
            }
        }
        final String messageText = promptMessage(prompt);
        final int minCount = promptInt(prompt, "minCount", 0);
        final int maxCount = promptInt(prompt, "maxCount", 0);
        final boolean optional = promptBool(prompt, "optional", true);
        final Localizer localizer = Localizer.getInstance();

        switch (kind) {
            case "SELECT_CARD", "ATTACK", "BLOCK" -> {
                final List<CardView> cards = resolveCardCandidates(prompt);
                final List<TrackableObject> targets = resolvePlayerCandidates(prompt);
                updateAllowedSelections(
                        resolveIntIds(prompt, "cardCandidates"),
                        resolveIntIds(prompt, "playerCandidates"),
                        java.util.Set.of());
                // Only a real choice prompt (non-pass-priority) with hidden-zone
                // candidates warrants the modal picker; a pass-priority stop keeps
                // the tabletop even when a Flashback card sits in the Graveyard or a
                // MayPlay card in Exile — unless every candidate is hidden, in which
                // case no click can land and the modal is the only way to answer.
                final boolean passPriority = optional && minCount == 0;
                final boolean offTabletop = "SELECT_CARD".equals(kind)
                        && hasOffTabletopCandidate(cards)
                        && (!passPriority || allCandidatesOffTabletop(cards));
                if ("SELECT_CARD".equals(kind) && passPriority && !offTabletop) {
                    // Normal pass-priority (Main1/Main2/response window): native
                    // InputPassPriority marks no cards, so Swing must not paint
                    // highlight borders around every playable card. Clicking
                    // playable cards still works through the controller's
                    // allowed-selection filter set above.
                    gui.setSelection(Selection.NONE);
                } else {
                    final int effectiveMax = maxCount > 0 ? maxCount : Math.max(1, cards.size());
                    gui.setSelection(new Selection(cards, minCount, effectiveMax, targets, List.of(), cards));
                }
                gui.showPromptMessage(human, messageText);
                if (offTabletop && controller != null) {
                    // Candidates hidden in Library/Graveyard/Exile can never receive a
                    // tabletop click, so answer through a modal card picker instead of
                    // waiting for clicks that cannot land.
                    surfaceOffTabletopCardPicker(cards, minCount, maxCount, optional, messageText);
                } else if ("ATTACK".equals(kind)) {
                    // Native InputAttack.updatePrompt: "Call Back" (lblCallBack)
                    // while attackers are staged, else "Alpha Strike"
                    // (lblAlphaStrike) — both enabled with focus on OK. The
                    // controller mirrors the session's staging through its
                    // SelectCard toggles (the wire carries no staging state),
                    // and Cancel alpha strikes with nothing staged or recalls
                    // with attackers staged (InputAttack.onCancel).
                    final String secondButton = controller != null && controller.hasStagedAttackers()
                            ? localizer.getMessage("lblCallBack")
                            : localizer.getMessage("lblAlphaStrike");
                    gui.updateButtons(human, localizer.getMessage("lblOK"), secondButton, true, true, true);
                } else if ("BLOCK".equals(kind)) {
                    // Native InputBlock.showMessage keeps Cancel disabled, but
                    // the Rust server's Cancel recalls every staged blocker, so
                    // surface it as a functional "Call Back" (lblCallBack)
                    // whenever the decoded CombatView already carries committed
                    // or planned blockers; with nothing staged the button stays
                    // disabled like native. Blockers are otherwise recalled by
                    // re-clicking them.
                    if (hasStagedOrPlannedBlockers(gameView != null ? gameView.getCombat() : null)) {
                        gui.updateButtons(human, localizer.getMessage("lblOK"), localizer.getMessage("lblCallBack"), true, true, true);
                    } else {
                        gui.updateButtons(human, true, false, true);
                    }
                } else if (optional && minCount == 0) {
                    // Optional pass-priority "you may act" prompt: native
                    // InputPassPriority.showNormalPrompt shows "Undo (n)" while
                    // the engine can rewind (undoCount > 0, emitted by
                    // forge-rs) and "End Turn" otherwise; the second button
                    // dispatches UndoLastAction or the SetAutoPassUntilEndOfTurn
                    // + Ok sequence to match.
                    final int undoCount = promptInt(prompt, "undoCount", 0);
                    if (undoCount > 0) {
                        gui.updateButtons(human, localizer.getMessage("lblOK"),
                                localizer.getMessage("lblUndo") + " (" + undoCount + ")", true, true, true);
                        if (controller != null) {
                            controller.armUndoOnCancel();
                        }
                    } else {
                        gui.updateButtons(human, localizer.getMessage("lblOK"), localizer.getMessage("lblEndTurn"), true, true, true);
                        if (controller != null) {
                            controller.armEndTurnOnCancel(human);
                        }
                    }
                } else {
                    final boolean canOk = optional || minCount == 0;
                    final boolean canCancel = !optional || minCount > 0;
                    gui.updateButtons(human, canOk, canCancel, canOk);
                }
            }
            case "SELECT_PLAYER" -> {
                // An "any target" spell (e.g. Lightning Bolt) rides a SELECT_PLAYER
                // prompt that also carries the creature/planeswalker candidates, so
                // both the player targets and the card targets must be selectable.
                final List<CardView> cards = resolveCardCandidates(prompt);
                final List<TrackableObject> targets = resolvePlayerCandidates(prompt);
                updateAllowedSelections(
                        resolveIntIds(prompt, "cardCandidates"),
                        resolveIntIds(prompt, "playerCandidates"),
                        java.util.Set.of());
                final int effectiveMax = maxCount > 0 ? maxCount : 1;
                gui.setSelection(new Selection(cards, minCount, effectiveMax, targets, List.of(), cards));
                gui.showPromptMessage(human, messageText);
                gui.updateButtons(human, optional || minCount == 0, true, false);
            }
            case "SELECT_STACK_ITEM" -> {
                final List<TrackableObject> targets = resolveStackItemCandidates(prompt);
                updateAllowedSelections(
                        java.util.Set.of(),
                        java.util.Set.of(),
                        resolveIntIds(prompt, "stackItemCandidates"));
                final int effectiveMax = maxCount > 0 ? maxCount : 1;
                gui.setSelection(new Selection(List.of(), minCount, effectiveMax, targets, List.of(), List.of()));
                gui.showPromptMessage(human, messageText);
                gui.updateButtons(human, optional || minCount == 0, true, false);
            }
            case "PAY_MANA" -> {
                // Interactive mana payment (native InputPayMana): the untapped
                // mana sources the server offers as cardCandidates are the only
                // clickable cards — clicking one taps it for the first color it
                // produces (SelectCard, session/mana.rs). Floating mana pool
                // icons route through controller.useMana(byte) and the server
                // re-emits the prompt for either click. Selection.NONE keeps
                // the sources un-highlighted while the allowed-selection filter
                // still admits the candidate clicks. The Auto button (native
                // InputPayMana's lblAuto) auto-taps the remaining deficit and
                // casts; Cancel aborts the cast and reverts the payment taps
                // (server-side).
                updateAllowedSelections(
                        resolveIntIds(prompt, "cardCandidates"),
                        java.util.Set.of(),
                        java.util.Set.of());
                gui.setSelection(Selection.NONE);
                gui.showPromptMessage(human, messageText);
                gui.updateButtons(human, localizer.getMessage("lblAuto"), localizer.getMessage("lblCancel"), true, true, true);
            }
            case "MULLIGAN" -> {
                updateAllowedSelections(java.util.Set.of(), java.util.Set.of(), java.util.Set.of());
                gui.setSelection(Selection.NONE);
                gui.showPromptMessage(human, messageText);
                // Native InputConfirmMulligan: lblKeep / lblMulligan, both
                // enabled with focus on OK.
                gui.updateButtons(human, localizer.getMessage("lblKeep"), localizer.getMessage("lblMulligan"), true, true, true);
            }
            case "CONFIRM" -> {
                updateAllowedSelections(java.util.Set.of(), java.util.Set.of(), java.util.Set.of());
                gui.setSelection(Selection.NONE);
                gui.showPromptMessage(human, messageText);
                final List<String> confirmLabels = resolveStringCandidates(prompt);
                if (confirmLabels.size() >= 2) {
                    // Engine-driven optional trigger (May): native InputConfirm
                    // renders its lblYes/lblNo option pool; the engine's fixed
                    // English candidates map through the Localizer so other
                    // locales render natively. Yes = Ok resolves, No = Cancel skips.
                    gui.updateButtons(human, localizeConfirmCandidate(confirmLabels.get(0)), localizeConfirmCandidate(confirmLabels.get(1)), true, true, true);
                } else {
                    // Pass-priority Confirm stop: no candidate pool, so the second
                    // button shows "Undo (n)" while the engine can rewind
                    // (undoCount > 0) and "End Turn" otherwise, mirroring native
                    // InputPassPriority's lblOK/lblUndo/lblEndTurn.
                    final int undoCount = promptInt(prompt, "undoCount", 0);
                    if (undoCount > 0) {
                        gui.updateButtons(human, localizer.getMessage("lblOK"),
                                localizer.getMessage("lblUndo") + " (" + undoCount + ")", true, true, true);
                        if (controller != null) {
                            controller.armUndoOnCancel();
                        }
                    } else {
                        gui.updateButtons(human, localizer.getMessage("lblOK"), localizer.getMessage("lblEndTurn"), true, true, true);
                        if (controller != null) {
                            controller.armEndTurnOnCancel(human);
                        }
                    }
                }
            }
            case "SELECT_ABILITY", "CHOOSE_MODE", "CHOOSE_COLOR", "CHOOSE_OPTION", "CHOOSE_NUMBER", "ORDER" -> {
                updateAllowedSelections(java.util.Set.of(), java.util.Set.of(), java.util.Set.of());
                gui.setSelection(Selection.NONE);
                gui.showPromptMessage(human, messageText);
                gui.updateButtons(human, optional || minCount == 0, true, false);
                surfaceChoiceDialog(kind, prompt, messageText, minCount, maxCount, optional);
            }
            default -> {
                updateAllowedSelections(java.util.Set.of(), java.util.Set.of(), java.util.Set.of());
                gui.setSelection(Selection.NONE);
                gui.showPromptMessage(human, messageText);
                gui.updateButtons(human, true, true, true);
            }
        }
    }

    /**
     * Maps the engine's fixed English Yes/No candidate pool onto the
     * Localizer's lblYes/lblNo (native {@code InputConfirm.defaultOptions});
     * custom candidates render as-is.
     */
    private static String localizeConfirmCandidate(final String candidate) {
        final Localizer localizer = Localizer.getInstance();
        if ("Yes".equals(candidate)) {
            return localizer.getMessage("lblYes");
        }
        if ("No".equals(candidate)) {
            return localizer.getMessage("lblNo");
        }
        return candidate;
    }

    private void updateAllowedSelections(final java.util.Set<Integer> cards,
                                         final java.util.Set<Integer> players,
                                         final java.util.Set<Integer> stackItems) {
        if (controller != null) {
            controller.setAllowedSelections(cards, players, stackItems);
        }
    }

    private static java.util.Set<Integer> resolveIntIds(final JsonObject prompt, final String key) {
        final java.util.Set<Integer> out = new java.util.HashSet<>();
        final JsonElement ids = prompt.get(key);
        if (ids != null && ids.isJsonArray()) {
            for (final JsonElement id : ids.getAsJsonArray()) {
                if (!id.isJsonNull()) {
                    out.add(id.getAsInt());
                }
            }
        }
        return out;
    }

    private void surfaceChoiceDialog(final String kind, final JsonObject prompt, final String messageText,
                                     final int minCount, final int maxCount, final boolean optional) {
        if (controller == null) {
            return;
        }
        final List<String> stringCandidates = resolveStringCandidates(prompt);
        final List<Integer> abilityIds = new ArrayList<>();
        final List<String> labels = new ArrayList<>();
        if ("CHOOSE_MODE".equals(kind) || "CHOOSE_COLOR".equals(kind)
                || "CHOOSE_OPTION".equals(kind) || "ORDER".equals(kind)) {
            // 1-based index into the string pool answers all of these families.
            for (int i = 0; i < stringCandidates.size(); i++) {
                abilityIds.add(i + 1);
                labels.add(stringCandidates.get(i));
            }
        } else if ("CHOOSE_NUMBER".equals(kind)) {
            final JsonElement numbers = prompt.get("numberCandidates");
            if (numbers != null && numbers.isJsonArray()) {
                for (final JsonElement number : numbers.getAsJsonArray()) {
                    if (number.isJsonNull()) {
                        continue;
                    }
                    abilityIds.add(abilityIds.size() + 1);
                    labels.add(String.valueOf(number.getAsInt()));
                }
            }
        } else {
            final JsonElement ids = prompt.get("abilityCandidates");
            if (ids != null && ids.isJsonArray()) {
                int i = 0;
                for (final JsonElement idEl : ids.getAsJsonArray()) {
                    final int id = idEl.getAsInt();
                    abilityIds.add(id);
                    labels.add(i < stringCandidates.size() ? stringCandidates.get(i) : "Ability " + id);
                    i++;
                }
            }
        }
        if (labels.isEmpty()) {
            return;
        }
        final int effectiveMin = optional ? 0 : Math.max(1, minCount);
        final int effectiveMax = maxCount > 0 ? Math.min(maxCount, labels.size()) : 1;
        final String title = messageText.isEmpty() ? "Choose an option" : messageText;
        final List<String> picked = gui.getChoices(title, effectiveMin, effectiveMax, labels);
        if (picked != null && !picked.isEmpty()) {
            final int chosenIndex = labels.indexOf(picked.get(0));
            if (chosenIndex >= 0 && chosenIndex < abilityIds.size()) {
                controller.selectAbilityId(abilityIds.get(chosenIndex));
                return;
            }
        }
        if (optional || "ORDER".equals(kind)) {
            // Ok keeps the default (empty/collected) answer; ORDER never cancels.
            controller.selectButtonOk();
        } else {
            controller.selectButtonCancel();
        }
    }

    private static boolean hasOffTabletopCandidate(final List<CardView> cards) {
        for (final CardView card : cards) {
            final ZoneType zone = card.getZone();
            if (zone == null || !TABLETOP_ZONES.contains(zone)) {
                return true;
            }
        }
        return false;
    }

    private static boolean allCandidatesOffTabletop(final List<CardView> cards) {
        if (cards.isEmpty()) {
            return false;
        }
        for (final CardView card : cards) {
            final ZoneType zone = card.getZone();
            if (zone == null || TABLETOP_ZONES.contains(zone)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Answers a {@code SELECT_CARD} prompt whose candidates live outside the
     * clickable tabletop zones (Library/Graveyard/Exile, e.g. a Terramorphic
     * Expanse fetch or a Scry/Surveil look) through a modal card picker, since
     * hidden deck cards can never receive a tabletop click.
     */
    private void surfaceOffTabletopCardPicker(final List<CardView> cards, final int minCount,
                                              final int maxCount, final boolean optional,
                                              final String messageText) {
        final int effectiveMin = optional ? 0 : Math.max(1, minCount);
        final int effectiveMax = maxCount > 0 ? Math.min(maxCount, cards.size()) : cards.size();
        final String title = messageText.isEmpty() ? "Choose a card" : messageText;
        final List<CardView> picked = gui.getChoices(title, effectiveMin, effectiveMax, cards);
        if (picked != null && !picked.isEmpty()) {
            controller.selectCard(picked.get(0), picked.subList(1, picked.size()), null);
        } else if (optional) {
            controller.selectButtonOk();
        } else {
            controller.selectButtonCancel();
        }
    }

    private List<CardView> resolveCardCandidates(final JsonObject prompt) {
        final List<CardView> candidates = new ArrayList<>();
        final JsonElement ids = prompt.get("cardCandidates");
        if (ids != null && ids.isJsonArray()) {
            for (final JsonElement id : ids.getAsJsonArray()) {
                final CardView card = tracker.getObj(TrackableTypes.CardViewType, id.getAsInt());
                if (card != null) {
                    candidates.add(card);
                }
            }
        }
        return candidates;
    }

    private List<TrackableObject> resolvePlayerCandidates(final JsonObject prompt) {
        final List<TrackableObject> targets = new ArrayList<>();
        final JsonElement ids = prompt.get("playerCandidates");
        if (ids != null && ids.isJsonArray()) {
            for (final JsonElement id : ids.getAsJsonArray()) {
                final PlayerView player = tracker.getObj(TrackableTypes.PlayerViewType, id.getAsInt());
                if (player != null) {
                    targets.add(player);
                }
            }
        }
        return targets;
    }

    private List<TrackableObject> resolveStackItemCandidates(final JsonObject prompt) {
        final List<TrackableObject> targets = new ArrayList<>();
        final JsonElement ids = prompt.get("stackItemCandidates");
        if (ids != null && ids.isJsonArray()) {
            for (final JsonElement id : ids.getAsJsonArray()) {
                final StackItemView item = tracker.getObj(TrackableTypes.StackItemViewType, id.getAsInt());
                if (item != null) {
                    targets.add(item);
                }
            }
        }
        return targets;
    }

    private static List<String> resolveStringCandidates(final JsonObject prompt) {
        final List<String> out = new ArrayList<>();
        final JsonElement strings = prompt.get("stringCandidates");
        if (strings != null && strings.isJsonArray()) {
            for (final JsonElement s : strings.getAsJsonArray()) {
                if (!s.isJsonNull()) {
                    out.add(s.getAsString());
                }
            }
        }
        return out;
    }

    private static String promptMessage(final JsonObject prompt) {
        final JsonElement message = prompt.get("message");
        return message != null && !message.isJsonNull() ? message.getAsString() : "";
    }

    private static int promptInt(final JsonObject prompt, final String key, final int fallback) {
        final JsonElement el = prompt.get(key);
        return el != null && !el.isJsonNull() ? el.getAsInt() : fallback;
    }

    private static boolean promptBool(final JsonObject prompt, final String key, final boolean fallback) {
        final JsonElement el = prompt.get(key);
        return el != null && !el.isJsonNull() ? el.getAsBoolean() : fallback;
    }

    /** Clears any visible prompt and disables the OK/Cancel buttons. */
    public void clearPromptUi() {
        updateAllowedSelections(java.util.Set.of(), java.util.Set.of(), java.util.Set.of());
        if (controller != null) {
            controller.clearEndTurnOnCancel();
            controller.clearUndoOnCancel();
            controller.clearPayMana();
        }
        if (tracker == null) {
            return;
        }
        final PlayerView human = tracker.getObj(TrackableTypes.PlayerViewType, HUMAN_SEAT);
        if (human == null) {
            return;
        }
        gui.setSelection(Selection.NONE);
        gui.showPromptMessage(human, "");
        gui.updateButtons(human, false, false, false);
    }

    private static JsonObject extractPrompt(final JsonObject payload) {
        final JsonElement el = payload.get("prompt");
        return (el == null || el.isJsonNull()) ? null : el.getAsJsonObject();
    }

    /**
     * Enriches decoded protocol objects before they reach the tracker:
     * <ul>
     *   <li>Replaces the generic {@code "card"} image key with the real Forge art key,
     *       fills missing/empty {@code OracleName} (so {@code PlayArea} does not stack
     *       unrelated permanents together under {@code ""}), and backfills card
     *       {@code Type}/{@code ManaCost}/{@code Colors}/{@code OracleText} from
     *       {@link StaticData} so battlefield rows, hand sorting, and Card Detail work.</li>
     *   <li>Mirrors {@code Name} from a card's {@code Original} state onto its parent
     *       {@code CardView} so {@code CardView.getName()} is populated.</li>
     *   <li>Mirrors a player's initial {@code Command} zone into {@code Commander} when
     *       unset so player avatars display the commander's artwork.</li>
     * </ul>
     *
     * <p>Tokens ({@code Token=true} on the {@code CardView} or its CSV, CR 110.5)
     * keep their own art, mana cost, and oracle text: the paper-card DB is never
     * consulted for them, so a token whose name collides with a real card cannot
     * inherit that card's identity.</p>
     */
    private void applyRealCardIdentity(final DeltaPacket packet) {
        final Map<Integer, Map<TrackableProperty, Object>> newObjs = packet.getNewObjects();
        final Map<Integer, Map<TrackableProperty, Object>> deltaObjs = packet.getObjectDeltas();
        for (Map<Integer, Map<TrackableProperty, Object>> objects : List.of(newObjs, deltaObjs)) {
            for (Map.Entry<Integer, Map<TrackableProperty, Object>> entry : objects.entrySet()) {
                final int deltaKey = entry.getKey();
                final int objectType = DeltaPacket.getTypeFromDeltaKey(deltaKey);
                final Map<TrackableProperty, Object> props = entry.getValue();

                if (objectType == DeltaPacket.TYPE_PLAYER_VIEW) {
                    mirrorInitialCommander(DeltaPacket.getIdFromDeltaKey(deltaKey), props);
                    continue;
                }
                if (objectType != DeltaPacket.TYPE_CSV && objectType != DeltaPacket.TYPE_CARD_VIEW) {
                    continue;
                }

                final Object name = props.get(TrackableProperty.Name);
                if (!(name instanceof String cardName) || cardName.isEmpty()) {
                    continue;
                }

                Map<TrackableProperty, Object> parentCardProps = null;
                if (objectType == DeltaPacket.TYPE_CSV) {
                    final int cardId = DeltaPacket.getIdFromDeltaKey(deltaKey) / 16;
                    final int cardKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, cardId);
                    parentCardProps = newObjs.get(cardKey);
                    if (parentCardProps == null) {
                        parentCardProps = deltaObjs.get(cardKey);
                    }
                    if (parentCardProps != null) {
                        parentCardProps.putIfAbsent(TrackableProperty.Name, cardName);
                    }
                }

                final String realName = RIG_TO_REAL_CARD.getOrDefault(cardName, cardName);
                final Object oracle = props.get(TrackableProperty.OracleName);
                if (!(oracle instanceof String s) || s.isEmpty()) {
                    props.put(TrackableProperty.OracleName, realName);
                }

                // Token guard (CR 110.5): tokens keep their own art, mana cost,
                // and oracle text — the paper-card DB is never consulted for a
                // token, even when its name collides with a real card. The flag
                // rides on the parent CardView (forge-rs view_props.rs) or,
                // defensively, on the CSV object itself.
                if (isToken(props) || (parentCardProps != null && isToken(parentCardProps))) {
                    continue;
                }

                final CardMeta meta = realCardMeta(realName);
                if (meta != null) {
                    if (meta.imageKey() != null) {
                        props.put(TrackableProperty.ImageKey, meta.imageKey());
                    }
                    if (meta.type() != null) {
                        props.putIfAbsent(TrackableProperty.Type, meta.type());
                    }
                    if (meta.manaCost() != null) {
                        props.putIfAbsent(TrackableProperty.ManaCost, meta.manaCost());
                        props.putIfAbsent(TrackableProperty.OriginalManaCost, meta.manaCost());
                    }
                    if (meta.colors() != null) {
                        props.putIfAbsent(TrackableProperty.Colors, meta.colors());
                        props.putIfAbsent(TrackableProperty.OriginalColors, meta.colors());
                    }
                    if (meta.oracleText() != null && !meta.oracleText().isEmpty()) {
                        props.putIfAbsent(TrackableProperty.OracleText, meta.oracleText());
                    }
                }
            }
        }
    }

    /** True when the decoded props carry the wire {@code Token=true} flag (CR 110.5). */
    private static boolean isToken(final Map<TrackableProperty, Object> props) {
        return Boolean.TRUE.equals(props.get(TrackableProperty.Token));
    }

    private void mirrorInitialCommander(final int playerId, final Map<TrackableProperty, Object> props) {
        if (props.containsKey(TrackableProperty.Commander)) {
            return;
        }
        final Object command = props.get(TrackableProperty.Command);
        if (!(command instanceof List<?> ids) || ids.isEmpty()) {
            return;
        }
        final PlayerView existing = tracker != null ? tracker.getObj(TrackableTypes.PlayerViewType, playerId) : null;
        if (existing == null || existing.getCommanders() == null || existing.getCommanders().isEmpty()) {
            props.put(TrackableProperty.Commander, ids);
        }
    }

    /** Resolves a real Forge card's art key and rules metadata once, caching the result. */
    private static CardMeta realCardMeta(final String realName) {
        final CardMeta cached = REAL_CARD_META_CACHE.get(realName);
        if (cached != null) {
            return cached;
        }
        try {
            final PaperCard pc = selectPaperFirstPrinting(realName);
            if (pc == null) {
                return null;
            }
            final String rawImageKey = pc.getImageKey(false);
            final String imageKey = (rawImageKey == null || rawImageKey.isEmpty()) ? null : rawImageKey;
            final CardRules rules = pc.getRules();
            final ICardFace main = rules != null ? rules.getMainPart() : null;
            final CardMeta meta = new CardMeta(
                    imageKey,
                    main != null ? main.getType() : null,
                    main != null ? main.getManaCost() : null,
                    main != null ? main.getColor() : null,
                    main != null ? main.getOracleText() : null
            );
            REAL_CARD_META_CACHE.put(realName, meta);
            return meta;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Picks the printing {@link #realCardMeta} should derive art/rules metadata
     * from (SU5). The plain {@code getOrLoadCard(name, null, 0, false)} lookup
     * defers to the global art preference ("Latest Art All Editions"), which
     * resolves cards reprinted in {@code Arena Anthology 3} to the Arena
     * printing — Arena art and the Arena card frame must never leak into the
     * bridge unless the card truly has no paper printing.
     *
     * <p>Ranking: non-{@code ONLINE} printings only, best type rank first
     * ({@link #PREFERRED_PAPER_TYPES}, then anything else paper, then
     * {@link #AVOIDED_PAPER_TYPES}), newest release date breaking ties. An
     * {@code ONLINE} printing is returned only when zero paper printings exist.
     */
    static PaperCard selectPaperFirstPrinting(final String realName) {
        final StaticData staticData = StaticData.instance();
        if (staticData == null) {
            return null;
        }
        staticData.attemptToLoadCard(realName);
        PaperCard best = null;
        int bestRank = Integer.MAX_VALUE;
        Date bestDate = null;
        PaperCard onlineFallback = null;
        Date onlineFallbackDate = null;
        for (final PaperCard printing : staticData.getCommonCards().getAllCards(realName)) {
            final CardEdition edition = staticData.getCardEdition(printing.getEdition());
            if (edition == null || edition == CardEdition.UNKNOWN) {
                continue;
            }
            final Date date = edition.getDate();
            if (edition.getType() == CardEdition.Type.ONLINE) {
                if (onlineFallback == null || isNewerPrinting(date, onlineFallbackDate)) {
                    onlineFallback = printing;
                    onlineFallbackDate = date;
                }
                continue;
            }
            final int rank = PREFERRED_PAPER_TYPES.contains(edition.getType()) ? 0
                    : AVOIDED_PAPER_TYPES.contains(edition.getType()) ? 2 : 1;
            if (best == null || rank < bestRank || (rank == bestRank && isNewerPrinting(date, bestDate))) {
                best = printing;
                bestRank = rank;
                bestDate = date;
            }
        }
        return best != null ? best : onlineFallback;
    }

    /** True when {@code date} is strictly newer than {@code bestDate} (null dates lose). */
    private static boolean isNewerPrinting(final Date date, final Date bestDate) {
        if (date == null) {
            return false;
        }
        return bestDate == null || date.after(bestDate);
    }

    @Override
    public void close() throws IOException {
        client.close();
    }
}
