package forge.gamemodes.net.rust;

import com.google.gson.JsonObject;
import forge.game.GameView;
import forge.gamemodes.net.DeltaPacket;
import forge.gui.interfaces.IGuiGame;
import forge.trackable.Tracker;

import java.io.IOException;
import java.util.List;

public final class RustGameSession implements AutoCloseable {

    private final RustClient client;
    private final IGuiGame gui;

    private Tracker tracker;
    private GameView gameView;
    private long lastSequence = -1;
    private String outcome;
    private String error;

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
    }

    private void applyDelta(final JsonObject payload) {
        if (gameView == null) {
            throw RustProtocolException.invalidLine(payload.toString());
        }
        DeltaPacket packet = RustStateDecoder.decodeDelta(payload);
        gui.applyDelta(packet);
        lastSequence = packet.getSequenceNumber();
    }

    @Override
    public void close() throws IOException {
        client.close();
    }
}
