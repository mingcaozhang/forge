package forge.gamemodes.net.rust;

import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.player.PlayerView;
import forge.gui.FThreads;
import forge.gui.interfaces.IGuiGame;
import forge.trackable.TrackableCollection;
import forge.trackable.TrackableProperty;
import forge.trackable.TrackableTypes;
import forge.trackable.Tracker;
import forge.util.collect.FCollectionView;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

/**
 * Drives the untouched desktop {@code CMatchUI} from a Rust server match.
 *
 * <p>A daemon pump thread reads the blocking JSONL stream off the EDT and
 * dispatches each line's application to the EDT via {@link FThreads}. After the
 * first snapshot the human {@link PlayerView} is registered against the
 * {@link RustGameController} and the view is opened. On outcome/error the match
 * screen is closed and the lobby is notified.
 */
public final class RustGameLauncher implements AutoCloseable {

    private static final int HUMAN_SEAT = 0;
    private static final int AI_SEAT = 1;

    private final IGuiGame gui;
    private final RustClient client;
    private final RustGameSession session;
    private final RustGameController controller;
    private final Runnable onMatchOver;

    private volatile boolean stopped;
    private volatile boolean viewOpened;
    private Thread pumpThread;

    RustGameLauncher(final IGuiGame gui, final RustClient client, final Runnable onMatchOver) {
        this.gui = gui;
        this.client = client;
        this.controller = new RustGameController(client);
        this.session = new RustGameSession(client, gui, controller);
        this.onMatchOver = onMatchOver;
    }

    /** Connects to the Rust server and returns a launcher ready to {@link #start}. */
    public static RustGameLauncher connect(final IGuiGame gui, final String host, final int port,
                                           final Runnable onMatchOver) throws IOException {
        return new RustGameLauncher(gui, new RustClient(new InetSocketAddress(host, port)), onMatchOver);
    }

    /** Non-blocking: spawns a daemon pump thread that runs the whole match. */
    public void start(final long seed, final String humanDeckSpec, final String aiDeckSpec,
                      final String humanName, final String aiName) {
        pumpThread = new Thread(() -> run(seed, humanDeckSpec, aiDeckSpec, humanName, aiName), "rust-match-pump");
        pumpThread.setDaemon(true);
        pumpThread.start();
    }

    /** Synchronous pump: handshake, read/apply lines, open the view, finish. For tests and the pump thread. */
    void run(final long seed, final String humanDeckSpec, final String aiDeckSpec,
             final String humanName, final String aiName) {
        try {
            session.startMatch(seed, humanDeckSpec, aiDeckSpec, humanName, aiName);
            while (!stopped) {
                final RustJsonLines.RustLine line = session.readLine();
                FThreads.invokeInEdtNowOrLater(() -> applyLine(line, humanName));
                if ("outcome".equals(line.type()) || "error".equals(line.type())) {
                    break;
                }
            }
            finish();
        } catch (final RustProtocolException e) {
            FThreads.invokeInEdtNowOrLater(() -> fail(e.getMessage()));
        }
    }

    private void applyLine(final RustJsonLines.RustLine line, final String humanName) {
        session.applyLine(line);
        if (session.getGameView() != null) {
            openViewIfNeeded(humanName);
            session.syncMatchChrome();
            if ("snapshot".equals(line.type())) {
                session.surfacePrompt();
            }
        }
    }

    private void openViewIfNeeded(final String humanName) {
        if (viewOpened) {
            return;
        }
        viewOpened = true;
        final GameView gameView = session.getGameView();
        final Tracker tracker = session.getTracker();
        final PlayerView human = ensurePlayer(tracker, HUMAN_SEAT, humanName, false);
        final List<PlayerView> seats = new ArrayList<>();
        seats.add(human);
        // Register every opponent seat the snapshot announced in GameView.Players
        // (2-4 player Commander pods), not just the hardcoded AI seat.
        final FCollectionView<PlayerView> announced = gameView.getPlayers();
        if (announced != null) {
            for (final PlayerView seat : announced) {
                if (seat == null || seat.getId() == HUMAN_SEAT) {
                    continue;
                }
                boolean known = false;
                for (final PlayerView existing : seats) {
                    if (existing.getId() == seat.getId()) {
                        known = true;
                        break;
                    }
                }
                if (!known) {
                    seats.add(ensurePlayer(tracker, seat.getId(), null, true));
                }
            }
        }
        if (seats.size() == 1) {
            // Minimal test snapshots may omit the player graph entirely.
            seats.add(ensurePlayer(tracker, AI_SEAT, "AI", true));
        }
        gameView.set(TrackableProperty.Players, new TrackableCollection<>(seats));
        gui.setOriginalGameController(human, controller);
        gui.openView(new TrackableCollection<>(human));
        session.notifyViewOpened();
        controller.setOnActionSent(session::clearPromptUi);
    }

    /**
     * Returns the seat's {@link PlayerView} from the tracker (created by the
     * snapshot's apply path), or creates and registers a minimal one when the
     * server did not emit it (defensive; keeps the view openable for minimal
     * snapshots used in tests). A {@code null} name keeps the server-emitted
     * {@code Name} (e.g. "AI2") and mirrors it into {@code LobbyPlayerName},
     * which the wire never carries.
     */
    private static PlayerView ensurePlayer(final Tracker tracker, final int id, final String name, final boolean isAI) {
        PlayerView view = tracker.getObj(TrackableTypes.PlayerViewType, id);
        if (view == null) {
            view = new PlayerView(id, tracker);
            tracker.putObj(TrackableTypes.PlayerViewType, id, view);
            view.set(TrackableProperty.Life, 40);
            view.set(TrackableProperty.Hand, new TrackableCollection<CardView>());
        }
        if (name != null) {
            view.set(TrackableProperty.Name, name);
            view.set(TrackableProperty.LobbyPlayerName, name);
        } else if (view.getLobbyPlayerName().isEmpty()) {
            view.set(TrackableProperty.LobbyPlayerName, view.getName());
        }
        view.set(TrackableProperty.IsAI, isAI);
        return view;
    }

    private void finish() {
        FThreads.invokeInEdtNowOrLater(() -> {
            final String outcome = session.getOutcome();
            final String error = session.getError();
            if (error != null) {
                gui.showErrorDialog("Rust backend error: " + error, "Rust Backend");
            } else if (outcome != null) {
                gui.message("Rust match finished: " + outcome, "Rust Backend");
            }
            gui.afterGameEnd();
            close();
            if (onMatchOver != null) {
                onMatchOver.run();
            }
        });
    }

    private void fail(final String message) {
        gui.showErrorDialog("Rust backend: " + message, "Rust Backend");
        gui.afterGameEnd();
        close();
        if (onMatchOver != null) {
            onMatchOver.run();
        }
    }

    @Override
    public void close() {
        stopped = true;
        try {
            client.close();
        } catch (final IOException ignored) {
            // best-effort teardown
        }
    }
}
