package forge.gamemodes.net.rust;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import forge.game.GameLogEntry;
import forge.game.GameLogEntryType;
import forge.game.card.CardView;
import forge.game.card.CounterType;
import forge.game.combat.CombatView;
import forge.game.player.PlayerView;
import forge.game.spellability.StackItemView;
import forge.gamemodes.net.IRemote;
import forge.gamemodes.net.ProtocolGuiGame;
import forge.gamemodes.net.event.IdentifiableNetEvent;
import forge.gamemodes.net.event.NetEvent;
import forge.gui.interfaces.IGuiGame;
import forge.headless.TestUtils;
import forge.screens.match.CMatchUI;
import forge.screens.match.TargetingOverlay;
import forge.trackable.TrackableTypes;
import forge.util.Localizer;
import org.mockito.Mockito;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.awt.Point;
import java.io.File;
import java.io.StringReader;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

/**
 * SB9 — Headless Swing EDT paint &amp; overlay NPE coverage driven by real Rust protocol
 * snapshots. No {@code Robot} / screen capture: every Swing interaction is exercised either
 * through {@link TargetingOverlay}'s extracted public assembly methods (with injected screen
 * locations) or through the decoded trackable model the overlays consume, so the former
 * {@code assembleStackArrows} line-377 NPE and the combat / attachment / counter / log repaint
 * paths are covered without a visible display.
 *
 * <p>Lives in {@code forge-gui-desktop} because {@link TargetingOverlay} and {@link CMatchUI}
 * are desktop-only Swing classes. Delta-key encoding mirrors forge-rs:
 * {@code makeDeltaKey(type, id) = (type << 28) | id}, so GameView id 7 → {@code 805306375},
 * PlayerView 0/1 → {@code 268435456}/{@code 268435457}, CardView 10/11 → {@code 10}/{@code 11}
 * (type 0), StackItem 100 → {@code 536871012} (type 2).
 */
public class RustSwingOverlayShould {

    @BeforeClass(alwaysRun = true)
    public void bootstrap() {
        TestUtils.ensureFModelInitialized();
        // FModel.initialize loads the Localizer from ForgeConstants.LANG_DIR, which is not
        // resolvable from the desktop test working directory; point it at forge-gui's bundle
        // so localized button labels (lblKeep/lblMulligan) resolve to their real strings.
        final File languagesDirectory = findLanguagesDirectory();
        if (languagesDirectory != null) {
            Localizer.getInstance().initialize("en-US", languagesDirectory.getAbsolutePath());
        }
    }

    /** (1) A MULLIGAN prompt surfaces Keep/Mulligan; pressing Keep sends the {@code Ok} unit action. */
    @Test(timeOut = 300_000)
    public void mulliganPromptSurfacesKeepAndMulliganThenKeepSendsOk() throws Exception {
        final String input = "{\"line\":\"snapshot\",\"version\":2,\"sequenceNumber\":0,\"gameView\":7,"
                + "\"objects\":{\"805306375\":{\"Turn\":1,\"Phase\":\"Main1\",\"GameOver\":false},"
                + "\"268435456\":{\"Name\":\"You\",\"Life\":20}},"
                + "\"prompt\":{\"kind\":\"MULLIGAN\",\"playerId\":0,\"message\":\"Keep or mulligan?\"}}";
        final StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final IGuiGame gui = Mockito.mock(IGuiGame.class);
            final RustGameController controller = new RustGameController(client);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            session.applyNextLine();
            // The mock GUI's applyDelta is a no-op, so register the human player manually.
            final PlayerView human = new PlayerView(0, session.getTracker());
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 0, human);

            session.surfacePrompt();
            Mockito.verify(gui).updateButtons(human, "Keep", "Mulligan", true, true, true);

