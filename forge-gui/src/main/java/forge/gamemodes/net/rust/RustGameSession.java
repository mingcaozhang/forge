package forge.gamemodes.net.rust;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.player.PlayerView;
import forge.gamemodes.match.Selection;
import forge.gamemodes.net.DeltaPacket;
import forge.gui.interfaces.IGuiGame;
import forge.trackable.Tracker;
import forge.trackable.TrackableTypes;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

public final class RustGameSession implements AutoCloseable {

    private static final int HUMAN_SEAT = 0;

    private final RustClient client;
    private final IGuiGame gui;

    private Tracker tracker;
    private GameView gameView;
    private long lastSequence = -1;
    private String outcome;
    private String error;
    private JsonObject pendingPrompt;

    public RustGameSession(final RustClient client, final IGuiGame gui) {
        this.client = client;
        this.gui = gui;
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
        if ("SELECT_CARD".equals(kind)) {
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
            gui.setSelection(new Selection(candidates, 0, 1, List.of(), List.of(), candidates));
        } else {
            gui.setSelection(Selection.NONE);
        }
        final JsonElement message = prompt.get("message");
        gui.showPromptMessage(human, message != null && !message.isJsonNull() ? message.getAsString() : "");
        gui.updateButtons(human, true, true, true);
    }

    /** Clears any visible prompt and disables the OK/Cancel buttons. */
    public void clearPromptUi() {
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

    @Override
    public void close() throws IOException {
        client.close();
    }
}
