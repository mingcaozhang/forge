package forge.baseline.state;

import forge.game.GameView;

import java.io.Serializable;

/**
 * Full-state baseline envelope: the complete Trackable view graph rooted at a
 * {@link GameView}, plus the pending prompt (if any) the engine is blocked on.
 * Carries a format {@link #getVersion() version} and the
 * {@link #getSequenceNumber() sequence number} of the last applied delta, so a
 * receiver can reconcile against its own view.
 *
 * <p>This class is UI-agnostic: it only references the Swing-free game view model.
 */
public final class BaselineSnapshot implements Serializable {
    private static final long serialVersionUID = 1L;

    private final int version;
    private final long sequenceNumber;
    private final GameView gameView;
    private final BaselinePrompt prompt;
    private final String frozenCanonical;
    private final String frozenHash;

    public BaselineSnapshot(long sequenceNumber, GameView gameView) {
        this(BaselineFormat.VERSION, sequenceNumber, gameView, null, null, null);
    }

    public BaselineSnapshot(long sequenceNumber, GameView gameView, BaselinePrompt prompt) {
        this(BaselineFormat.VERSION, sequenceNumber, gameView, prompt, null, null);
    }

    BaselineSnapshot(int version, long sequenceNumber, GameView gameView, BaselinePrompt prompt) {
        this(version, sequenceNumber, gameView, prompt, null, null);
    }

    private BaselineSnapshot(int version, long sequenceNumber, GameView gameView, BaselinePrompt prompt,
                             String frozenCanonical, String frozenHash) {
        this.version = version;
        this.sequenceNumber = sequenceNumber;
        this.gameView = gameView;
        this.prompt = prompt;
        this.frozenCanonical = frozenCanonical;
        this.frozenHash = frozenHash;
    }

    /**
     * A prompt snapshot whose state fingerprint is captured on the emitting
     * thread, so a consumer can read it after the game has moved on.
     */
    public static BaselineSnapshot withFrozenState(long sequenceNumber, GameView gameView,
                                                   BaselinePrompt prompt, String canonical, String hash) {
        return new BaselineSnapshot(BaselineFormat.VERSION, sequenceNumber, gameView, prompt, canonical, hash);
    }

    /** The canonical state string captured at emission, or null when not frozen. */
    public String getFrozenCanonical() {
        return frozenCanonical;
    }

    /** The SHA-256 state hash captured at emission, or null when not frozen. */
    public String getFrozenHash() {
        return frozenHash;
    }

    public int getVersion() {
        return version;
    }

    public long getSequenceNumber() {
        return sequenceNumber;
    }

    public GameView getGameView() {
        return gameView;
    }

    /** The prompt the engine is blocked on, or null when the engine is not waiting for input. */
    public BaselinePrompt getPrompt() {
        return prompt;
    }

    public boolean hasPrompt() {
        return prompt != null;
    }

    @Override
    public String toString() {
        return "BaselineSnapshot[v" + version + ", seq=" + sequenceNumber
                + ", " + gameView + (prompt != null ? ", " + prompt : "") + "]";
    }
}