            controller.selectButtonOk();
            assertEquals(firstAction(output), "Ok");
        }
    }

    /** (2) A targetless stack item (Sol Ring with no targets) must not NPE while building stack arrows. */
    @Test(timeOut = 300_000)
    public void targetlessStackItemAddsNoStackTargetArcs() throws Exception {
        final String input = snapshot(
                "\"805306375\":{\"Turn\":1,\"Phase\":\"Main1\",\"GameOver\":false}",
                "\"268435456\":{\"Name\":\"You\",\"Life\":20,\"Opponents\":[1]}",
                "\"536871012\":{\"Name\":\"Sol Ring\",\"ActivatingPlayer\":0,\"TargetCards\":[]}");
        try (Fixture f = new Fixture(input)) {
            final StackItemView item = f.session.getTracker().getObj(TrackableTypes.StackItemViewType, 100);
            assertNotNull(item, "expected the stack item to be decoded");

            final TargetingOverlay overlay = new TargetingOverlay(Mockito.mock(CMatchUI.class));
            overlay.addStackTargetArrows(item, new Point(500, 500), null, new HashMap<>());

            assertEquals(arcs(overlay, "arcsFriend").size(), 0);
            assertEquals(arcs(overlay, "arcsFoeAtk").size(), 0);
            assertEquals(arcs(overlay, "arcsFoeDef").size(), 0);
        }
    }

    /** (3) A targeted spell builds friend arcs for own-card targets and foe arcs for opponent-card targets. */
    @Test(timeOut = 300_000)
    public void targetedSpellBuildsFriendAndFoeStackArcs() throws Exception {
        final String input = snapshot(
                "\"805306375\":{\"Turn\":1,\"Phase\":\"Main1\",\"GameOver\":false}",
                "\"268435456\":{\"Name\":\"You\",\"Life\":20,\"Opponents\":[1]}",
                "\"268435457\":{\"Name\":\"AI\",\"Life\":20,\"Opponents\":[0]}",
                "\"10\":{\"Name\":\"Ally\",\"Owner\":0,\"Controller\":0,\"Zone\":\"Battlefield\"}",
                "\"11\":{\"Name\":\"Enemy\",\"Owner\":1,\"Controller\":1,\"Zone\":\"Battlefield\"}",
                "\"536871012\":{\"Name\":\"Lightning Bolt\",\"ActivatingPlayer\":0,\"TargetCards\":[10,11]}");
        try (Fixture f = new Fixture(input)) {
            final StackItemView item = f.session.getTracker().getObj(TrackableTypes.StackItemViewType, 100);
            assertNotNull(item, "expected the stack item to be decoded");

            final TargetingOverlay overlay = new TargetingOverlay(Mockito.mock(CMatchUI.class));
            final Map<Integer, Point> endpoints = new HashMap<>();
            endpoints.put(10, new Point(100, 100));
            endpoints.put(11, new Point(300, 300));

            overlay.addStackTargetArrows(item, new Point(500, 500), null, endpoints);

            assertSingleArc(arcs(overlay, "arcsFriend"), 500, 500, 100, 100);
            assertSingleArc(arcs(overlay, "arcsFoeDef"), 500, 500, 300, 300);
            assertEquals(arcs(overlay, "arcsFoeAtk").size(), 0);
        }
    }

    /** (4) Combat with a CardView defender builds a foe-attacking arc from attacker to defender. */
    @Test(timeOut = 300_000)
    public void combatBuildsFoeAttackingArc() throws Exception {
        final String input = snapshot(
                "\"805306375\":{\"Turn\":1,\"Phase\":\"DeclareAttackers\",\"GameOver\":false,"
                        + "\"CombatView\":{\"bandAttackerIds\":[[10]],\"bandDefenderRefs\":[[0,11]],"
                        + "\"bandBlockerIds\":[null],\"bandPlannedBlockerIds\":[null]}}",
                "\"268435456\":{\"Name\":\"You\",\"Life\":20,\"Opponents\":[1]}",
                "\"268435457\":{\"Name\":\"AI\",\"Life\":20,\"Opponents\":[0]}",
                "\"10\":{\"Name\":\"Ally\",\"Owner\":0,\"Controller\":0,\"Zone\":\"Battlefield\"}",
                "\"11\":{\"Name\":\"Enemy\",\"Owner\":1,\"Controller\":1,\"Zone\":\"Battlefield\"}");
        try (Fixture f = new Fixture(input)) {
            final CardView attacker = f.session.getTracker().getObj(TrackableTypes.CardViewType, 10);
            final CardView defender = f.session.getTracker().getObj(TrackableTypes.CardViewType, 11);
            assertNotNull(attacker, "expected attacker card 10");
            assertNotNull(defender, "expected defender card 11");

            final TargetingOverlay overlay = new TargetingOverlay(Mockito.mock(CMatchUI.class));
            final Map<Integer, Point> endpoints = new HashMap<>();
            endpoints.put(10, new Point(100, 100));
            endpoints.put(11, new Point(300, 300));

            overlay.addArcsForCard(attacker, endpoints, f.session.getGameView().getCombat());

            assertSingleArc(arcs(overlay, "arcsFoeAtk"), 100, 100, 300, 300);
            assertEquals(arcs(overlay, "arcsFriend").size(), 0);
            assertEquals(arcs(overlay, "arcsFoeDef").size(), 0);
        }
    }

    /**
     * (4b) SU3 — A staged attack against a planeswalker draws the red
     * foe-attacking arc (attacker → planeswalker), and the blocker-staging
     * delta updating the live CombatView adds the green foe-blocking arc
     * (planned blocker → attacker) on the next assembly pass.
     */
    @Test(timeOut = 300_000)
    public void stagedAttackAgainstPlaneswalkerAndBlockerBuildsCombatArcs() throws Exception {
        final String input = snapshot(
                "\"805306375\":{\"Turn\":1,\"Phase\":\"DeclareAttackers\",\"GameOver\":false,"
                        + "\"CombatView\":{\"bandAttackerIds\":[[10]],\"bandDefenderRefs\":[[0,12]],"
                        + "\"bandBlockerIds\":[null],\"bandPlannedBlockerIds\":[null]}}",
                "\"268435456\":{\"Name\":\"You\",\"Life\":20,\"Opponents\":[1]}",
                "\"268435457\":{\"Name\":\"AI\",\"Life\":20,\"Opponents\":[0]}",
                "\"10\":{\"Name\":\"Ally\",\"Owner\":1,\"Controller\":1,\"Zone\":\"Battlefield\",\"Attacking\":true}",
                "\"11\":{\"Name\":\"Blocker\",\"Owner\":0,\"Controller\":0,\"Zone\":\"Battlefield\"}",
                "\"12\":{\"Name\":\"Enemy PW\",\"Owner\":0,\"Controller\":0,\"Zone\":\"Battlefield\"}")
                + "\n{\"line\":\"delta\",\"version\":2,\"sequenceNumber\":1,\"objectDeltas\":{"
                + "\"805306375\":{\"CombatView\":{\"bandAttackerIds\":[[10]],\"bandDefenderRefs\":[[0,12]],"
                + "\"bandBlockerIds\":[null],\"bandPlannedBlockerIds\":[[11]]}}}}";
        try (Fixture f = new Fixture(input)) {
            final CardView attacker = f.session.getTracker().getObj(TrackableTypes.CardViewType, 10);
            final CardView blocker = f.session.getTracker().getObj(TrackableTypes.CardViewType, 11);
            final CardView planeswalker = f.session.getTracker().getObj(TrackableTypes.CardViewType, 12);
            assertNotNull(attacker, "expected attacker card 10");
            assertNotNull(blocker, "expected blocker card 11");
            assertNotNull(planeswalker, "expected planeswalker card 12");

            final Map<Integer, Point> endpoints = new HashMap<>();
            endpoints.put(10, new Point(100, 100));
            endpoints.put(11, new Point(200, 200));
            endpoints.put(12, new Point(300, 300));

            // Staged attacker vs the planeswalker defender: the red
            // foe-attacking arc runs attacker → planeswalker; no block arcs yet.
            final TargetingOverlay overlay = new TargetingOverlay(Mockito.mock(CMatchUI.class));
            overlay.addArcsForCard(attacker, endpoints, f.session.getGameView().getCombat());
            assertSingleArc(arcs(overlay, "arcsFoeAtk"), 100, 100, 300, 300);
            assertEquals(arcs(overlay, "arcsFriend").size(), 0);
            assertEquals(arcs(overlay, "arcsFoeDef").size(), 0);

            // The blocker-staging delta updates the live CombatView: the green
            // foe-blocking arc (planned blocker → attacker) joins the red arc
            // on the next overlay assembly.
            f.session.applyNextLine();
            final CombatView staged = f.session.getGameView().getCombat();
            assertNotNull(staged.getPlannedBlockers(attacker), "expected the planned blocker to decode");
            assertEquals(staged.getPlannedBlockers(attacker).size(), 1);
            assertSame(staged.getPlannedBlockers(attacker).iterator().next(), blocker);
            final TargetingOverlay blockOverlay = new TargetingOverlay(Mockito.mock(CMatchUI.class));
            blockOverlay.addArcsForCard(attacker, endpoints, staged);
            assertSingleArc(arcs(blockOverlay, "arcsFoeAtk"), 100, 100, 300, 300);
            assertSingleArc(arcs(blockOverlay, "arcsFoeDef"), 200, 200, 100, 100);
        }
    }

    /** (4c) SU8 — a BLOCK prompt keeps Cancel disabled while nothing is staged
     * (native InputBlock parity); once the re-emitted prompt carries a planned
     * blocker in the decoded CombatView the second button becomes a functional
     * "Call Back", and blocker clicks never clear the prompt UI for a frame. */
    @Test(timeOut = 300_000)
    public void blockPromptCallBackTracksStagedBlockers() throws Exception {
        final String emptyBands = "\"CombatView\":{\"bandAttackerIds\":[],\"bandDefenderRefs\":[],"
                + "\"bandBlockerIds\":[],\"bandPlannedBlockerIds\":[]}";
        final String stagedBands = "\"CombatView\":{\"bandAttackerIds\":[[11]],\"bandDefenderRefs\":[[1,0]],"
                + "\"bandBlockerIds\":[null],\"bandPlannedBlockerIds\":[[10]]}";
        final String blockPrompt = "\"prompt\":{\"kind\":\"BLOCK\",\"playerId\":0,"
                + "\"message\":\"Declare blockers\",\"cardCandidates\":[10],\"minCount\":0,"
                + "\"maxCount\":1,\"optional\":true}";
        final String input = "{\"line\":\"hello\",\"version\":2}\n"
                + "{\"line\":\"snapshot\",\"version\":2,\"sequenceNumber\":0,\"gameView\":7,\"objects\":{"
                + "\"805306375\":{\"Turn\":1,\"Phase\":\"DeclareBlockers\",\"PlayerTurn\":1,\"GameOver\":false," + emptyBands + "},"
                + "\"268435456\":{\"Name\":\"You\",\"Life\":20,\"Opponents\":[1],\"Battlefield\":[10]},"
                + "\"268435457\":{\"Name\":\"AI\",\"Life\":20,\"Opponents\":[0],\"Battlefield\":[11]},"
                + "\"10\":{\"Name\":\"Blocker\",\"Owner\":0,\"Controller\":0,\"Zone\":\"Battlefield\"},"
                + "\"11\":{\"Name\":\"Enemy\",\"Owner\":1,\"Controller\":1,\"Zone\":\"Battlefield\",\"Attacking\":true}},"
                + blockPrompt + "}\n"
                + "{\"line\":\"delta\",\"version\":2,\"sequenceNumber\":1,\"objectDeltas\":{"
                + "\"805306375\":{" + stagedBands + "}}}\n"
                + "{\"line\":\"snapshot\",\"version\":2,\"sequenceNumber\":2,\"gameView\":7,\"objects\":{"
                + "\"805306375\":{\"Turn\":1,\"Phase\":\"DeclareBlockers\",\"PlayerTurn\":1,\"GameOver\":false," + stagedBands + "},"
                + "\"268435456\":{\"Name\":\"You\",\"Life\":20,\"Opponents\":[1],\"Battlefield\":[10]},"
                + "\"268435457\":{\"Name\":\"AI\",\"Life\":20,\"Opponents\":[0],\"Battlefield\":[11]},"
                + "\"10\":{\"Name\":\"Blocker\",\"Owner\":0,\"Controller\":0,\"Zone\":\"Battlefield\"},"
                + "\"11\":{\"Name\":\"Enemy\",\"Owner\":1,\"Controller\":1,\"Zone\":\"Battlefield\",\"Attacking\":true}},"
                + blockPrompt + "}";
        final IGuiGame gui = Mockito.spy(new ProtocolGuiGame(noOpRemote()));
        try (RustClient client = new RustClient(new StringReader(input), new StringWriter())) {
            final RustGameController controller = new RustGameController(client);
            final int[] hookCalls = {0};
            controller.setOnActionSent(() -> hookCalls[0]++);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            session.startMatch(1L, "d0", "d1", "Alice", "Bob");
            session.applyNextLine();
            session.surfacePrompt();
            final PlayerView human = session.getTracker().getObj(TrackableTypes.PlayerViewType, 0);
            assertNotNull(human, "expected the human player to be decoded");
            // Nothing staged yet: native InputBlock keeps Cancel disabled.
            Mockito.verify(gui).updateButtons(human, true, false, true);

            // The blocker click routes through sendControlAction: it goes out
            // as a SelectCard but the prompt-clearing hook never fires.
            final CardView blocker = session.getTracker().getObj(TrackableTypes.CardViewType, 10);
            assertNotNull(blocker, "expected blocker card 10");
            assertEquals(true, controller.selectCard(blocker, null, null));
            assertEquals(0, hookCalls[0]);

            // The re-emitted BLOCK prompt carries the planned blocker in the
            // decoded CombatView: the second button becomes "Call Back".
            session.applyNextLine();
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui).updateButtons(human, "OK", "Call Back", true, true, true);
        }
    }

    /** (5) A card attached to an opponent's permanent builds a friend arc back to its host. */
    @Test(timeOut = 300_000)
    public void attachmentBuildsFriendArc() throws Exception {
        final String input = snapshot(
                "\"805306375\":{\"Turn\":1,\"Phase\":\"Main1\",\"GameOver\":false}",
                "\"268435456\":{\"Name\":\"You\",\"Life\":20,\"Opponents\":[1]}",
                "\"268435457\":{\"Name\":\"AI\",\"Life\":20,\"Opponents\":[0]}",
                "\"10\":{\"Name\":\"Ally\",\"Owner\":0,\"Controller\":0,\"Zone\":\"Battlefield\"}",
                "\"11\":{\"Name\":\"Enchantment\",\"Owner\":1,\"Controller\":1,\"Zone\":\"Battlefield\","
                        + "\"EntityAttachedTo\":[0,10]}");
        try (Fixture f = new Fixture(input)) {
            final CardView host = f.session.getTracker().getObj(TrackableTypes.CardViewType, 10);
            final CardView attached = f.session.getTracker().getObj(TrackableTypes.CardViewType, 11);
            assertNotNull(host, "expected host card 10");
            assertNotNull(attached, "expected attached card 11");

            final TargetingOverlay overlay = new TargetingOverlay(Mockito.mock(CMatchUI.class));
            final Map<Integer, Point> endpoints = new HashMap<>();
            endpoints.put(10, new Point(100, 100));
            endpoints.put(11, new Point(300, 300));

            overlay.addArcsForCard(attached, endpoints, null);

            assertSingleArc(arcs(overlay, "arcsFriend"), 300, 300, 100, 100);
            assertEquals(arcs(overlay, "arcsFoeAtk").size(), 0);
            assertEquals(arcs(overlay, "arcsFoeDef").size(), 0);
        }
    }

    /** (6) Counters, tapped state and GameLog entries decode onto the trackable model. */
    @Test(timeOut = 300_000)
    public void snapshotDecodesCountersTappedAndGameLog() throws Exception {
        final String input = "{\"line\":\"hello\",\"version\":2}\n"
                + "{\"line\":\"snapshot\",\"version\":2,\"sequenceNumber\":0,\"gameView\":7,\"objects\":{"
                + "\"805306375\":{\"Turn\":1,\"Phase\":\"Main1\",\"GameOver\":false},"
                + "\"268435456\":{\"Name\":\"You\",\"Life\":20,\"Opponents\":[1]},"
                + "\"10\":{\"Name\":\"Sol Ring\",\"Owner\":0,\"Controller\":0,\"Zone\":\"Battlefield\","
                + "\"Tapped\":true,\"Counters\":{\"P1P1\":2,\"LOYALTY\":3}}},"
                + "\"logEntries\":[\"TURN|-1|Turn 1, Alice's turn\",\"DAMAGE|10|Sol Ring took 2 damage\","
                + "\"BOGUS_TYPE|-1|skipped\",\"MALFORMED\"]}";
        try (Fixture f = new Fixture(input)) {
            final CardView solRing = f.session.getTracker().getObj(TrackableTypes.CardViewType, 10);
            assertNotNull(solRing, "expected Sol Ring to be decoded");
            assertTrue(solRing.isTapped(), "Sol Ring should decode as tapped");
            assertEquals(solRing.getCounters(CounterType.getType("P1P1")), 2);
            assertEquals(solRing.getCounters(CounterType.getType("LOYALTY")), 3);

            final List<GameLogEntry> log = f.session.getGameView().getGameLog().getAllEntries();
            assertEquals(log.size(), 2);
            assertEquals(log.get(0).type(), GameLogEntryType.TURN);
            assertEquals(log.get(0).message(), "Turn 1, Alice's turn");
            assertNull(log.get(0).sourceCard());
            assertEquals(log.get(1).type(), GameLogEntryType.DAMAGE);
            assertEquals(log.get(1).message(), "Sol Ring took 2 damage");
            assertSame(log.get(1).sourceCard(), solRing);
        }
    }

    // ---------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------

    /** Builds a hello + single-line snapshot input (readLine consumes one physical line per call). */
    private static String snapshot(final String... objects) {
        return "{\"line\":\"hello\",\"version\":2}\n"
                + "{\"line\":\"snapshot\",\"version\":2,\"sequenceNumber\":0,\"gameView\":7,\"objects\":{"
                + String.join(",", objects) + "}}";
    }

    private static IRemote noOpRemote() {
        return new IRemote() {
            @Override
            public void send(final NetEvent event) {
            }

            @Override
            public Object sendAndWait(final IdentifiableNetEvent event) {
                throw new AssertionError("no remote prompt expected: " + event);
            }
        };
    }

    /** Scans every emitted line and returns the {@code action} value of the first action line. */
    private static String firstAction(final StringWriter output) {
        for (final String line : output.toString().split("\\R")) {
            if (line.isEmpty()) {
                continue;
            }
            final JsonObject obj = JsonParser.parseString(line).getAsJsonObject();
            if (obj.has("line") && "action".equals(obj.get("line").getAsString()) && obj.has("action")) {
                final JsonElement action = obj.get("action");
                return action.isJsonPrimitive() ? action.getAsString() : action.toString();
            }
        }
        throw new AssertionError("no action line emitted: " + output);
    }

    private static void assertSingleArc(final List<Object> arcs, final int x1, final int y1,
                                        final int x2, final int y2) throws Exception {
        assertEquals(arcs.size(), 1);
        final int[] coords = coords(arcs.get(0));
        assertEquals(coords[0], x1);
        assertEquals(coords[1], y1);
        assertEquals(coords[2], x2);
        assertEquals(coords[3], y2);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> arcs(final TargetingOverlay overlay, final String field) throws Exception {
        return (List<Object>) readField(overlay, field);
    }

    private static int[] coords(final Object arc) throws Exception {
        return new int[]{
                (Integer) readField(arc, "x1"),
                (Integer) readField(arc, "y1"),
                (Integer) readField(arc, "x2"),
                (Integer) readField(arc, "y2"),
        };
    }

    @SuppressWarnings("unchecked")
    private static <T> T readField(final Object target, final String name) throws Exception {
        Class<?> cls = target.getClass();
        while (cls != null) {
            try {
                final Field field = cls.getDeclaredField(name);
                field.setAccessible(true);
                return (T) field.get(target);
            } catch (final NoSuchFieldException e) {
                cls = cls.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static File findLanguagesDirectory() {
        for (final Path path : List.of(
                Path.of("res/languages"),
                Path.of("../forge-gui/res/languages"),
                Path.of("../../forge-gui/res/languages"))) {
            if (Files.isDirectory(path)) {
                return path.toFile();
            }
        }
        return null;
    }

    /** Real-GUI session harness: hello handshake + one snapshot applied, closed after the test. */
    private static final class Fixture implements AutoCloseable {
        final RustClient client;
        final RustGameSession session;
        final StringWriter output;

        Fixture(final String input) {
            output = new StringWriter();
            client = new RustClient(new StringReader(input), output);
            session = new RustGameSession(client, new ProtocolGuiGame(noOpRemote()));
            session.startMatch(1L, "human-deck", "ai-deck", "Alice", "Bob");
            session.applyNextLine();
            session.notifyViewOpened();
        }

        @Override
        public void close() throws Exception {
            client.close();
        }
    }
}