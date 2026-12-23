package forge.gamemodes.net.rust;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import forge.StaticData;
import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.player.PlayerView;
import forge.game.spellability.StackItemView;
import forge.gamemodes.match.Selection;
import forge.gamemodes.net.DeltaPacket;
import forge.gui.interfaces.IGuiGame;
import forge.item.PaperCard;
import forge.trackable.TrackableObject;
import forge.trackable.Tracker;
import forge.trackable.TrackableProperty;
import forge.trackable.TrackableTypes;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class RustGameSession implements AutoCloseable {

    private static final int HUMAN_SEAT = 0;

    /**
     * Golden-rig names that have no real Forge card of the same name and must be
     * remapped before an image lookup. Real mode sends real card names directly,
     * so anything not listed here is resolved as-is.
     */
    private static final Map<String, String> RIG_TO_REAL_CARD = Map.of(
            "Baseline Bear", "Grizzly Bears"
    );
    private static final Map<String, String> REAL_IMAGE_KEY_CACHE = new ConcurrentHashMap<>();

    private final RustClient client;
    private final IGuiGame gui;
    private final RustGameController controller;

    private Tracker tracker;
    private GameView gameView;
    private long lastSequence = -1;
    private String outcome;
    private String error;
    private JsonObject pendingPrompt;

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
        RustJsonLines.RustLine firstLine = client.readLine();
        if (!"hello".equals(firstLine.type())) {
            throw RustProtocolException.invalidLine(firstLine.type());
        }
        client.sendHello();
        client.sendStart(
                seed,
                List.of(humanDeck, aiDeck),
                List.of(
                        new RustJsonLines.PlayerSpec(humanName, "human"),
                        new RustJsonLines.PlayerSpec(aiName, "ai")
                )
        );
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
            gui.setGameView(gameView);
        }
        DeltaPacket packet = RustStateDecoder.decodeSnapshot(payload);
        applyRealCardIdentity(packet);
        gui.applyDelta(packet);
        lastSequence = packet.getSequenceNumber();
        pendingPrompt = extractPrompt(payload);
        // Snapshots replace the full board each turn, so re-drive setGameView to
        // run refreshAllViews() (hand + battlefield card panels).
        gui.setGameView(gameView);
    }

    private void applyDelta(final JsonObject payload) {
        if (gameView == null) {
            throw RustProtocolException.invalidLine(payload.toString());
        }
        DeltaPacket packet = RustStateDecoder.decodeDelta(payload);
        applyRealCardIdentity(packet);
        gui.applyDelta(packet);
        lastSequence = packet.getSequenceNumber();
        pendingPrompt = null;
        // Re-driving setGameView (same view instance) makes the match screen run
        // refreshAllViews(), which reconciles the hand and battlefield card panels
        // with the updated trackable collections. The observer-driven zone count
        // labels update on their own, but the CardPanel areas only refresh here.
        gui.setGameView(gameView);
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
        final JsonObject prompt = pendingPrompt;
        pendingPrompt = null;
        if (prompt == null) {
            clearPromptUi();
            return;
        }
        if (prompt.get("playerId").getAsInt() != HUMAN_SEAT) {
            clearPromptUi();
            return;
        }
        final PlayerView human = tracker.getObj(TrackableTypes.PlayerViewType, HUMAN_SEAT);
        if (human == null) {
            return;
        }
        final String kind = prompt.get("kind").getAsString();
        final String messageText = promptMessage(prompt);
        final int minCount = promptInt(prompt, "minCount", 0);
        final int maxCount = promptInt(prompt, "maxCount", 0);
        final boolean optional = promptBool(prompt, "optional", true);

        switch (kind) {
            case "SELECT_CARD", "ATTACK", "BLOCK" -> {
                final List<CardView> cards = resolveCardCandidates(prompt);
                final List<TrackableObject> targets = resolvePlayerCandidates(prompt);
                updateAllowedSelections(
                        resolveIntIds(prompt, "cardCandidates"),
                        resolveIntIds(prompt, "playerCandidates"),
                        java.util.Set.of());
                final int effectiveMax = maxCount > 0 ? maxCount : Math.max(1, cards.size());
                gui.setSelection(new Selection(cards, minCount, effectiveMax, targets, List.of(), cards));
                gui.showPromptMessage(human, messageText);
                gui.updateButtons(human, true, true, true);
            }
            case "SELECT_PLAYER" -> {
                final List<TrackableObject> targets = resolvePlayerCandidates(prompt);
                updateAllowedSelections(
                        java.util.Set.of(),
                        resolveIntIds(prompt, "playerCandidates"),
                        java.util.Set.of());
                final int effectiveMax = maxCount > 0 ? maxCount : 1;
                gui.setSelection(new Selection(List.of(), minCount, effectiveMax, targets, List.of(), List.of()));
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
            case "MULLIGAN" -> {
                updateAllowedSelections(java.util.Set.of(), java.util.Set.of(), java.util.Set.of());
                gui.setSelection(Selection.NONE);
                gui.showPromptMessage(human, messageText);
                gui.updateButtons(human, "Keep", "Mulligan", true, true, true);
            }
            case "CONFIRM" -> {
                updateAllowedSelections(java.util.Set.of(), java.util.Set.of(), java.util.Set.of());
                gui.setSelection(Selection.NONE);
                gui.showPromptMessage(human, messageText);
                gui.updateButtons(human, true, optional, true);
            }
            case "SELECT_ABILITY", "CHOOSE_MODE" -> {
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
        if ("CHOOSE_MODE".equals(kind)) {
            for (int i = 0; i < stringCandidates.size(); i++) {
                abilityIds.add(i + 1);
                labels.add(stringCandidates.get(i));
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
        if (optional && "CHOOSE_MODE".equals(kind)) {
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
     * Replaces the generic {@code "card"} image key with the real Forge image key
     * before the delta reaches the tracker, so card panels render actual art.
     * Real mode sends real card names, which resolve directly; the golden rig's
     * synthetic names are remapped via {@link #RIG_TO_REAL_CARD} first. Only acts
     * on the {@code Original} card-state objects that carry a
     * {@link TrackableProperty#Name}.
     */
    private void applyRealCardIdentity(final DeltaPacket packet) {
        for (Map<Integer, Map<TrackableProperty, Object>> objects :
                List.of(packet.getNewObjects(), packet.getObjectDeltas())) {
            for (Map<TrackableProperty, Object> props : objects.values()) {
                final Object name = props.get(TrackableProperty.Name);
                if (!(name instanceof String cardName)) {
                    continue;
                }
                final String realName = RIG_TO_REAL_CARD.getOrDefault(cardName, cardName);
                final String imageKey = realImageKey(realName);
                if (imageKey != null) {
                    props.put(TrackableProperty.ImageKey, imageKey);
                }
            }
        }
    }

    /** Resolves a real Forge card's image key once, caching the result. */
    private static String realImageKey(final String realName) {
        final String cached = REAL_IMAGE_KEY_CACHE.get(realName);
        if (cached != null) {
            return cached;
        }
        try {
            final PaperCard pc = StaticData.instance().getOrLoadCard(realName, null, 0, false);
            if (pc == null) {
                return null;
            }
            final String imageKey = pc.getImageKey(false);
            if (imageKey == null || imageKey.isEmpty()) {
                return null;
            }
            REAL_IMAGE_KEY_CACHE.put(realName, imageKey);
            return imageKey;
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public void close() throws IOException {
        client.close();
    }
}
