package forge.gamemodes.net.rust;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import forge.card.mana.ManaAtom;
import forge.game.GameEntityView;
import forge.game.GameLogEntry;
import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.combat.CombatView;
import forge.game.keyword.Keyword;
import forge.game.keyword.KeywordCollectionView;
import forge.game.phase.PhaseType;
import forge.game.player.PlayerView;
import forge.game.spellability.StackItemView;
import forge.game.zone.ZoneType;
import forge.gamemodes.net.IRemote;
import forge.gamemodes.net.ProtocolGuiGame;
import forge.gamemodes.net.ProtocolMethod;
import forge.gamemodes.net.event.GuiGameEvent;
import forge.gamemodes.net.event.IdentifiableNetEvent;
import forge.gamemodes.net.event.NetEvent;
import forge.headless.TestUtils;
import forge.screens.match.CMatchUI;
import forge.screens.match.TargetingOverlay;
import forge.screens.match.views.VField;
import forge.trackable.TrackableCollection;
import forge.trackable.TrackableProperty;
import forge.trackable.TrackableTypes;
import forge.trackable.Tracker;
import forge.util.collect.FCollection;
import forge.util.collect.FCollectionView;
import forge.util.Localizer;
import org.mockito.Mockito;
import org.testng.SkipException;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.awt.Point;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.swing.JPanel;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

/**
 * SB11 — Live {@code forge-server} ↔ Swing bridge end-to-end runtime audit.
 *
 * <p>Spawns the real Rust match server (the sibling {@code ../forge-rs}
 * {@code target/debug|release/forge-server} binary bound to an ephemeral port)
 * and drives it with the production bridge stack — a real {@link RustClient}
 * over a live socket, the real {@link RustGameController}, {@link RustGameSession}
 * and a real headless {@link ProtocolGuiGame} — across multiple Commander
 * games. Everything runs single-threaded on the test thread: each wire line is
 * read, applied to the trackable model, and surfaced through
 * {@link RustGameSession#surfacePrompt()} exactly like the desktop pump does,
 * so any NPE, protocol mismatch, double-pass or stale-view bug in the bridge
 * fails here against the real server instead of in a user's match.
 *
 * <p>Auto-answered prompts (off-tabletop card pickers, ability/mode choosers)
 * resolve through the {@link ScriptedRemote} that backs the GUI's
 * {@code getChoices} RPC; manual prompts (mulligan, pass priority, confirm,
 * attack/block, player/stack-item picks) are driven through the controller the
 * way a player's clicks would be. Every applied line also runs the real
 * {@link TargetingOverlay} arc assembly over the live trackable model, so
 * overlay NPEs and stale-view bugs fail here too. The class skips cleanly when
 * the server binary or the Forge card-data root is absent.
 */
public class RustLiveServerBridgeShould {

    private static final String LISTENING_PREFIX = "forge-server: listening on ";

    /** Zones whose cards are clickable on the tabletop (mirrors {@code RustGameSession}). */
    private static final Set<ZoneType> TABLETOP_ZONES = Set.of(
            ZoneType.Hand, ZoneType.Battlefield, ZoneType.Command);

    /** An uncontested opponent: the AI can never pay for its commander and has no attackers. */
    private static final String PASSIVE_AI_DECK = """
            version=1
            name=Passive AI [9.8]
            [Commander]
            count=1
            Name:Captain N'ghathrod
            [Main]
            count=40
            Name:Plains
            """;

    /** A mana-rock deck: lands plus Sol Rings to cast, tap, and float mana from. */
    private static final String ROCK_DECK = """
            version=1
            name=Mana Rocks [9.8]
            [Commander]
            count=1
            Name:Captain N'ghathrod
            [Main]
            count=16
            Name:Mountain
            count=16
            Name:Sol Ring
            """;

    /** A creature-dense green deck: the human casts a creature every turn. */
    private static final String COMBAT_DECK = """
            version=1
            [Commander]
            count=1
            Name:Grizzly Bears
            [Main]
            count=17
            Name:Forest
            count=16
            Name:Llanowar Elves
            count=16
            Name:Grizzly Bears
            """;

    /** An opponent that builds a board: it attacks, so the human blocks. */
    private static final String CREATURE_AI_DECK = """
            version=1
            name=Creature AI [9.8]
            [Commander]
            count=1
            Name:Captain N'ghathrod
            [Main]
            count=12
            Name:Forest
            count=12
            Name:Grizzly Bears
            """;

    /** A fetch-land deck: Terramorphic Expanses to activate plus the basic-land search target. */
    private static final String FETCH_DECK = """
            version=1
            name=Fetch Lands [9.8]
            [Commander]
            count=1
            Name:Captain N'ghathrod
            [Main]
            count=4
            Name:Terramorphic Expanse
            count=24
            Name:Plains
            count=8
            Name:Grizzly Bears
            """;

    /**
     * A green attachment deck: the flying Faerie host plus its Aura, on Forests
     * only so one land colour pays for both casts (turn 1 the Faerie, turn 2 the
     * Aura). The Aura carries a plain {@code Enchant:Creature} restriction and no
     * target prompt of its own, so it auto-attaches to the only legal host —
     * exactly the attachment flow the Rust runtime audit asserts.
     */
    private static final String ATTACH_DECK = """
            version=1
            name=Attachments [9.8]
            [Commander]
            count=1
            Name:Captain N'ghathrod
            [Main]
            count=16
            Name:Scryb Sprites
            count=14
            Name:Web
            count=30
            Name:Forest
            """;

    /** Basic-land mana deck: an island base for the manual-tap, {@code UseMana} spend, and {@code UndoLastAction} flows. */
    private static final String MANA_DECK = """
            version=1
            name=Mana Basic [9.8]
            [Commander]
            count=1
            Name:Captain N'ghathrod
            [Main]
            count=24
            Name:Island
            """;

    /** Dual-land deck: Sulfur Falls enters untapped over an island base and taps for {U} or {R} — a ChooseColor pause. */
    private static final String DUAL_DECK = """
            version=1
            name=Dual Parity [9.8]
            [Commander]
            count=1
            Name:Captain N'ghathrod
            [Main]
            count=1
            Name:Sulfur Falls
            count=24
            Name:Island
            """;

    /** Haste-creature deck: Uktabi Drakes cast over a forest base — the attack-staging and alpha-strike flows. */
    private static final String DRAKE_DECK = """
            version=1
            name=Combat Parity [9.8]
            [Commander]
            count=1
            Name:Captain N'ghathrod
            [Main]
            count=4
            Name:Uktabi Drake
            count=20
            Name:Forest
            """;

    /** Removal deck: Lightning Bolt ({R}, any target) cast over a mountain base at a creature the AI built. */
    private static final String BOLT_DECK = """
            version=1
            name=Bolt Parity [9.8]
            [Commander]
            count=1
            Name:Captain N'ghathrod
            [Main]
            count=12
            Name:Mountain
            count=12
            Name:Lightning Bolt
            """;

    /**
     * Multi-colour commander deck: Captain N'ghathrod ({@code 3UB}) cast from the
     * command zone over a blue-black base with a Command Tower — the interactive
     * {@code PayMana} flow (manual taps, {@code Auto}, {@code Cancel} rollback) and
     * the pass-priority {@code undo_count}, mirroring the parity suite's
     * {@code COMMANDER_DECK}.
     */
    private static final String COMMANDER_DECK = """
            version=1
            name=Multi-Color Commander [P15]
            [Commander]
            count=1
            Name:Captain N'ghathrod
            [Main]
            count=1
            Name:Command Tower
            count=12
            Name:Island
            count=12
            Name:Swamp
            """;

    /**
     * The AI's blockers deck: a hasted flying Uktabi Drake plus two ground
     * Grizzly Bears over a forest base, mirroring the parity suite's
     * {@code BLOCK_AI_DECK} — the bears are the two ground attackers a staged
     * block can be re-pointed between.
     */
    private static final String BLOCK_AI_DECK = """
            version=1
            name=Blocker AI [P15]
            [Commander]
            count=1
            Name:Captain N'ghathrod
            [Main]
            count=1
            Name:Uktabi Drake
            count=2
            Name:Grizzly Bears
            count=20
            Name:Forest
            """;

    /**
     * The human's blockers deck: two Grizzly Bears (one cast mid-game) over a
     * forest base — the forests double as the bear's {@code 1G} payment, mirroring
     * the parity suite's {@code BLOCK_HUMAN_DECK}.
     */
    private static final String BLOCK_HUMAN_DECK = """
            version=1
            name=Blocker Human [P15]
            [Commander]
            count=1
            Name:Captain N'ghathrod
            [Main]
            count=2
            Name:Grizzly Bears
            count=18
            Name:Forest
            """;

    private static Process server;
    private static String serverHost;
    private static int serverPort;

    @BeforeClass(alwaysRun = true, timeOut = 600_000)
    public void bootstrap() throws Exception {
        TestUtils.ensureFModelInitialized();
        final File languagesDirectory = findLanguagesDirectory();
        if (languagesDirectory != null) {
            Localizer.getInstance().initialize("en-US", languagesDirectory.getAbsolutePath());
        }
        final Path forgeRoot = findForgeRoot();
        if (forgeRoot == null) {
            throw new SkipException("no Forge checkout with forge-gui/res/cardsfolder found from "
                    + System.getProperty("user.dir"));
        }
        final Path binary = findServerBinary(forgeRoot);
        if (binary == null) {
            throw new SkipException("forge-rs server binary not found under "
                    + forgeRoot.resolveSibling("forge-rs").resolve("target"));
        }
        server = new ProcessBuilder(binary.toString(), "--bind", "127.0.0.1:0",
                        "--data-dir", forgeRoot.toString())
                .start();
        final StringBuilder serverLog = new StringBuilder();
        final List<String> stdoutLines = new ArrayList<>();
        final CountDownLatch listening = new CountDownLatch(1);
        startDaemon("forge-server-stdout", server.getInputStream(), line -> {
            synchronized (stdoutLines) {
                stdoutLines.add(line);
            }
            synchronized (serverLog) {
                serverLog.append(line).append('\n');
            }
            listening.countDown();
        });
        startDaemon("forge-server-stderr", server.getErrorStream(), line -> {
            synchronized (serverLog) {
                serverLog.append("[stderr] ").append(line).append('\n');
            }
        });
        assertTrue(listening.await(30, TimeUnit.SECONDS),
                "forge-server did not emit its listening line; log=" + serverLog);
        final String first;
        synchronized (stdoutLines) {
            first = stdoutLines.isEmpty() ? null : stdoutLines.get(0);
        }
        assertNotNull(first, "forge-server exited before listening; log=" + serverLog);
        assertTrue(first.startsWith(LISTENING_PREFIX),
                "unexpected forge-server stdout line: " + first + "; log=" + serverLog);
        final String address = first.substring(LISTENING_PREFIX.length()).trim();
        final int colon = address.lastIndexOf(':');
        assertTrue(colon > 0, "malformed listening address: " + address);
        serverHost = address.substring(0, colon);
        serverPort = Integer.parseInt(address.substring(colon + 1));
        assertTrue(serverPort > 0, "invalid listening port in: " + address);
    }

    @AfterClass(alwaysRun = true)
    public void stopServer() {
        if (server != null) {
            server.destroyForcibly();
            server = null;
        }
    }

    /**
     * (1) Plumbing: mulligan (with the stray-click guard), keep, control-plane
     * messages that must not consume the prompt, a turn-1 land through the
     * CONFIRM stop, two turns ended through the armed End Turn button without a
     * double-pass (the AI's turns auto-advance between the passes with no manual
     * prompt), the cleanup discard that follows the second pass, a live GameLog,
     * and Concede.
     */
    @Test(timeOut = 300_000)
    public void liveMatchPlumbsMulliganThroughTurnsToConcede() throws Exception {
        try (final LiveMatch match = new LiveMatch(42L, PASSIVE_AI_DECK, PASSIVE_AI_DECK, "You", "AI")) {
            final JsonObject mulligan = match.nextManualPrompt("mulligan");
            assertEquals(kind(mulligan), "MULLIGAN");
            assertTrue(message(mulligan).contains("going first"),
                    "expected the going-first mulligan message, got: " + message(mulligan));

            // Stray hand clicks while the mulligan decision is up must be filtered
            // before they can reach the wire.
            final PlayerView human = match.human();
            assertNotNull(human, "the human PlayerView must decode from the snapshot");
            final List<CardView> hand = handCards(human);
            assertFalse(hand.isEmpty(), "the opening hand must be dealt");
            assertFalse(match.controller.selectCard(hand.get(0), null, null),
                    "stray clicks must be filtered during MULLIGAN");
            assertEquals(match.tee.countUnitAction("SelectCard"), 0,
                    "no SelectCard may reach the wire during MULLIGAN; wire=" + match.tee.recent(8));

            match.ok();

            // The next manual prompt is the turn-1 pass-priority stop over the hand.
            final JsonObject priority = match.nextManualPrompt("turn-1 priority");
            assertEquals(kind(priority), "SELECT_CARD");
            assertTrue(optional(priority), "pass priority must be optional");
            assertEquals(minCount(priority), 0);
            assertTrue(message(priority).startsWith("Priority:"),
                    "expected a priority prompt message, got: " + message(priority));
            assertEquals(maxCount(priority), 1);

            // Control-plane messages (yield seed, hand reorder) must not consume
            // the prompt: playing a land right after still reaches the next
            // priority stop. The seed skips every phase for both seats — the state
            // the server treats as its unseeded default — so the audit runs on
            // clean pass-priority stops instead of a phase-stop barrage.
            match.seedSkipAllPhases();
            assertTrue(match.tee.sawActionContaining("SeedFromClient"),
                    "expected the yield seed on the wire");
            assertTrue(hand.size() >= 2, "expected at least two cards in the opening hand");
            match.controller.reorderHand(hand.get(1), 0);
            assertTrue(match.tee.sawActionContaining("ReorderHand"),
                    "expected the hand reorder on the wire");

            final int landId = findHandCardId(human, "Plains");
            assertTrue(landId > 0, "expected a Plains in the opening hand");
            match.selectCardId(landId);
            final JsonObject confirm = match.nextManualPrompt("after-land stop");
            // The post-land stop is the main-phase priority prompt whose kind is
            // data-dependent (SELECT_CARD while playable hand cards exist); the
            // message is the authoritative check, as in parity's is_priority_prompt.
            assertTrue(message(confirm).startsWith("Priority:"),
                    "expected a priority stop after the land play, got: "
                            + kind(confirm) + " " + message(confirm));
            match.ok();

            // End further human turns through the armed End Turn button (Cancel →
            // SetAutoPassUntilEndOfTurn + exactly one Ok) and answer the cleanup
            // discard that follows the second pass at the turn-5 end step; the
            // exactly-one-Ok delta proves no double-pass.
            int endTurns = 0;
            boolean sawDiscard = false;
            int guard = 0;
            while ((endTurns < 2 || !sawDiscard) && guard++ < 60) {
                final JsonObject prompt = match.nextManualPrompt("turn loop");
                final String promptKind = kind(prompt);
                // The AI's turns auto-advance between the human's passes: a manual
                // prompt surfacing on an AI turn would be a double-pass regression.
                final PlayerView active = match.gameView().getPlayerTurn();
                assertNotNull(active, "the game view must track the active player");
                assertEquals(active.getId(), 0,
                        "no manual prompt may surface on an AI turn (double-pass guard): " + promptKind);
                if ("SELECT_CARD".equals(promptKind) && !optional(prompt)
                        && message(prompt).startsWith("Discard ")) {
                    match.selectCardId(firstCardCandidate(prompt));
                    sawDiscard = true;
                    continue;
                }
                if ("CONFIRM".equals(promptKind)) {
                    match.ok();
                    continue;
                }
                if ("SELECT_CARD".equals(promptKind) && optional(prompt) && minCount(prompt) == 0) {
                    final int oksBefore = match.tee.countUnitAction("Ok");
                    match.cancel();
                    assertEquals(match.tee.countUnitAction("Ok"), oksBefore + 1,
                            "End Turn must pass priority with exactly one Ok; wire=" + match.tee.recent(8));
                    assertTrue(match.tee.sawActionContaining("SetAutoPassUntilEndOfTurn"),
                            "End Turn must arm auto-pass before passing");
                    endTurns++;
                    continue;
                }
                throw new AssertionError("unexpected prompt in the turn loop: "
                        + promptKind + " " + message(prompt) + "; wire=" + match.tee.recent(8));
            }
            assertEquals(endTurns, 2, "expected two End Turn passes before the guard ran out");
            assertTrue(sawDiscard, "expected the cleanup discard before the loop ended");
            assertTrue(match.gameView().getTurn() >= 3,
                    "expected at least turn 3 after two ended turns, got " + match.gameView().getTurn());

            // The once-only log channel must have filled the game log.
            final List<GameLogEntry> log = match.gameView().getGameLog().getAllEntries();
            assertFalse(log.isEmpty(), "expected live log entries in the game log");

            // Concede ends the match even while a prompt is pending.
            final String outcome = match.concedeToOutcome("concede");
            assertTrue(outcome.contains("AllOpponentsLost"),
                    "expected a conceded outcome, got: " + outcome);
            assertEquals(match.tee.countUnitAction("Concede"), 1);
        }
    }

    /**
     * (2) Mana rocks: the mulligan Cancel path (reshuffle draw, "Return 1
     * card(s)" tuck, keep), a seed, the turn-1 land, then Sol Ring — cast with
     * the engine auto-tapping the Mountain as part of the cost, resolve, and
     * activate. The floated mana must land in the human PlayerView's Mana pool
     * under the {@link ManaAtom} byte key (the wire maps colorless to 32, the
     * same value the Rust engine writes), and the activated source must read
     * tapped.
     */
    @Test(timeOut = 300_000)
    public void liveMatchCastsAndActivatesSolRingOverTcp() throws Exception {
        try (final LiveMatch match = new LiveMatch(42L, ROCK_DECK, PASSIVE_AI_DECK, "You", "AI")) {
            // Mulligan through the Cancel path until the hand can cast Sol Ring.
            // (The tracker only exists once the first snapshot has been applied.)
            JsonObject prompt = match.nextManualPrompt("mulligan");
            assertEquals(kind(prompt), "MULLIGAN");
            final PlayerView human = match.human();
            assertNotNull(human, "the human PlayerView must decode from the snapshot");
            int mulligans = 0;
            while (findHandCardId(human, "Mountain") < 0 || findHandCardId(human, "Sol Ring") < 0) {
                assertTrue(mulligans < 5,
                        "the mulligan loop never found a Mountain + Sol Ring hand; wire=" + match.tee.recent(8));
                match.cancel();
                mulligans++;
                final JsonObject tuck = match.nextManualPrompt("mulligan tuck");
                assertEquals(kind(tuck), "SELECT_CARD");
                assertTrue(message(tuck).startsWith("Return "),
                        "expected the return-to-bottom tuck prompt, got: " + message(tuck));
                assertEquals(maxCount(tuck), 1);
                match.selectCardId(firstCardCandidate(tuck));
                prompt = match.nextManualPrompt("mulligan");
                assertEquals(kind(prompt), "MULLIGAN");
            }
            match.ok();

            final JsonObject priority = match.nextManualPrompt("turn-1 priority");
            assertTrue(message(priority).startsWith("Priority:"),
                    "expected a priority prompt message, got: " + message(priority));
            match.seedSkipAllPhases();

            final int mountain = findHandCardId(human, "Mountain");
            assertTrue(mountain > 0, "expected a Mountain in the opening hand");
            match.selectCardId(mountain);
            final JsonObject afterLand = match.nextManualPrompt("after-land");
            assertTrue(message(afterLand).startsWith("Priority:"),
                    "expected the post-land prompt to still be a priority stop, got: "
                            + kind(afterLand) + " " + message(afterLand));
            assertEquals(match.card(mountain).getZone(), ZoneType.Battlefield,
                    "the played land must be on the battlefield");

            final int solRing = findHandCardId(human, "Sol Ring");
            assertTrue(solRing > 0, "expected a Sol Ring in the opening hand");
            match.selectCardId(solRing);
            // The cast pauses for interactive payment: Auto taps the Mountain as
            // part of the {1} cost, then the stack window confirms the cast.
            final JsonObject payment = match.nextManualPrompt("sol-ring payment");
            assertEquals(kind(payment), "PAY_MANA");
            assertEquals(message(payment), "Pay {1} for Sol Ring");
            assertTrue(hasCardCandidates(payment),
                    "the payment must offer the untapped Mountain as a source");
            assertEquals(stringCandidates(payment), List.of("Auto", "Cancel"));
            match.ok();
            final JsonObject castConfirm = match.nextManualPrompt("sol-ring cast confirm");
            assertEquals(kind(castConfirm), "CONFIRM");
            assertTrue(message(castConfirm).contains("Stack:"),
                    "the cast window must report the stack, got: " + message(castConfirm));
            match.ok();

            final JsonObject afterResolve = match.nextManualPrompt("after sol-ring resolves");
            assertTrue(message(afterResolve).startsWith("Priority:"),
                    "expected the post-resolve priority stop, got: "
                            + kind(afterResolve) + " " + message(afterResolve));
            assertEquals(match.card(solRing).getZone(), ZoneType.Battlefield,
                    "the resolved Sol Ring must be on the battlefield");
            assertTrue(match.card(mountain).isTapped(),
                    "the engine must auto-tap the Mountain as part of the Sol Ring cost");
            assertEquals(human.getMana((byte) ManaAtom.COLORLESS), 0,
                    "casting Sol Ring must not float its own mana");

            match.selectCardId(solRing);
            final JsonObject activateConfirm = match.nextManualPrompt("sol-ring activate");
            // The tap is a mana ability: it resolves immediately (no stack), so
            // the Sol Ring is already tapped and two colorless already float when
            // the post-activation stop arrives. The state must be read here and
            // not after the `ok()` below, which passes priority into the next
            // turn cycle — the untap step lifts the tap and the cleanup step
            // empties the pool. The stop's kind is data-dependent (the floating
            // mana makes a Sol Ring still in hand payable, so it joins the
            // candidates), so the message — not the kind — is the authoritative
            // check, as in parity's is_priority_prompt.
            assertTrue(match.card(solRing).isTapped(),
                    "the activated Sol Ring must be tapped");
            assertEquals(human.getMana((byte) ManaAtom.COLORLESS), 2,
                    "the activation must float 2 colorless into the pool");
            assertTrue(message(activateConfirm).startsWith("Priority:"),
                    "expected a priority stop in the activation window, got: "
                            + kind(activateConfirm) + " " + message(activateConfirm));
            assertTrue(message(activateConfirm).contains("Stack:"),
                    "the activation window must report the stack, got: " + message(activateConfirm));
            match.ok();

            final JsonObject afterActivate = match.nextManualPrompt("after activation");
            assertTrue(message(afterActivate).startsWith("Priority:"),
                    "expected the post-activation priority stop, got: "
                            + kind(afterActivate) + " " + message(afterActivate));

            final String outcome = match.concedeToOutcome("concede");
            assertTrue(outcome.contains("AllOpponentsLost"),
                    "expected a conceded outcome, got: " + outcome);
            assertEquals(match.tee.countUnitAction("Concede"), 1);
        }
    }

    /**
     * (3) Library search: mulligan to an opening hand holding Terramorphic
     * Expanse, play it, then activate its "{T}, Sacrifice: Search your library
     * for a basic land, it enters tapped" ability. The search pause is an
     * off-tabletop {@code SELECT_CARD} (library candidates) that the bridge
     * auto-answers through the scripted card picker, so it never surfaces as a
     * manual prompt. The fetched basic land must enter tapped, the fetch land
     * must die, and the library must shrink by one.
     */
    @Test(timeOut = 300_000)
    public void liveMatchSearchesLibraryWithTerramorphicExpanse() throws Exception {
        try (final LiveMatch match = new LiveMatch(42L, FETCH_DECK, PASSIVE_AI_DECK, "You", "AI")) {
            // Mulligan through the Cancel path until Terramorphic Expanse is in
            // the opening hand (the tracker only exists once the first snapshot
            // has been applied). Each Cancel redraws a fresh hand; the tuck never
            // takes the card being hunted, and the tuck count grows with each
            // mulligan, so keep tucking non-fetch cards until the decision returns.
            JsonObject prompt = match.nextManualPrompt("mulligan");
            assertEquals(kind(prompt), "MULLIGAN");
            final PlayerView human = match.human();
            assertNotNull(human, "the human PlayerView must decode from the snapshot");
            int mulligans = 0;
            while (findHandCardId(human, "Terramorphic Expanse") < 0) {
                assertTrue(mulligans < 15,
                        "the mulligan loop never found Terramorphic Expanse; wire=" + match.tee.recent(8));
                match.cancel();
                mulligans++;
                JsonObject tuck = match.nextManualPrompt("mulligan tuck");
                while ("SELECT_CARD".equals(kind(tuck)) && message(tuck).startsWith("Return ")) {
                    int tuckId = firstCardCandidate(tuck);
                    for (final CardView candidate : match.promptCards()) {
                        if (!"Terramorphic Expanse".equals(candidate.getName())) {
                            tuckId = candidate.getId();
                            break;
                        }
                    }
                    match.selectCardId(tuckId);
                    tuck = match.nextManualPrompt("mulligan tuck");
                }
                assertEquals(kind(tuck), "MULLIGAN");
            }
            match.ok();

            final JsonObject priority = match.nextManualPrompt("turn-1 priority");
            assertTrue(message(priority).startsWith("Priority:"),
                    "expected a priority prompt message, got: " + message(priority));
            match.seedSkipAllPhases();

            // Play the fetch land from the open priority stop.
            final int terra = findHandCardId(human, "Terramorphic Expanse");
            assertTrue(terra > 0, "expected Terramorphic Expanse in the opening hand");
            match.selectCardId(terra);
            final JsonObject afterLand = match.nextManualPrompt("after-land");
            assertTrue(message(afterLand).startsWith("Priority:"),
                    "expected the post-land prompt to still be a priority stop, got: "
                            + kind(afterLand) + " " + message(afterLand));
            assertEquals(match.card(terra).getZone(), ZoneType.Battlefield,
                    "the played fetch land must be on the battlefield");
            assertFalse(match.card(terra).isTapped(),
                    "the freshly played fetch land must be untapped");

            final int libraryBefore = human.getLibrary().size();
            assertTrue(libraryBefore > 0, "the library must hold searchable basic lands");

            // Activate the search ability: the {T} and the sacrifice are costs, so
            // the fetch land dies and the ability queues on the stack. Passing the
            // response window settles it and the library-search pause auto-resolves
            // through the scripted picker en route to the searched land entering.
            match.selectCardId(terra);
            match.pumpUntil(
                    () -> {
                        final CardView spent = match.card(terra);
                        return spent != null && spent.getZone() == ZoneType.Graveyard
                                && human.getLibrary().size() == libraryBefore - 1;
                    },
                    "fetch-land search");

            // The search pause surfaced (and auto-answered) through the picker.
            final JsonObject search = match.lastOffTabletopPrompt();
            assertNotNull(search, "the off-tabletop library-search prompt must surface; wire="
                    + match.tee.recent(8));
            assertEquals(kind(search), "SELECT_CARD");
            assertTrue(message(search).contains("Search the library"),
                    "the search prompt must announce the library search, got: " + message(search));
            assertEquals(minCount(search), 0, "choosing nothing must be legal");
            assertEquals(maxCount(search), 1, "exactly one card may be searched");
            assertTrue(hasCardCandidates(search),
                    "the search must offer the library's searchable basic lands");

            // The fetched basic land is on the battlefield, tapped; the fetch land
            // is in the graveyard and the library shrank by one.
            final int fetched = firstCardCandidate(search);
            assertEquals(match.card(fetched).getZone(), ZoneType.Battlefield,
                    "the searched basic land must be on the battlefield");
            assertTrue(match.card(fetched).isTapped(),
                    "the searched basic land must enter the battlefield tapped");
            assertEquals(match.card(terra).getZone(), ZoneType.Graveyard,
                    "the sacrificed fetch land must be in the graveyard");
            assertEquals(human.getLibrary().size(), libraryBefore - 1,
                    "the searched card must leave the library");

            final String outcome = match.concedeToOutcome("concede");
            assertTrue(outcome.contains("AllOpponentsLost"),
                    "expected a conceded outcome, got: " + outcome);
            assertEquals(match.tee.countUnitAction("Concede"), 1);
        }
    }

    /**
     * (4) Combat: a creature-dense human deck against a board-building AI. The
     * drive loop casts a creature every main, alpha strikes at the ATTACK
     * prompt, and stages-and-confirms (or passes) at the BLOCK prompt the AI's
     * attacks open. Phase skips suppress phase-stop confirms but not combat
     * decision prompts, so the skip-all seed still sees ATTACK/BLOCK, and the
     * decoded CombatView must carry attackers through the live overlay path.
     */
    @Test(timeOut = 300_000)
    public void liveMatchDrivesAttackAndBlockCombatOverTcp() throws Exception {
        try (final LiveMatch match = new LiveMatch(42L, COMBAT_DECK, CREATURE_AI_DECK, "You", "AI")) {
            final JsonObject mulligan = match.nextManualPrompt("mulligan");
            assertEquals(kind(mulligan), "MULLIGAN");
            match.ok();

            final JsonObject priority = match.nextManualPrompt("turn-1 priority");
            assertTrue(message(priority).startsWith("Priority:"),
                    "expected a priority prompt message, got: " + message(priority));
            match.seedSkipAllPhases();

            // The seed is control-plane and must not consume the still-pending
            // turn-1 priority stop: answer it now — cast a creature, else play a
            // land, else pass — exactly like the Sol Ring scenario does, or the
            // server keeps waiting on this yield and the drive loop below
            // deadlocks on its first read.
            playFromOpenPriority(match);

            final PlayerView human = match.human();
            assertNotNull(human, "the human PlayerView must decode from the snapshot");
            boolean sawAttack = false;
            boolean sawBlock = false;
            int guard = 0;
            while ((!sawAttack || !sawBlock) && guard++ < 400) {
                final JsonObject prompt = match.nextManualPrompt("combat drive");
                final String promptKind = kind(prompt);
                if ("ATTACK".equals(promptKind)) {
                    sawAttack = true;
                    if (hasCardCandidates(prompt)) {
                        match.alphaStrike();
                    } else {
                        match.ok();
                    }
                    continue;
                }
                if ("BLOCK".equals(promptKind)) {
                    sawBlock = true;
                    if (hasCardCandidates(prompt)) {
                        match.selectCardId(firstCardCandidate(prompt));
                    }
                    match.ok();
                    continue;
                }
                if ("SELECT_CARD".equals(promptKind) && optional(prompt) && minCount(prompt) == 0) {
                    // A main-priority stop: cast a creature, else drop a land,
                    // else pass priority (the Rust combat audit passes too).
                    playFromOpenPriority(match);
                    continue;
                }
                if ("SELECT_CARD".equals(promptKind)) {
                    // A mandatory selection (e.g. the cleanup discard).
                    if (hasCardCandidates(prompt)) {
                        match.selectCardId(firstCardCandidate(prompt));
                    } else {
                        match.ok();
                    }
                    continue;
                }
                if ("CONFIRM".equals(promptKind)) {
                    match.ok();
                    continue;
                }
                if ("PAY_MANA".equals(promptKind)) {
                    // A paused cast payment: Auto taps the minimum sources and casts.
                    match.ok();
                    continue;
                }
                throw new AssertionError("unexpected prompt in the combat drive: "
                        + promptKind + " " + message(prompt) + "; wire=" + match.tee.recent(8));
            }
            assertTrue(sawAttack, "expected an ATTACK prompt before the guard ran out");
            assertTrue(sawBlock, "expected a BLOCK prompt before the guard ran out");
            assertTrue(match.sawCombatAttackers,
                    "the decoded CombatView must carry the declared attackers");
            assertTrue(match.gameView().getTurn() >= 3,
                    "expected the game to reach at least turn 3, got " + match.gameView().getTurn());

            final String outcome = match.concedeToOutcome("concede");
            assertTrue(outcome.contains("AllOpponentsLost"),
                    "expected a conceded outcome, got: " + outcome);
        }
    }

    /**
     * (5) Attachments: mulligan to a hand holding the Faerie and its Aura, then
     * drive the match — play a Forest and cast the Faerie on turn 1, play another
     * Forest and cast the Aura on turn 2 — until the Aura resolves and
     * auto-attaches to the only legal host. The live decode must then show the
     * Aura's {@code EntityAttachedTo} reference pointing at the Faerie, the
     * Faerie's reverse {@code AttachedCards} collection naming the Aura, and the
     * Faerie's active {@code Keywords} carrying its printed Flying — the same
     * three attachment properties the Rust runtime audit asserts over this wire,
     * read back through the production tracker instead of a raw snapshot.
     */
    @Test(timeOut = 300_000)
    public void liveMatchAttachesAuraToCreatureOverTcp() throws Exception {
        try (final LiveMatch match = new LiveMatch(42L, ATTACH_DECK, PASSIVE_AI_DECK, "You", "AI")) {
            // Mulligan through the Cancel path until the hand holds both the host
            // and the Aura. Each Cancel reshuffles and redraws, then tucks a
            // growing number of cards to the bottom; the tuck re-offers the whole
            // hand for every pick, so the driver tracks its own picks and never
            // tucks a card the drive still needs.
            JsonObject prompt = match.nextManualPrompt("mulligan");
            assertEquals(kind(prompt), "MULLIGAN");
            final PlayerView human = match.human();
            assertNotNull(human, "the human PlayerView must decode from the snapshot");
            int mulligans = 0;
            while (findHandCardId(human, "Scryb Sprites") < 0 || findHandCardId(human, "Web") < 0) {
                assertTrue(mulligans < 6,
                        "the mulligan loop never found Scryb Sprites + Web; wire=" + match.tee.recent(8));
                match.cancel();
                mulligans++;
                final Set<Integer> tucked = new HashSet<>();
                JsonObject tuck = match.nextManualPrompt("mulligan tuck");
                while ("SELECT_CARD".equals(kind(tuck)) && message(tuck).startsWith("Return ")) {
                    final int tuckId = untuckedCardId(match, tucked);
                    tucked.add(tuckId);
                    match.selectCardId(tuckId);
                    tuck = match.nextManualPrompt("mulligan tuck");
                }
                assertEquals(kind(tuck), "MULLIGAN",
                        "the tuck sequence must return to the keep decision");
            }
            match.ok();

            final int faerieId = findHandCardId(human, "Scryb Sprites");
            final int auraId = findHandCardId(human, "Web");
            assertTrue(faerieId > 0, "expected Scryb Sprites in the kept hand");
            assertTrue(auraId > 0, "expected Web in the kept hand");

            final JsonObject priority = match.nextManualPrompt("turn-1 priority");
            assertTrue(message(priority).startsWith("Priority:"),
                    "expected a priority prompt message, got: " + message(priority));
            match.seedSkipAllPhases();

            // The seed is control-plane and must not consume the still-pending
            // turn-1 priority stop: answer it now, or the drive loop below
            // deadlocks on its first read.
            playAttachStop(match, faerieId, auraId);

            assertTrue(driveUntilAttached(match, faerieId, auraId),
                    "the Aura never attached to the Faerie before the guard ran out; wire="
                            + match.tee.recent(8));

            // The Aura is on the battlefield and its reverse reference names the
            // Faerie as the host it is attached to.
            final CardView aura = match.card(auraId);
            final CardView faerie = match.card(faerieId);
            assertEquals(aura.getZone(), ZoneType.Battlefield,
                    "the resolved Aura must be on the battlefield");
            assertEquals(faerie.getZone(), ZoneType.Battlefield,
                    "the resolved Faerie must be on the battlefield");
            final GameEntityView host = aura.getEntityAttachedTo();
            assertNotNull(host, "the Aura's EntityAttachedTo reference must decode");
            assertEquals(host.getId(), faerieId,
                    "the Aura must be attached to the Faerie");
            assertTrue(aura.getAttachedTo() == faerie,
                    "the Aura's CardView host must resolve through the tracker");

            // The Faerie names the Aura back through its AttachedCards collection.
            assertTrue(faerie.getAttachedCards().stream().anyMatch(c -> c.getId() == auraId),
                    "the Faerie's AttachedCards must name the Aura, got "
                            + faerie.getAttachedCards());

            // The Faerie's active keywords carry its printed Flying through the
            // KeywordCollectionView property the bridge decodes.
            final Object keywords = faerie.getProps().get(TrackableProperty.Keywords);
            assertNotNull(keywords, "the Faerie's Keywords property must decode");
            assertTrue(keywords instanceof KeywordCollectionView,
                    "Keywords must decode as a KeywordCollectionView, got "
                            + keywords.getClass().getName());
            assertTrue(((KeywordCollectionView) keywords).contains(Keyword.FLYING),
                    "the Faerie's decoded keywords must carry Flying, got " + keywords);

            final String outcome = match.concedeToOutcome("concede");
            assertTrue(outcome.contains("AllOpponentsLost"),
                    "expected a conceded outcome, got: " + outcome);
            assertEquals(match.tee.countUnitAction("Concede"), 1);
        }
    }

    /**
     * (6) Basic-land mana: tap an Island by hand to float {U}, roll the tap back
     * with {@code UndoLastAction} (the land untaps and the pool empties), then tap
     * again and spend the floating unit with {@code UseMana} — the source stays
     * tapped while the pool returns to zero. The same manual-tap flow the Rust
     * basic-land mana parity audit asserts over this wire.
     */
    @Test(timeOut = 300_000)
    public void liveMatchTapsUndoesAndSpendsManualManaOverTcp() throws Exception {
        try (final LiveMatch match = new LiveMatch(42L, MANA_DECK, PASSIVE_AI_DECK, "You", "AI")) {
            final JsonObject mulligan = match.nextManualPrompt("mulligan");
            assertEquals(kind(mulligan), "MULLIGAN");
            match.ok();

            final JsonObject priority = match.nextManualPrompt("turn-1 priority");
            assertTrue(message(priority).startsWith("Priority:"),
                    "expected a priority prompt message, got: " + message(priority));
            match.seedSkipAllPhases();

            final PlayerView human = match.human();
            assertNotNull(human, "the human PlayerView must decode from the snapshot");
            final int island = findHandCardId(human, "Island");
            assertTrue(island > 0, "expected an Island in the opening hand");
            match.selectCardId(island);
            driveToMain(match, "after-land");
            assertEquals(match.card(island).getZone(), ZoneType.Battlefield,
                    "the played land must be on the battlefield");
            assertFalse(match.card(island).isTapped(),
                    "the freshly played land must be untapped");

            // Tap by hand: a single-color source floats {U} straight into the pool.
            match.selectCardId(island);
            driveToMain(match, "after-tap");
            assertEquals(human.getMana((byte) ManaAtom.BLUE), 1,
                    "the manual tap must float one blue into the pool");
            assertTrue(match.card(island).isTapped(),
                    "the manually tapped land must be tapped");

            // Undo the tap: the pool empties and the land untaps again.
            match.undoLastAction();
            driveToMain(match, "after-undo");
            assertEquals(human.getMana((byte) ManaAtom.BLUE), 0,
                    "UndoLastAction must remove the floated mana");
            assertFalse(match.card(island).isTapped(),
                    "UndoLastAction must untap the reverted source");

            // Tap again and spend the floating unit: the pool empties while the
            // source stays tapped (spending mana never untaps its source).
            match.selectCardId(island);
            driveToMain(match, "re-tap");
            assertEquals(human.getMana((byte) ManaAtom.BLUE), 1,
                    "the re-tap must float one blue again");
            match.useMana((byte) ManaAtom.BLUE);
            // UseMana spends the floating unit and answers with a bare delta, then
            // goes quiet; re-offer the stop so the driver settles on it (parity's
            // act_quiet falls back to RequestResync for exactly this silence).
            match.requestResync();
            driveToMain(match, "after-use-mana");
            assertEquals(human.getMana((byte) ManaAtom.BLUE), 0,
                    "UseMana must spend the floating unit");
            assertTrue(match.card(island).isTapped(),
                    "spending floating mana must not untap the source");

            final String outcome = match.concedeToOutcome("concede");
            assertTrue(outcome.contains("AllOpponentsLost"),
                    "expected a conceded outcome, got: " + outcome);
            assertEquals(match.tee.countUnitAction("Concede"), 1);
            assertEquals(match.tee.countObjectAction("UseMana"), 1);
            assertEquals(match.tee.countUnitAction("UndoLastAction"), 1);
        }
    }

    /**
     * (7) Dual-land color choice: Sulfur Falls enters untapped over an Island
     * base, and tapping it by hand pauses on a {@code CHOOSE_COLOR} prompt that
     * names both of its colors. The bridge auto-answers through the scripted
     * picker (the second candidate, red) and sends the 1-based
     * {@code SelectAbility} index on the wire; the chosen color floats into the
     * pool and the land taps.
     */
    @Test(timeOut = 300_000)
    public void liveMatchChooseColorOnSulfurFallsTapOverTcp() throws Exception {
        // The tuck-based hunt cannot guarantee an Island in the kept hand: every
        // mulligan bottoms a card, and the dual's single copy can surface only on
        // the final tuck, leaving a one-card hand. Probe throwaway matches for a
        // seed whose OPENING hand holds both cards (the parity suite's probe_seed
        // pattern) and keep that hand directly.
        final long seed = probeOpeningSeed(DUAL_DECK, PASSIVE_AI_DECK, "Sulfur Falls", "Island");
        try (final LiveMatch match = new LiveMatch(seed, DUAL_DECK, PASSIVE_AI_DECK, "You", "AI")) {
            final JsonObject prompt = match.nextManualPrompt("mulligan");
            assertEquals(kind(prompt), "MULLIGAN");
            final PlayerView human = match.human();
            assertNotNull(human, "the human PlayerView must decode from the snapshot");
            match.ok();

            final JsonObject priority = match.nextManualPrompt("turn-1 priority");
            assertTrue(message(priority).startsWith("Priority:"),
                    "expected a priority prompt message, got: " + message(priority));
            match.seedSkipAllPhases();

            // Turn 1: play an Island — the source Sulfur Falls' enters-untapped
            // replacement reads.
            final int island = findHandCardId(human, "Island");
            assertTrue(island > 0, "expected an Island in the opening hand");
            match.selectCardId(island);
            settleOptionalStop(match, "after-island");
            assertEquals(match.card(island).getZone(), ZoneType.Battlefield,
                    "the played Island must be on the battlefield");

            // Pass the turn-1 stop and drive to turn 2, keeping the turn-2 stop.
            int guard = 0;
            match.ok();
            while (guard++ < 200) {
                final JsonObject stop = match.nextManualPrompt("drive to turn 2");
                if (match.gameView().getTurn() >= 2) {
                    break;
                }
                if ("SELECT_CARD".equals(kind(stop)) && !optional(stop) && hasCardCandidates(stop)) {
                    match.selectCardId(firstCardCandidate(stop));
                } else {
                    match.ok();
                }
            }
            assertTrue(match.gameView().getTurn() >= 2,
                    "the game never reached turn 2; wire=" + match.tee.recent(8));

            // Turn 2: play Sulfur Falls — it enters untapped over the Island.
            final int falls = findHandCardId(human, "Sulfur Falls");
            assertTrue(falls > 0, "expected Sulfur Falls in the kept hand");
            match.selectCardId(falls);
            settleOptionalStop(match, "after-falls");
            assertEquals(match.card(falls).getZone(), ZoneType.Battlefield,
                    "the played dual land must be on the battlefield");
            assertFalse(match.card(falls).isTapped(),
                    "Sulfur Falls must enter untapped over an Island");

            // Tap it: the multi-color source pauses on CHOOSE_COLOR. The scripted
            // picker answers the second offered color (red) and the bridge sends
            // the 1-based SelectAbility index on the wire.
            match.scriptChoice(1);
            match.selectCardId(falls);
            settleOptionalStop(match, "after-falls-tap");
            final JsonObject choice = match.lastChooseColorPrompt();
            assertNotNull(choice, "the CHOOSE_COLOR pause must surface; wire=" + match.tee.recent(8));
            assertTrue(message(choice).contains("color"),
                    "the choose-color prompt must announce a color choice, got: " + message(choice));
            final List<String> colors = stringCandidates(choice);
            assertTrue(colors.contains("blue") && colors.contains("red"),
                    "the prompt must name both of the land's colors, got: " + colors);
            assertEquals(colors.get(1), "red",
                    "the scripted picker must answer the second offered color");
            assertEquals(human.getMana((byte) ManaAtom.RED), 1,
                    "the chosen color must float into the pool");
            assertEquals(human.getMana((byte) ManaAtom.BLUE), 0,
                    "the unchosen color must not float");
            assertTrue(match.card(falls).isTapped(),
                    "the tapped dual land must stay tapped");
            assertTrue(match.tee.sawActionContaining("SelectAbility"),
                    "the color answer must go out as a SelectAbility; wire=" + match.tee.recent(8));

            final String outcome = match.concedeToOutcome("concede");
            assertTrue(outcome.contains("AllOpponentsLost"),
                    "expected a conceded outcome, got: " + outcome);
            assertEquals(match.tee.countUnitAction("Concede"), 1);
        }
    }

    /**
     * (8) Attack staging: cast the hasted Uktabi Drake over a Forest, pass the
     * main to open the declare-attackers prompt, and click the Drake to stage
     * the attack without declaring it. The live {@code CombatView} then renders a
     * band naming the attacker and the AI player as its defender, and the card
     * reads attacking and tapped (no vigilance preview). Cancel recalls the
     * staged band, and the alpha strike confirms the declaration so the unblocked
     * 2/1 hits the AI for 2.
     */
    @Test(timeOut = 300_000)
    public void liveMatchStagesAttackThenAlphaStrikesOverTcp() throws Exception {
        try (final LiveMatch match = new LiveMatch(42L, DRAKE_DECK, PASSIVE_AI_DECK, "You", "AI")) {
            // Mulligan through the Cancel path until the hand holds an Uktabi Drake
            // and a Forest; the tuck never takes either card being hunted.
            JsonObject prompt = match.nextManualPrompt("mulligan");
            assertEquals(kind(prompt), "MULLIGAN");
            final PlayerView human = match.human();
            assertNotNull(human, "the human PlayerView must decode from the snapshot");
            int mulligans = 0;
            while (findHandCardId(human, "Uktabi Drake") < 0 || findHandCardId(human, "Forest") < 0) {
                assertTrue(mulligans < 10,
                        "the mulligan loop never found Uktabi Drake + Forest; wire=" + match.tee.recent(8));
                match.cancel();
                mulligans++;
                final Set<Integer> tucked = new HashSet<>();
                JsonObject tuck = match.nextManualPrompt("mulligan tuck");
                while ("SELECT_CARD".equals(kind(tuck)) && message(tuck).startsWith("Return ")) {
                    final int tuckId = untuckedCardId(match, tucked, "Uktabi Drake", "Forest");
                    tucked.add(tuckId);
                    match.selectCardId(tuckId);
                    tuck = match.nextManualPrompt("mulligan tuck");
                }
                assertEquals(kind(tuck), "MULLIGAN",
                        "the tuck sequence must return to the keep decision");
            }
            match.ok();

            final JsonObject priority = match.nextManualPrompt("turn-1 priority");
            assertTrue(message(priority).startsWith("Priority:"),
                    "expected a priority prompt message, got: " + message(priority));
            match.seedSkipAllPhases();

            // Turn 1: drop the Forest, then cast the hasted Drake over it.
            final int forest = findHandCardId(human, "Forest");
            final int drake = findHandCardId(human, "Uktabi Drake");
            assertTrue(forest > 0, "expected a Forest in the kept hand");
            assertTrue(drake > 0, "expected an Uktabi Drake in the kept hand");
            match.selectCardId(forest);
            settleOptionalStop(match, "after-forest");
            assertEquals(match.card(forest).getZone(), ZoneType.Battlefield,
                    "the played forest must be on the battlefield");

            match.selectCardId(drake);
            // The cast pauses for interactive payment: Auto taps the Forest as
            // part of the {G} cost, then the stack window confirms the cast.
            final JsonObject payment = match.nextManualPrompt("drake payment");
            assertEquals(kind(payment), "PAY_MANA");
            assertEquals(message(payment), "Pay {G} for Uktabi Drake");
            assertTrue(hasCardCandidates(payment),
                    "the payment must offer the untapped forest as a source");
            assertEquals(stringCandidates(payment), List.of("Auto", "Cancel"));
            match.ok();
            final JsonObject castConfirm = match.nextManualPrompt("drake cast confirm");
            assertEquals(kind(castConfirm), "CONFIRM");
            assertTrue(message(castConfirm).contains("Stack:"),
                    "the cast window must report the stack, got: " + message(castConfirm));
            match.ok();

            // driveToMain, not settleOptionalStop: with the forest auto-tapped and
            // no instants in hand, the post-resolve main stop carries no clickable
            // candidates and the engine emits it as a CONFIRM-kind prompt — the
            // kind-based loop would answer it and pass priority past the main phase.
            driveToMain(match, "after-drake-resolves");
            assertEquals(match.card(drake).getZone(), ZoneType.Battlefield,
                    "the resolved Drake must be on the battlefield");
            assertTrue(match.card(forest).isTapped(),
                    "the engine must auto-tap the forest as part of the Drake's cost");

            // Pass the post-resolve main stop to open the declare-attackers
            // prompt; the hasted Drake is offered as an attack candidate.
            match.ok();
            JsonObject attack = null;
            int guard = 0;
            while (guard++ < 100) {
                final JsonObject stop = match.nextManualPrompt("drive to attack");
                if ("ATTACK".equals(kind(stop))) {
                    attack = stop;
                    break;
                }
                if ("SELECT_CARD".equals(kind(stop)) && !optional(stop) && hasCardCandidates(stop)) {
                    match.selectCardId(firstCardCandidate(stop));
                } else {
                    match.ok();
                }
            }
            assertNotNull(attack, "the declare-attackers prompt never opened; wire=" + match.tee.recent(8));
            assertTrue(hasCardCandidates(attack),
                    "the attack prompt must offer a ready creature, got: " + message(attack));
            boolean drakeOffered = false;
            for (final CardView candidate : match.promptCards()) {
                if (candidate.getId() == drake) {
                    drakeOffered = true;
                }
            }
            assertTrue(drakeOffered,
                    "the hasted Drake must be an attack candidate; wire=" + match.tee.recent(8));

            // Clicking the Drake stages the attack without declaring it: the live
            // CombatView renders a band naming the AI player as the defender.
            match.selectCardId(drake);
            final JsonObject reoffered = match.nextManualPrompt("after staging");
            assertEquals(kind(reoffered), "ATTACK",
                    "the staging click must re-offer the attack prompt, got: " + kind(reoffered));
            final CombatView combat = match.gameView().getCombat();
            assertNotNull(combat, "the staged attack must decode a CombatView");
            assertEquals(combat.getNumAttackers(), 1,
                    "the staged Drake must render exactly one attack band");
            assertTrue(combat.isAttacking(match.card(drake)),
                    "the CombatView must name the Drake as the staged attacker");
            final GameEntityView defender = combat.getDefender(match.card(drake));
            assertNotNull(defender, "the staged band must name a defender");
            assertEquals(defender.getId(), 1, "the staged defender must be the AI seat");
            assertTrue(match.card(drake).isAttacking(),
                    "the staged Drake must read attacking on the card view");
            assertTrue(match.card(drake).isTapped(),
                    "the staged Drake must preview tapped (it has no vigilance)");
            assertTrue(match.sawCombatAttackers,
                    "the live overlay must see the staged attack band");

            // Cancel recalls the staged band: the Drake reads neither attacking nor tapped.
            match.cancel();
            final JsonObject recalled = match.nextManualPrompt("after recall");
            assertEquals(kind(recalled), "ATTACK",
                    "the recall must re-offer the attack prompt, got: " + kind(recalled));
            final CombatView cleared = match.gameView().getCombat();
            assertTrue(cleared == null || cleared.getNumAttackers() == 0,
                    "the recall must clear the staged band");
            assertFalse(match.card(drake).isAttacking(),
                    "the recalled Drake must not read attacking");
            assertFalse(match.card(drake).isTapped(),
                    "the recalled Drake must untap (the staging preview is reverted)");

            // The alpha strike stages every ready creature and confirms: the
            // unblocked 2/1 hits the AI for 2 (40 -> 38).
            match.alphaStrike();
            match.pumpUntil(() -> match.ai().getLife() == 38, "alpha strike damage");
            assertEquals(match.ai().getLife(), 38,
                    "the unblocked Drake must hit the AI for 2");

            final String outcome = match.concedeToOutcome("concede");
            assertTrue(outcome.contains("AllOpponentsLost"),
                    "expected a conceded outcome, got: " + outcome);
            assertEquals(match.tee.countUnitAction("Concede"), 1);
        }
    }

    /**
     * (9) Any-target removal: cast Lightning Bolt ({R}) at a creature the AI
     * built. The target pause is a {@code SELECT_PLAYER} prompt that also carries
     * the creature candidates, and clicking the creature (a {@code SelectCard},
     * not a {@code SelectPlayer}) locks the target — the any-target wire shape
     * Swing must render so the human can click either kind of target. The Bolt
     * resolves and the 3 damage kills the 2/2 bear.
     */
    @Test(timeOut = 300_000)
    public void liveMatchCastsLightningBoltAtCreatureTargetOverTcp() throws Exception {
        try (final LiveMatch match = new LiveMatch(42L, BOLT_DECK, CREATURE_AI_DECK, "You", "AI")) {
            // Mulligan through the Cancel path until the hand holds a Lightning Bolt
            // and a Mountain; the tuck never takes either card being hunted.
            JsonObject prompt = match.nextManualPrompt("mulligan");
            assertEquals(kind(prompt), "MULLIGAN");
            final PlayerView human = match.human();
            assertNotNull(human, "the human PlayerView must decode from the snapshot");
            int mulligans = 0;
            while (findHandCardId(human, "Lightning Bolt") < 0 || findHandCardId(human, "Mountain") < 0) {
                assertTrue(mulligans < 10,
                        "the mulligan loop never found Lightning Bolt + Mountain; wire=" + match.tee.recent(8));
                match.cancel();
                mulligans++;
                final Set<Integer> tucked = new HashSet<>();
                JsonObject tuck = match.nextManualPrompt("mulligan tuck");
                while ("SELECT_CARD".equals(kind(tuck)) && message(tuck).startsWith("Return ")) {
                    final int tuckId = untuckedCardId(match, tucked, "Lightning Bolt", "Mountain");
                    tucked.add(tuckId);
                    match.selectCardId(tuckId);
                    tuck = match.nextManualPrompt("mulligan tuck");
                }
                assertEquals(kind(tuck), "MULLIGAN",
                        "the tuck sequence must return to the keep decision");
            }
            match.ok();

            final JsonObject priority = match.nextManualPrompt("turn-1 priority");
            assertTrue(message(priority).startsWith("Priority:"),
                    "expected a priority prompt message, got: " + message(priority));
            match.seedSkipAllPhases();

            // Turn 1: drop the Mountain — the Bolt's {R} source, which stays
            // untapped until the cast spends it.
            final int mountain = findHandCardId(human, "Mountain");
            assertTrue(mountain > 0, "expected a Mountain in the kept hand");
            match.selectCardId(mountain);
            settleOptionalStop(match, "after-mountain");
            assertEquals(match.card(mountain).getZone(), ZoneType.Battlefield,
                    "the played mountain must be on the battlefield");

            // Turn 1: the AI has no creature to remove yet, so pass the post-land
            // stop and let the drive loop take over from the AI's turn.
            match.ok();

            // Drive: pass the stops until the AI builds a creature, then cast the
            // Bolt and lock the creature target from the SELECT_PLAYER prompt's
            // card channel.
            int boltId = -1;
            int bearId = -1;
            int guard = 0;
            boolean boltResolved = false;
            while (!boltResolved && guard++ < 400) {
                if (bearId > 0) {
                    final CardView target = match.card(bearId);
                    if (target != null && target.getZone() == ZoneType.Graveyard) {
                        boltResolved = true;
                        break;
                    }
                }
                final JsonObject stop = match.nextManualPrompt("bolt drive");
                final String promptKind = kind(stop);
                if ("SELECT_PLAYER".equals(promptKind)) {
                    // Any target: click the creature candidate (a SelectCard), not
                    // the player — the card channel of the any-target prompt.
                    final int target = firstCardCandidate(stop);
                    final CardView targetCard = match.card(target);
                    assertNotNull(targetCard, "the any-target candidate must decode");
                    assertTrue(isCreature(targetCard),
                            "the any-target prompt must offer creature candidates, got: " + message(stop));
                    bearId = target;
                    match.selectCardId(target);
                    continue;
                }
                if ("CONFIRM".equals(promptKind)) {
                    match.ok();
                    continue;
                }
                if ("SELECT_CARD".equals(promptKind) && optional(stop) && minCount(stop) == 0) {
                    // A main-priority stop: cast the Bolt once the AI has a creature
                    // and the Bolt is offered, else pass priority.
                    final int bolt = findHandCardId(human, "Lightning Bolt");
                    boolean boltOffered = false;
                    for (final CardView candidate : match.promptCards()) {
                        if (candidate.getId() == bolt) {
                            boltOffered = true;
                        }
                    }
                    if (match.aiHasCreature() && boltOffered) {
                        boltId = bolt;
                        match.selectCardId(bolt);
                    } else {
                        match.ok();
                    }
                    continue;
                }
                if ("SELECT_CARD".equals(promptKind)) {
                    if (hasCardCandidates(stop)) {
                        match.selectCardId(firstCardCandidate(stop));
                    } else {
                        match.ok();
                    }
                    continue;
                }
                // ATTACK / BLOCK and any other decision: pass (no creatures of our
                // own to attack with, and the drive only needs the Bolt to resolve).
                match.ok();
            }
            assertTrue(boltId > 0, "the Bolt was never cast; wire=" + match.tee.recent(8));
            assertTrue(bearId > 0, "the any-target prompt never offered a creature; wire="
                    + match.tee.recent(8));
            assertTrue(boltResolved, "the Bolt never resolved before the guard ran out; wire="
                    + match.tee.recent(8));
            assertEquals(match.card(bearId).getZone(), ZoneType.Graveyard,
                    "the 3-damage Bolt must kill the 2/2 bear");
            assertEquals(match.card(boltId).getZone(), ZoneType.Graveyard,
                    "the resolved instant must be in the graveyard");

            final String outcome = match.concedeToOutcome("concede");
            assertTrue(outcome.contains("AllOpponentsLost"),
                    "expected a conceded outcome, got: " + outcome);
            assertEquals(match.tee.countUnitAction("Concede"), 1);
        }
    }

    /**
     * (10) AI-first turn leaves its land untapped: with both seats on the passive
     * Plains deck, the probe finds a seed where the AI (seat 1) is the active seat
     * at the mulligan. Keeping begins the match — the AI's turn 1 runs
     * server-side (it drops one Plains and casts nothing), so driving to the
     * human's Main leaves the AI with exactly one battlefield land that never
     * entered tapped and was never tapped for mana it has no use for, while the
     * human — attacked by nothing — sits at full life.
     */
    @Test(timeOut = 300_000)
    public void liveMatchKeepsAiFirstTurnLandUntappedOverTcp() throws Exception {
        final long seed = probeSeatOpeningSeed(PASSIVE_AI_DECK, PASSIVE_AI_DECK, false);
        try (final LiveMatch match = new LiveMatch(seed, PASSIVE_AI_DECK, PASSIVE_AI_DECK, "You", "AI")) {
            final JsonObject mulligan = match.nextManualPrompt("mulligan");
            assertEquals(kind(mulligan), "MULLIGAN",
                    "the game opens on the mulligan decision");
            // Keeping begins the match: the AI's turn 1 runs automatically (it
            // plays one Plains and casts nothing), so driving to the human's Main
            // settles the AI's idle turn-1 land.
            match.ok();
            final JsonObject current = driveToMain(match, "ai-first");
            assertTrue(message(current).startsWith("Priority:"),
                    "expected a priority stop, got: " + kind(current) + " " + message(current));

            final PlayerView ai = match.ai();
            assertNotNull(ai, "the AI PlayerView must decode from the snapshot");
            final List<CardView> aiLand = new ArrayList<>();
            ai.getBattlefield().forEach(aiLand::add);
            assertEquals(aiLand.size(), 1,
                    "the AI played exactly one land on turn 1: " + aiLand);
            assertEquals(aiLand.get(0).getName(), "Plains",
                    "the AI's turn-1 land is a Plains");
            assertFalse(aiLand.get(0).isTapped(),
                    "the AI's idle turn-1 Plains stays untapped");
            assertEquals(match.human().getLife(), 40,
                    "the AI attacked with nothing, the human is at full life");

            final String outcome = match.concedeToOutcome("concede");
            assertTrue(outcome.contains("AllOpponentsLost"),
                    "expected a conceded outcome, got: " + outcome);
            assertEquals(match.tee.countUnitAction("Concede"), 1);
        }
    }

    /**
     * (11) Free first mulligan: the human-first opening offers the keep decision
     * carrying the "Your first mulligan is free" note. Cancel takes the free
     * mulligan — a full seven-card redrawn hand with no tuck prompt — and the
     * re-offered decision drops the note (a second mulligan would tuck). Keeping
     * then begins the human's turn-1 Main.
     */
    @Test(timeOut = 300_000)
    public void liveMatchTakesFreeFirstMulliganOverTcp() throws Exception {
        final long seed = probeSeatOpeningSeed(PASSIVE_AI_DECK, PASSIVE_AI_DECK, true);
        try (final LiveMatch match = new LiveMatch(seed, PASSIVE_AI_DECK, PASSIVE_AI_DECK, "You", "AI")) {
            final JsonObject prompt = match.nextManualPrompt("mulligan");
            assertEquals(kind(prompt), "MULLIGAN",
                    "the game opens on the mulligan decision");
            final String opening = message(prompt);
            assertTrue(opening.contains("you are going first"),
                    "the human is the active seat, got: " + opening);
            assertTrue(opening.contains("first mulligan is free"),
                    "the first mulligan is free, got: " + opening);
            assertTrue(opening.contains("Do you want to keep your hand"),
                    "the keep question, got: " + opening);

            // Cancel takes the free mulligan: a full seven-card hand, no tuck, and
            // the re-offered decision drops the "free" note.
            match.cancel();
            final JsonObject reoffered = match.nextManualPrompt("free mulligan reoffer");
            assertEquals(kind(reoffered), "MULLIGAN",
                    "still deciding after the free mulligan");
            assertFalse(message(reoffered).contains("free"),
                    "the second mulligan is no longer free, got: " + message(reoffered));
            assertEquals(handCards(match.human()).size(), 7,
                    "the free mulligan redraws a full seven-card hand");

            match.ok();
            final JsonObject current = driveToMain(match, "free-mulligan");
            assertTrue(message(current).startsWith("Priority:"),
                    "keeping began the human's turn-1 Main, got: " + kind(current)
                            + " " + message(current));

            final String outcome = match.concedeToOutcome("concede");
            assertTrue(outcome.contains("AllOpponentsLost"),
                    "expected a conceded outcome, got: " + outcome);
            assertEquals(match.tee.countUnitAction("Concede"), 1);
        }
    }

    /**
     * (12) Pass-priority undo depth: each manual land tap of the priority window
     * deepens {@code undoCount} (0 → 1 → 2) while {@code UndoLastAction} rewinds
     * only the newest tap (2 → 1) — returning its floated unit and untapping its
     * source while the earlier tap stays spent. Playing a land never records a tap,
     * so the window is fresh on each turn. The parity suite's two-Island manual-tap
     * undo flow over the live wire, on a probed human-first seed so the turn counter
     * advances cleanly to the human's second turn.
     */
    @Test(timeOut = 300_000)
    public void liveMatchTracksPassPriorityUndoDepthOverTcp() throws Exception {
        // Two taps need two untapped Islands, i.e. two turns (one land per turn).
        final long seed = probeSeatOpeningSeed(MANA_DECK, PASSIVE_AI_DECK, true, "Island");
        try (final LiveMatch match = new LiveMatch(seed, MANA_DECK, PASSIVE_AI_DECK, "You", "AI")) {
            final JsonObject mulligan = match.nextManualPrompt("mulligan");
            assertEquals(kind(mulligan), "MULLIGAN");
            match.ok();

            final JsonObject priority = match.nextManualPrompt("turn-1 priority");
            assertTrue(message(priority).startsWith("Priority:"),
                    "expected a priority prompt message, got: " + message(priority));
            match.seedSkipAllPhases();

            final PlayerView human = match.human();
            assertNotNull(human, "the human PlayerView must decode from the snapshot");

            // Turn 1: play the first Island — playing a land records no tap.
            final int first = findHandCardId(human, "Island");
            assertTrue(first > 0, "expected an Island in the opening hand");
            match.selectCardId(first);
            JsonObject current = driveToMain(match, "after-land-1");
            assertEquals(match.card(first).getZone(), ZoneType.Battlefield,
                    "the first Island must be on the battlefield");
            assertEquals(undoCount(current), 0, "playing a land records no taps");

            // Pass the turn-1 stop and drive to turn 2 — the second land needs its
            // own turn — keeping the turn-2 stop.
            int guard = 0;
            match.ok();
            while (guard++ < 200) {
                final JsonObject stop = match.nextManualPrompt("drive to turn 2");
                if (match.gameView().getTurn() >= 2) {
                    break;
                }
                if ("SELECT_CARD".equals(kind(stop)) && !optional(stop) && hasCardCandidates(stop)) {
                    match.selectCardId(firstCardCandidate(stop));
                } else {
                    match.ok();
                }
            }
            assertTrue(match.gameView().getTurn() >= 2,
                    "the game never reached turn 2; wire=" + match.tee.recent(8));

            // Turn 2: play a second Island, distinct from the first.
            final int second = findHandCardId(human, "Island");
            assertTrue(second > 0, "expected a second Island after the draw");
            assertTrue(second != first, "the second Island is a different card");
            match.selectCardId(second);
            current = driveToMain(match, "after-land-2");
            assertEquals(undoCount(current), 0, "playing the second land still records no taps");

            // Tap the first Island: the window deepens to one, floating {U}.
            match.selectCardId(first);
            current = driveToMain(match, "after-tap-1");
            assertEquals(undoCount(current), 1, "the first manual tap deepens the window");
            assertEquals(human.getMana((byte) ManaAtom.BLUE), 1, "the first tap floats one blue");
            assertTrue(match.card(first).isTapped(), "the first tapped Island is tapped");

            // Tap the second Island: the window deepens to two, floating another {U}.
            match.selectCardId(second);
            current = driveToMain(match, "after-tap-2");
            assertEquals(undoCount(current), 2, "the second manual tap deepens the window");
            assertEquals(human.getMana((byte) ManaAtom.BLUE), 2, "the second tap floats another blue");
            assertTrue(match.card(second).isTapped(), "the second tapped Island is tapped");

            // Undo rewinds only the newest tap: the second Island untaps and its unit
            // returns to the pool, while the first tap stays spent.
            match.undoLastAction();
            current = driveToMain(match, "after-undo");
            assertEquals(undoCount(current), 1, "UndoLastAction rewinds the newest tap");
            assertEquals(human.getMana((byte) ManaAtom.BLUE), 1,
                    "UndoLastAction returns the newest floated unit");
            assertFalse(match.card(second).isTapped(), "UndoLastAction untaps the rewound source");
            assertTrue(match.card(first).isTapped(), "the earlier tap stays spent after one undo");

            final String outcome = match.concedeToOutcome("concede");
            assertTrue(outcome.contains("AllOpponentsLost"),
                    "expected a conceded outcome, got: " + outcome);
            assertEquals(match.tee.countUnitAction("Concede"), 1);
            assertEquals(match.tee.countUnitAction("UndoLastAction"), 1);
        }
    }

    /**
     * (13) Multi-colour commander cast from the command zone over a blue-black
     * base: once five untapped basics are up, {@code Captain N'ghathrod} is
     * offered as a cast candidate and clicking it opens the interactive
     * {@code PAY_MANA} pause at the full quoted cost; a hand-tapped Island
     * shrinks the remaining cost to {@code {3}{B}} while floating one blue,
     * {@code Cancel} rolls the whole payment back (empty pool, untapped source,
     * commander still in the command zone), and a re-click answered with
     * {@code Auto} puts the commander on the stack and resolves it onto the
     * battlefield with the passive AI untouched at 40. The parity suite's
     * {@code multicolor_commander_cast_from_command_zone_over_tcp} and
     * {@code interactive_pay_mana_mode_over_tcp} flows over the live wire, on a
     * probed human-first seed.
     */
    @Test(timeOut = 300_000)
    public void liveMatchCastsMulticolorCommanderFromCommandZoneOverTcp() throws Exception {
        final long seed = probeSeatOpeningSeed(COMMANDER_DECK, PASSIVE_AI_DECK, true,
                "Island", "Swamp");
        try (final LiveMatch match = new LiveMatch(seed, COMMANDER_DECK, PASSIVE_AI_DECK, "You", "AI")) {
            final JsonObject mulligan = match.nextManualPrompt("mulligan");
            assertEquals(kind(mulligan), "MULLIGAN");
            match.ok();

            final JsonObject priority = match.nextManualPrompt("turn-1 priority");
            assertTrue(message(priority).startsWith("Priority:"),
                    "expected a priority prompt message, got: " + message(priority));
            match.seedSkipAllPhases();

            final PlayerView human = match.human();
            assertNotNull(human, "the human PlayerView must decode from the snapshot");

            // Wait until five untapped basics (one blue, one black, three generic)
            // can pay {3}{U}{B}.
            final JsonObject payable = waitUntilPayable(match, priority,
                    new int[]{ManaAtom.BLUE, ManaAtom.BLACK}, 3, "commander-cast");

            final int commanderId = findCardIdIn(human.getCommand(), "Captain N'ghathrod");
            assertTrue(commanderId > 0, "the commander must decode in the command zone");
            assertTrue(inZone(human, ZoneType.Command, commanderId),
                    "the commander is still in the command zone before the cast");
            assertTrue(cardCandidateIds(payable).contains(commanderId),
                    "a payable commander is offered as a cast candidate; prompt=" + payable);

            // Clicking it opens the interactive payment at the full quoted cost.
            match.selectCardId(commanderId);
            final JsonObject paying = match.nextManualPrompt("commander payment");
            assertEquals(kind(paying), "PAY_MANA", "clicking the commander pauses for payment");
            assertEquals(message(paying), "Pay {3}{U}{B} for Captain N'ghathrod",
                    "the payment opens at the full quoted cost");
            assertEquals(stringCandidates(paying), List.of("Auto", "Cancel"),
                    "the payment offers the Auto / Cancel string candidates");

            // A hand tap: the Island floats one blue and the cost shrinks.
            final int islandId = findUntappedBasicId(match, "Island");
            assertTrue(islandId > 0, "expected an untapped Island to tap by hand");
            match.selectCardId(islandId);
            final JsonObject tapped = match.nextManualPrompt("commander tap");
            assertEquals(kind(tapped), "PAY_MANA", "the manual tap stays inside the payment");
            assertEquals(message(tapped), "Pay {3}{B} for Captain N'ghathrod",
                    "the floated blue closes the blue slot");
            assertEquals(human.getMana((byte) ManaAtom.BLUE), 1, "the hand tap floats one blue");
            assertTrue(match.card(islandId).isTapped(), "the hand-tapped Island is tapped");

            // Cancel rolls the payment back completely.
            match.cancel();
            final JsonObject rolled = driveToMain(match, "after-cancel-rollback");
            assertEquals(human.getMana((byte) ManaAtom.BLUE), 0, "Cancel empties the pool");
            assertFalse(match.card(islandId).isTapped(), "Cancel untaps the hand-tapped Island");
            assertTrue(inZone(human, ZoneType.Command, commanderId),
                    "Cancel leaves the commander uncast in the command zone");
            assertTrue(message(rolled).startsWith("Priority:"),
                    "the rollback lands on a priority stop, got: " + message(rolled));

            // Re-open the payment and let Auto cast: the commander is on the stack
            // behind the human's response window.
            match.selectCardId(commanderId);
            final JsonObject reopened = match.nextManualPrompt("commander payment reopened");
            assertEquals(kind(reopened), "PAY_MANA", "re-clicking the commander reopens the payment");
            assertTrue(message(reopened).contains("Captain N'ghathrod"),
                    "the reopened payment names the commander, got: " + message(reopened));
            match.ok();
            match.nextManualPrompt("commander cast window");
            assertTrue(stackIds(match).contains(commanderId),
                    "Auto casts the commander onto the stack; wire=" + match.tee.recent(8));

            match.ok();
            driveToMain(match, "after-commander-resolves");
            assertEquals(match.card(commanderId).getZone(), ZoneType.Battlefield,
                    "the commander resolves onto the battlefield");
            assertFalse(inZone(human, ZoneType.Command, commanderId),
                    "the commander leaves the command zone");
            assertEquals(match.ai().getLife(), 40, "the passive AI is untouched");

            final String outcome = match.concedeToOutcome("concede");
            assertTrue(outcome.contains("AllOpponentsLost"),
                    "expected a conceded outcome, got: " + outcome);
            assertEquals(match.tee.countUnitAction("Concede"), 1);
        }
    }

    /**
     * (14) Declare Blockers staging, recall and confirm over the live wire: over
     * the blockers decks the human casts both Grizzly Bears and lets the AI's
     * single-attack turns through until two bears declare. The engine's first
     * blocker click names the auto-selected attacker, a staged pair shows up in
     * the live {@code CombatView} bands and in the card's {@code Blocking}
     * property, re-clicking the pair recalls it, switching attacker re-points the
     * prompt's message, and {@code Cancel} (Java {@code InputBlock}'s "Call Back")
     * drops the named attacker and empties every band. Confirming the re-staged
     * pairs trades both 2/2s with no combat damage reaching the human. The parity
     * suite's {@code blockers_two_attackers},
     * {@code declare_blockers_initial_pick_and_confirm_over_tcp} and
     * {@code declare_blockers_reassignment_and_recall_over_tcp} flows over the
     * live wire, on a probed human-first seed.
     */
    @Test(timeOut = 300_000)
    public void liveMatchStagesAndRecallsBlockersOverTcp() throws Exception {
        final long seed = probeSeatOpeningSeed(BLOCK_HUMAN_DECK, BLOCK_AI_DECK, true,
                Map.of("Grizzly Bears", 2));
        try (final LiveMatch match =
                     new LiveMatch(seed, BLOCK_HUMAN_DECK, BLOCK_AI_DECK, "You", "AI")) {
            final JsonObject mulligan = match.nextManualPrompt("mulligan");
            assertEquals(kind(mulligan), "MULLIGAN");
            match.ok();

            final JsonObject priority = match.nextManualPrompt("turn-1 priority");
            assertTrue(message(priority).startsWith("Priority:"),
                    "expected a priority prompt message, got: " + message(priority));
            match.seedSkipAllPhases();

            final PlayerView human = match.human();
            final PlayerView ai = match.ai();
            assertNotNull(human, "the human PlayerView must decode from the snapshot");
            assertNotNull(ai, "the AI PlayerView must decode from the snapshot");

            // Cast both bears over the forest base: {1}{G} is payable from two
            // untapped forests, and Auto completes each payment.
            JsonObject current = priority;
            for (int cast = 1; cast <= 2; cast++) {
                current = waitUntilPayable(match, current, new int[]{ManaAtom.GREEN}, 1,
                        "bear-cast");
                final int bearId = findHandCardId(human, "Grizzly Bears");
                assertTrue(bearId > 0, "expected a Grizzly Bears in hand for cast " + cast);
                match.selectCardId(bearId);
                final JsonObject paying = match.nextManualPrompt("bear " + cast + " payment");
                assertEquals(kind(paying), "PAY_MANA", "the bear cast pauses for payment");
                assertTrue(message(paying).contains("Grizzly Bears"),
                        "the payment names the bear, got: " + message(paying));
                match.ok();
                match.nextManualPrompt("bear " + cast + " cast window");
                assertTrue(stackIds(match).contains(bearId),
                        "the bear is on the stack; wire=" + match.tee.recent(8));
                match.ok();
                current = driveToMain(match, "after-bear-" + cast);
                assertEquals(match.card(bearId).getZone(), ZoneType.Battlefield,
                        "the Grizzly Bears of cast " + cast + " resolved onto the battlefield");
            }

            // Let the AI's single-attack turns through until two bears declare.
            final JsonObject block = driveToBlockWith(match, 2, "blockers");
            assertEquals(kind(block), "BLOCK", "the prompt is the declare-blockers step");
            final List<Integer> candidates = cardCandidateIds(block);
            assertEquals(candidates.size(), 4,
                    "the candidates are the two attackers then the human's two bears: "
                            + candidates);
            final int a1 = candidates.get(0);
            final int a2 = candidates.get(1);
            final int bear0 = candidates.get(2);
            final int bear1 = candidates.get(3);
            assertEquals(match.card(a1).getName(), "Grizzly Bears", "the first attacker is a bear");
            assertEquals(match.card(a2).getName(), "Grizzly Bears", "the second attacker is a bear");
            assertTrue(inZone(ai, ZoneType.Battlefield, a1) && inZone(ai, ZoneType.Battlefield, a2),
                    "both attackers are the AI's bears");
            assertEquals(match.card(bear0).getName(), "Grizzly Bears", "the first blocker is a bear");
            assertEquals(match.card(bear1).getName(), "Grizzly Bears", "the second blocker is a bear");
            assertTrue(inZone(human, ZoneType.Battlefield, bear0)
                            && inZone(human, ZoneType.Battlefield, bear1),
                    "both blockers are the human's bears");
            assertEquals(message(block),
                    "Select creatures to block Grizzly Bears (" + a1 + ")"
                            + "  or select another attacker to declare blockers for.",
                    "the prompt names the auto-selected first attacker");
            assertEquals(stagedBlockerIds(match, a1), List.of(), "nothing is staged on a1 yet");
            assertEquals(stagedBlockerIds(match, a2), List.of(), "nothing is staged on a2 yet");
            assertFalse(match.card(bear0).isBlocking(), "bear0 is not blocking before staging");
            assertFalse(match.card(bear1).isBlocking(), "bear1 is not blocking before staging");
            final int lifeAtBlock = human.getLife();

            // Click the first attacker, then bear0: the pair stages on both.
            match.selectCardId(a1);
            match.nextManualPrompt("stage a1");
            match.selectCardId(bear0);
            final JsonObject staged = match.nextManualPrompt("stage bear0");
            assertEquals(kind(staged), "BLOCK", "staging stays in the declare-blockers step");
            assertEquals(stagedBlockerIds(match, a1), List.of(bear0), "a1 is blocked by bear0");
            assertEquals(stagedBlockerIds(match, a2), List.of(), "a2 is still unblocked");
            assertTrue(match.card(bear0).isBlocking(), "bear0 is marked blocking");
            assertFalse(match.card(bear1).isBlocking(), "bear1 is not blocking");

            // Re-clicking the staged pair recalls it.
            match.selectCardId(a1);
            match.nextManualPrompt("recall a1");
            match.selectCardId(bear0);
            match.nextManualPrompt("recall bear0");
            assertEquals(stagedBlockerIds(match, a1), List.of(), "the toggle recalls the pair");
            assertEquals(stagedBlockerIds(match, a2), List.of(), "a2 stays unblocked");
            assertFalse(match.card(bear0).isBlocking(), "bear0 is no longer blocking");

            // Switch the block target to the second attacker: the message follows.
            match.selectCardId(a2);
            final JsonObject switched = match.nextManualPrompt("switch attacker");
            assertEquals(message(switched),
                    "Select creatures to block Grizzly Bears (" + a2 + ")"
                            + "  or select another attacker to declare blockers for.",
                    "switching the attacker updates the named target");

            // Stage bear1 against a2, then Call Back the staging with Cancel.
            match.selectCardId(bear1);
            match.nextManualPrompt("stage bear1");
            assertEquals(stagedBlockerIds(match, a2), List.of(bear1), "bear1 is staged against a2");
            match.cancel();
            final JsonObject recalled = match.nextManualPrompt("call back");
            assertEquals(message(recalled), "Select another attacker to declare blockers for.",
                    "the recall drops the named attacker");
            assertEquals(stagedBlockerIds(match, a1), List.of(), "the recall empties a1's band");
            assertEquals(stagedBlockerIds(match, a2), List.of(), "the recall empties a2's band");
            assertFalse(match.card(bear0).isBlocking(), "bear0 is not blocking after the recall");
            assertFalse(match.card(bear1).isBlocking(), "bear1 is not blocking after the recall");

            // Re-stage both pairs and confirm: the 2/2s trade, no player damage.
            match.selectCardId(a1);
            match.nextManualPrompt("re-stage a1");
            match.selectCardId(bear0);
            match.nextManualPrompt("re-stage bear0");
            match.selectCardId(a2);
            match.nextManualPrompt("re-stage a2");
            match.selectCardId(bear1);
            match.nextManualPrompt("re-stage bear1");
            assertEquals(stagedBlockerIds(match, a1), List.of(bear0), "a1 is blocked by bear0");
            assertEquals(stagedBlockerIds(match, a2), List.of(bear1), "a2 is blocked by bear1");

            match.ok();
            driveToMain(match, "after-block-confirm");
            assertEquals(human.getLife(), lifeAtBlock, "the blocked combat deals no player damage");
            assertTrue(inZone(ai, ZoneType.Graveyard, a1) && inZone(ai, ZoneType.Graveyard, a2),
                    "both attacking bears died");
            assertTrue(inZone(human, ZoneType.Graveyard, bear0)
                            && inZone(human, ZoneType.Graveyard, bear1),
                    "both blocking bears died");

            final String outcome = match.concedeToOutcome("concede");
            assertTrue(outcome.contains("AllOpponentsLost"),
                    "expected a conceded outcome, got: " + outcome);
            assertEquals(match.tee.countUnitAction("Concede"), 1);
        }
    }

    /**
     * Steps to the next manual prompt after an action, answering an interposed
     * CONFIRM stop with Ok so the caller always lands on the post-action
     * priority stop.
     */
    private static JsonObject settleOptionalStop(final LiveMatch match, final String context) {
        JsonObject prompt = match.nextManualPrompt(context);
        while ("CONFIRM".equals(kind(prompt))) {
            match.ok();
            prompt = match.nextManualPrompt(context);
        }
        assertTrue(message(prompt).startsWith("Priority:"),
                context + ": expected a priority stop, got: " + kind(prompt) + " " + message(prompt));
        return prompt;
    }

    /**
     * Drives from the current prompt to the human's Main stop, mirroring the parity
     * suite's {@code drive_to_main}: it passes any prompt answerable with {@code Ok}
     * (a priority prompt or an optional stop) en route, but STOPS — without
     * answering — at the human-main stop, a {@code "Priority: "} message on
     * Main1/Main2 over an empty stack. Holding that stop is what keeps a freshly
     * floated mana pool and a tapped source alive for the caller's assertions;
     * answering it would pass priority and run the turn on to the next untap step,
     * which untaps the source and empties the pool (CR 500.4). A selection pause
     * (neither a priority prompt nor optional) is returned untouched so the caller
     * answers it with candidates rather than passing it blind.
     */
    private static JsonObject driveToMain(final LiveMatch match, final String context) {
        for (int i = 0; i < 400; i++) {
            final JsonObject prompt = match.nextManualPrompt(context);
            final GameView gv = match.gameView();
            final boolean priority = message(prompt).startsWith("Priority: ");
            final boolean humanMain = priority
                    && (gv.getPhase() == PhaseType.MAIN1 || gv.getPhase() == PhaseType.MAIN2)
                    && gv.getStack().isEmpty();
            if (humanMain) {
                return prompt;
            }
            // A paused cast payment is completed by Auto (`Ok`), which auto-taps
            // the minimum sources and casts the spell, so driving through it
            // still reaches Main — the parity suite's drive_to_main ordering.
            if ("PAY_MANA".equals(kind(prompt))) {
                match.ok();
                continue;
            }
            if (priority || optional(prompt)) {
                match.ok();
                continue;
            }
            return prompt;
        }
        throw new AssertionError(context + ": no Main stop within 400 lines; wire="
                + match.tee.recent(8));
    }

    /**
     * Whether the decoded card is a land: its {@code Current} CardStateView
     * carries the land type line. Null-safe for a card whose state has not
     * decoded yet.
     */
    private static boolean isLandCard(final CardView card) {
        if (card == null) {
            return false;
        }
        final CardView.CardStateView state = card.getCurrentState();
        return state != null && state.isLand();
    }

    /**
     * The colour an untapped basic land named {@code name} produces, read off its
     * wire {@code Name} — the wire carries no produced-colour property and only
     * basics are tapped by hand here. {@code null} for a nonbasic (a Command
     * Tower, say), which no hand tap can pay a coloured pip with.
     */
    private static Integer basicLandColor(final String name) {
        return switch (name) {
            case "Plains" -> ManaAtom.WHITE;
            case "Island" -> ManaAtom.BLUE;
            case "Swamp" -> ManaAtom.BLACK;
            case "Mountain" -> ManaAtom.RED;
            case "Forest" -> ManaAtom.GREEN;
            default -> null;
        };
    }

    /** How many cards named {@code name} the seat holds in hand. */
    private static int handCount(final PlayerView human, final String name) {
        int count = 0;
        for (final CardView card : handCards(human)) {
            if (name.equals(card.getName())) {
                count++;
            }
        }
        return count;
    }

    /** Whether the seat's decoded {@code zone} holds the card id. */
    private static boolean inZone(final PlayerView player, final ZoneType zone, final int cardId) {
        if (player == null) {
            return false;
        }
        for (final CardView card : player.getCards(zone)) {
            if (card != null && card.getId() == cardId) {
                return true;
            }
        }
        return false;
    }

    /** The id of the first card named {@code name} in the collection, or -1. */
    private static int findCardIdIn(final FCollectionView<CardView> cards, final String name) {
        if (cards == null) {
            return -1;
        }
        for (final CardView card : cards) {
            if (card != null && name.equals(card.getName())) {
                return card.getId();
            }
        }
        return -1;
    }

    /**
     * The id of an untapped basic land named {@code name} on the human's
     * battlefield — the parity suite's {@code find_untapped_basic} by name, the
     * source a hand tap floats during a {@code PAY_MANA} pause (the prompt's
     * candidates are the untapped sources, so the guard accepts the tap).
     */
    private static int findUntappedBasicId(final LiveMatch match, final String name) {
        final PlayerView human = match.human();
        if (human == null) {
            return -1;
        }
        for (final CardView card : human.getBattlefield()) {
            if (card != null && !card.isTapped() && name.equals(card.getName())) {
                return card.getId();
            }
        }
        return -1;
    }

    /** The prompt's raw wire card-candidate ids, in wire order. */
    private static List<Integer> cardCandidateIds(final JsonObject prompt) {
        final List<Integer> ids = new ArrayList<>();
        final JsonElement candidates = prompt.get("cardCandidates");
        if (candidates == null || !candidates.isJsonArray()) {
            return ids;
        }
        for (final JsonElement id : candidates.getAsJsonArray()) {
            if (id != null && !id.isJsonNull()) {
                ids.add(id.getAsInt());
            }
        }
        return ids;
    }

    /** The card ids currently on the stack, in wire order. */
    private static List<Integer> stackIds(final LiveMatch match) {
        final List<Integer> ids = new ArrayList<>();
        final GameView gameView = match.gameView();
        if (gameView == null) {
            return ids;
        }
        for (final StackItemView item : gameView.getStack()) {
            final CardView card = item == null ? null : item.getCardView();
            if (card != null) {
                ids.add(card.getId());
            }
        }
        return ids;
    }

    /**
     * Whether the human's untapped basic lands can pay {@code generic} generic
     * mana plus one tap of every colour in {@code colors} — the parity suite's
     * {@code can_tap_for}, read off the live tracker instead of the wire.
     */
    private static boolean canTapFor(final PlayerView human, final int[] colors, final int generic) {
        if (human == null) {
            return false;
        }
        final Map<Integer, Integer> untapped = new HashMap<>();
        int total = 0;
        for (final CardView card : human.getBattlefield()) {
            if (card == null || card.isTapped()) {
                continue;
            }
            final Integer color = basicLandColor(card.getName());
            if (color == null) {
                continue;
            }
            untapped.merge(color, 1, Integer::sum);
            total++;
        }
        for (final int color : colors) {
            final int count = untapped.getOrDefault(color, 0);
            if (count == 0) {
                return false;
            }
            untapped.put(color, count - 1);
            total--;
        }
        return total >= generic;
    }

    /**
     * Advances the match one step toward the human's next Main, mirroring the
     * parity suite's {@code advance}: it plays a land out of the *prompt's*
     * candidates — the live guard's allowed set, which the whole hand listing is
     * not — and falls through to passing priority when the play does not shrink
     * the hand (the land drop is spent, or the play was rejected).
     */
    private static JsonObject advance(final LiveMatch match, final String context) {
        final PlayerView human = match.human();
        final int handBefore = human == null ? 0 : handCards(human).size();
        int landId = -1;
        for (final CardView card : match.promptCards()) {
            if (card.getZone() == ZoneType.Hand && isLandCard(card)) {
                landId = card.getId();
                break;
            }
        }
        if (landId > 0) {
            match.selectCardId(landId);
            final JsonObject stop = driveToMain(match, context);
            if (handCards(match.human()).size() < handBefore) {
                return stop;
            }
        }
        match.ok();
        return driveToMain(match, context);
    }

    /**
     * Waits — playing one land per turn and passing priority otherwise — until the
     * human's untapped basic lands can pay {@code colors} plus {@code generic}
     * generic, then returns the human-main stop the payment is made from (the
     * parity suite's {@code wait_until_payable}).
     */
    private static JsonObject waitUntilPayable(final LiveMatch match, final JsonObject current,
                                               final int[] colors, final int generic,
                                               final String context) {
        JsonObject settled = current;
        for (int i = 0; i < 40; i++) {
            if (canTapFor(match.human(), colors, generic)) {
                return settled;
            }
            settled = advance(match, context);
        }
        throw new AssertionError(context + ": the cost was never payable within 40 steps; wire="
                + match.tee.recent(8));
    }

    /**
     * Drives from the current prompt to the human's declare-blockers prompt,
     * passing priority and optional stops with {@code Ok} en route (the parity
     * suite's {@code drive_to_block}). Panics on a mulligan prompt or a selection
     * pause, both of which a caller must answer.
     */
    private static JsonObject driveToBlock(final LiveMatch match, final String context) {
        for (int i = 0; i < 400; i++) {
            final JsonObject prompt = match.nextManualPrompt(context);
            if ("MULLIGAN".equals(kind(prompt))) {
                throw new AssertionError(context
                        + ": a mulligan prompt appeared after the game began");
            }
            if ("BLOCK".equals(kind(prompt))) {
                return prompt;
            }
            if (message(prompt).startsWith("Priority: ") || optional(prompt)) {
                match.ok();
                continue;
            }
            throw new AssertionError(context + ": a selection pause arrived while driving to the "
                    + "blockers step: " + kind(prompt) + " " + message(prompt) + "; wire="
                    + match.tee.recent(8));
        }
        throw new AssertionError(context + ": no Block prompt within 400 actions; wire="
                + match.tee.recent(8));
    }

    /**
     * Drives to the first declare-blockers prompt with at least {@code minAttackers}
     * declared attackers, passing every earlier blocker step with an empty
     * {@code Ok} (nothing staged lets the attackers through) and every human-main
     * stop into the next turn (the parity suite's {@code drive_to_block_with}).
     * The stop is always answered before the next line is read, and the attacker
     * count is re-read from the {@code CombatView} each wave because every
     * snapshot decodes a fresh one.
     */
    private static JsonObject driveToBlockWith(final LiveMatch match, final int minAttackers,
                                               final String context) {
        for (int wave = 0; wave < 24; wave++) {
            match.ok();
            final JsonObject block = driveToBlock(match, context);
            final CombatView combat = match.gameView().getCombat();
            if (combat != null && combat.getNumAttackers() >= minAttackers) {
                return block;
            }
        }
        throw new AssertionError(context + ": no declare-blockers prompt with " + minAttackers
                + "+ attackers within 24 blocker steps; wire=" + match.tee.recent(8));
    }

    /**
     * The blocker ids staged against the attacker, read off the freshly decoded
     * {@code CombatView}: the server renders staged ({@code pending_blocks}) pairs
     * into the band's blockers during the declare-blockers step, so this is the
     * live staging state a click left behind. Empty when the attacker is not in
     * the decoded combat or has no blockers.
     */
    private static List<Integer> stagedBlockerIds(final LiveMatch match, final int attackerId) {
        final List<Integer> staged = new ArrayList<>();
        final CombatView combat = match.gameView().getCombat();
        final CardView attacker = match.card(attackerId);
        if (combat == null || attacker == null) {
            return staged;
        }
        final FCollection<CardView> blockers = combat.getBlockers(attacker);
        if (blockers == null) {
            return staged;
        }
        for (final CardView blocker : blockers) {
            staged.add(blocker.getId());
        }
        return staged;
    }

    // ---------------------------------------------------------------------
    // harness
    // ---------------------------------------------------------------------

    /**
     * One live match against the spawned server: a real socket through a line
     * tee, the production controller/session stack, and a real headless GUI.
     * All pumping is single-threaded on the calling (test) thread.
     */
    private static final class LiveMatch implements AutoCloseable {
        private final Socket socket;
        private final TeeWriter tee;
        private final RustClient client;
        private final RustGameController controller;
        private final ProtocolGuiGame gui;
        private final ScriptedRemote remote;
        private final RustGameSession session;
        private final TargetingOverlay overlay;
        private final String humanName;
        private boolean viewOpened;
        private List<CardView> promptCards = List.of();
        private JsonObject lastOffTabletopPrompt;
        private JsonObject lastChooseColorPrompt;
        private boolean sawCombatAttackers;
        private boolean sawCombatBlockers;

        LiveMatch(final long seed, final String humanDeck, final String aiDeck,
                  final String humanName, final String aiName) throws Exception {
            this.humanName = humanName;
            overlay = new TargetingOverlay(stubbedMatchUi());
            socket = new Socket();
            socket.connect(new InetSocketAddress(serverHost, serverPort), 10_000);
            socket.setSoTimeout(30_000);
            remote = new ScriptedRemote();
            gui = new ProtocolGuiGame(remote);
            tee = new TeeWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
            client = new RustClient(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8), tee);
            controller = new RustGameController(client);
            session = new RustGameSession(client, gui, controller);
            session.startMatch(seed, humanDeck, aiDeck, humanName, aiName);
        }

        /** Reads one line and applies it exactly like the desktop pump, single-threaded. */
        RustJsonLines.RustLine step(final String context) {
            final RustJsonLines.RustLine line;
            try {
                line = session.readLine();
            } catch (final RustProtocolException e) {
                throw new AssertionError(context + ": failed to read a line (" + e.getMessage()
                        + ", cause=" + (e.getCause() == null ? "-" : e.getCause().getClass().getSimpleName())
                        + "); wire=" + tee.recent(8), e);
            }
            try {
                session.applyLine(line);
            } catch (final RuntimeException e) {
                throw new AssertionError(context + ": failed to apply the " + line.type()
                        + " line; wire=" + tee.recent(8), e);
            }
            if (session.getGameView() != null) {
                openViewIfNeeded();
                session.syncMatchChrome();
                if ("snapshot".equals(line.type())) {
                    promptCards = promptCardCandidates(line);
                    session.surfacePrompt();
                    recordOffTabletopPrompt(line);
                    recordChooseColorPrompt(line);
                } else {
                    promptCards = List.of();
                }
                exerciseOverlay();
            }
            return line;
        }

        /** Steps until a snapshot blocks on a manual prompt; auto-answered prompts resolve en route. */
        JsonObject nextManualPrompt(final String context) {
            for (int i = 0; i < 400; i++) {
                final RustJsonLines.RustLine line = step(context);
                if (!"snapshot".equals(line.type())) {
                    if ("outcome".equals(line.type())) {
                        throw new AssertionError(context + ": the match ended before a manual prompt: "
                                + session.getOutcome());
                    }
                    if ("error".equals(line.type())) {
                        throw new AssertionError(context + ": server error: " + session.getError()
                                + "; wire=" + tee.recent(8));
                    }
                    continue;
                }
                final JsonElement promptEl = line.payload().get("prompt");
                if (promptEl == null || promptEl.isJsonNull()) {
                    continue;
                }
                final JsonObject prompt = promptEl.getAsJsonObject();
                final JsonElement playerId = prompt.get("playerId");
                if (playerId == null || playerId.isJsonNull() || playerId.getAsInt() != 0) {
                    continue;
                }
                if (isManualPrompt(prompt)) {
                    return prompt;
                }
            }
            throw new AssertionError(context + ": no manual prompt within 400 lines; wire=" + tee.recent(8));
        }

        /**
         * Steps until {@code condition} holds, answering manual player-0 prompts
         * with Ok en route (a settling response window) while off-tabletop
         * SELECT_CARD prompts auto-resolve through the scripted picker inside
         * {@link #step}. Any outcome, server error, or an unmet condition within
         * 400 lines fails the drive.
         */
        void pumpUntil(final java.util.function.BooleanSupplier condition, final String context) {
            for (int i = 0; i < 400; i++) {
                if (condition.getAsBoolean()) {
                    return;
                }
                final RustJsonLines.RustLine line = step(context);
                if ("outcome".equals(line.type())) {
                    throw new AssertionError(context + ": the match ended before the condition held: "
                            + session.getOutcome() + "; wire=" + tee.recent(8));
                }
                if ("error".equals(line.type())) {
                    throw new AssertionError(context + ": server error: " + session.getError()
                            + "; wire=" + tee.recent(8));
                }
                // Re-check after applying the line: a resolving ability's snapshot can
                // carry the very delta that satisfies the condition (the fetched land
                // entering, shrinking the library). Returning here — before answering the
                // snapshot's prompt — keeps the post-resolution priority stop unanswered so
                // an empty-stack Ok cannot pass priority and end the turn.
                if (condition.getAsBoolean()) {
                    return;
                }
                if (!"snapshot".equals(line.type())) {
                    continue;
                }
                final JsonElement promptEl = line.payload().get("prompt");
                if (promptEl == null || promptEl.isJsonNull()) {
                    continue;
                }
                final JsonObject prompt = promptEl.getAsJsonObject();
                final JsonElement playerId = prompt.get("playerId");
                if (playerId == null || playerId.isJsonNull() || playerId.getAsInt() != 0) {
                    continue;
                }
                if (isManualPrompt(prompt)) {
                    ok();
                }
            }
            throw new AssertionError(context + ": the condition never held within 400 lines; wire="
                    + tee.recent(8));
        }

        /** Sends Concede and steps until the outcome line. */
        String concedeToOutcome(final String context) {
            controller.concede();
            for (int i = 0; i < 100; i++) {
                final RustJsonLines.RustLine line = step(context);
                if ("outcome".equals(line.type())) {
                    return session.getOutcome();
                }
                if ("error".equals(line.type())) {
                    throw new AssertionError(context + ": server error during concede: " + session.getError()
                            + "; wire=" + tee.recent(8));
                }
            }
            throw new AssertionError(context + ": no outcome within 100 lines after concede; wire="
                    + tee.recent(8));
        }

        void ok() {
            controller.selectButtonOk();
        }

        void cancel() {
            controller.selectButtonCancel();
        }

        /** Alpha strikes with every ready creature (the ATTACK prompt's second button). */
        void alphaStrike() {
            controller.alphaStrike();
        }

        /** The live tracker CardViews of the most recent applied prompt's candidates. */
        List<CardView> promptCards() {
            return promptCards;
        }

        void selectCardId(final int cardId) {
            final CardView card = session.getTracker().getObj(TrackableTypes.CardViewType, cardId);
            assertNotNull(card, "card " + cardId + " is missing from the tracker");
            assertTrue(controller.selectCard(card, null, null),
                    "selectCard(" + cardId + ") was filtered by the allowed-selections guard");
        }

        PlayerView human() {
            return session.getTracker().getObj(TrackableTypes.PlayerViewType, 0);
        }

        /** The live tracker CardView for a wire id, or null when it has not decoded. */
        CardView card(final int id) {
            return session.getTracker().getObj(TrackableTypes.CardViewType, id);
        }

        /**
         * Seeds skip-all-phases for both seats through the production controller
         * path — the state the Rust server treats as its unseeded default, so
         * turns run on clean pass-priority stops instead of phase-stop prompts.
         */
        void seedSkipAllPhases() {
            final PlayerView ai = session.getTracker().getObj(TrackableTypes.PlayerViewType, 1);
            assertNotNull(ai, "the AI PlayerView must decode from the snapshot");
            final Map<PlayerView, EnumSet<PhaseType>> skips = new HashMap<>();
            skips.put(human(), EnumSet.allOf(PhaseType.class));
            skips.put(ai, EnumSet.allOf(PhaseType.class));
            controller.seedYieldStateOnHost(skips);
        }

        /** The prompt's card candidates as live tracker CardViews. */
        private List<CardView> promptCardCandidates(final RustJsonLines.RustLine line) {
            final List<CardView> cards = new ArrayList<>();
            final JsonElement promptEl = line.payload().get("prompt");
            if (promptEl == null || promptEl.isJsonNull()) {
                return cards;
            }
            final JsonElement ids = promptEl.getAsJsonObject().get("cardCandidates");
            if (ids == null || !ids.isJsonArray()) {
                return cards;
            }
            for (final JsonElement id : ids.getAsJsonArray()) {
                if (id.isJsonNull()) {
                    continue;
                }
                final CardView card = session.getTracker().getObj(TrackableTypes.CardViewType, id.getAsInt());
                if (card != null) {
                    cards.add(card);
                }
            }
            return cards;
        }

        /**
         * Runs the real {@link TargetingOverlay} arc assembly over the live
         * trackable model after every applied line: stack-target arrows for each
         * live stack item and combat/attachment arcs for the current prompt's
         * cards. Any overlay NPE or stale-view bug fails here against real data.
         */
        private void exerciseOverlay() {
            final GameView gameView = session.getGameView();
            if (gameView == null) {
                return;
            }
            final Map<Integer, Point> endpoints = new HashMap<>();
            for (final StackItemView item : gameView.getStack()) {
                for (final CardView target : item.getTargetCards()) {
                    endpoints.put(target.getId(), pointFor(target.getId()));
                }
                overlay.addStackTargetArrows(item, new Point(500, 500), null, endpoints);
            }
            final CombatView combat = gameView.getCombat();
            if (combat != null) {
                if (combat.getAttackers().iterator().hasNext()) {
                    sawCombatAttackers = true;
                }
                for (final GameEntityView defender : combat.getDefenders()) {
                    if (defender instanceof CardView) {
                        sawCombatBlockers = true;
                    }
                }
                for (final CardView attacker : combat.getAttackers()) {
                    endpoints.put(attacker.getId(), pointFor(attacker.getId()));
                    final GameEntityView defender = combat.getDefender(attacker);
                    if (defender != null) {
                        endpoints.put(defender.getId(), pointFor(defender.getId()));
                    }
                }
            }
            for (final CardView candidate : promptCards) {
                endpoints.put(candidate.getId(), pointFor(candidate.getId()));
                overlay.addArcsForCard(candidate, endpoints, combat);
            }
        }

        private static Point pointFor(final int id) {
            return new Point(60 + (id * 61) % 720, 40 + (id * 37) % 520);
        }

        /**
         * A {@link CMatchUI} stub whose field views report a non-showing player
         * panel, so {@code TargetingOverlay}'s player-defender arc branch is
         * exercised without a real screen.
         */
        private static CMatchUI stubbedMatchUi() {
            final CMatchUI matchUI = Mockito.mock(CMatchUI.class);
            final VField field = Mockito.mock(VField.class);
            Mockito.when(matchUI.getFieldViewFor(Mockito.any(PlayerView.class))).thenReturn(field);
            Mockito.when(field.getPlayerImageArea()).thenReturn(Mockito.mock(JPanel.class));
            return matchUI;
        }

        GameView gameView() {
            return session.getGameView();
        }

        private boolean isManualPrompt(final JsonObject prompt) {
            final String promptKind = kind(prompt);
            return switch (promptKind) {
                case "SELECT_ABILITY", "CHOOSE_MODE", "CHOOSE_COLOR", "CHOOSE_OPTION",
                        "CHOOSE_NUMBER", "ORDER" -> false;
                case "SELECT_CARD" -> !isOffTabletopSelectCard(prompt);
                default -> true;
            };
        }

        private boolean isOffTabletopSelectCard(final JsonObject prompt) {
            final JsonElement ids = prompt.get("cardCandidates");
            if (ids == null || !ids.isJsonArray()) {
                return false;
            }
            for (final JsonElement id : ids.getAsJsonArray()) {
                if (id.isJsonNull()) {
                    continue;
                }
                final CardView card = session.getTracker().getObj(TrackableTypes.CardViewType, id.getAsInt());
                if (card == null) {
                    continue;
                }
                final ZoneType zone = card.getZone();
                if (zone == null || !TABLETOP_ZONES.contains(zone)) {
                    return true;
                }
            }
            return false;
        }

        /** Records the most recent off-tabletop SELECT_CARD pause (a library-search pick). */
        private void recordOffTabletopPrompt(final RustJsonLines.RustLine line) {
            final JsonElement promptEl = line.payload().get("prompt");
            if (promptEl == null || promptEl.isJsonNull()) {
                return;
            }
            final JsonObject prompt = promptEl.getAsJsonObject();
            if ("SELECT_CARD".equals(kind(prompt)) && isOffTabletopSelectCard(prompt)) {
                lastOffTabletopPrompt = prompt;
            }
        }

        /** The most recent off-tabletop SELECT_CARD pause the bridge auto-answered. */
        JsonObject lastOffTabletopPrompt() {
            return lastOffTabletopPrompt;
        }

        /** Records the most recent CHOOSE_COLOR pause (a multi-color mana tap). */
        private void recordChooseColorPrompt(final RustJsonLines.RustLine line) {
            final JsonElement promptEl = line.payload().get("prompt");
            if (promptEl == null || promptEl.isJsonNull()) {
                return;
            }
            final JsonObject prompt = promptEl.getAsJsonObject();
            if ("CHOOSE_COLOR".equals(kind(prompt))) {
                lastChooseColorPrompt = prompt;
            }
        }

        /** The most recent CHOOSE_COLOR pause the bridge auto-answered, or null. */
        JsonObject lastChooseColorPrompt() {
            return lastChooseColorPrompt;
        }

        /** The opponent seat's live PlayerView. */
        PlayerView ai() {
            return session.getTracker().getObj(TrackableTypes.PlayerViewType, 1);
        }

        /** Spends one floating unit of {@code color} (the UseMana wire action). */
        void useMana(final byte color) {
            controller.useMana(color);
        }

        /** Re-offers the current prompt as a fresh snapshot (the parity {@code act_quiet} fallback for a silent action). */
        void requestResync() {
            controller.requestResync();
        }

        /** Reverts the newest manual mana tap of the priority window (UndoLastAction). */
        void undoLastAction() {
            controller.undoLastAction();
        }

        /** Pins the scripted modal picker to {@code index} for subsequent getChoices RPCs. */
        void scriptChoice(final int index) {
            remote.scriptedIndex = index;
        }

        /** Whether the opponent seat controls a creature on its battlefield. */
        boolean aiHasCreature() {
            final PlayerView ai = ai();
            if (ai == null) {
                return false;
            }
            for (final CardView card : ai.getBattlefield()) {
                if (isCreature(card)) {
                    return true;
                }
            }
            return false;
        }

        /** Mirrors the desktop launcher: registers the human plus every announced seat and opens the view once. */
        private void openViewIfNeeded() {
            if (viewOpened) {
                return;
            }
            viewOpened = true;
            final GameView gameView = session.getGameView();
            final Tracker tracker = session.getTracker();
            final PlayerView human = ensurePlayer(tracker, 0, humanName, false);
            final List<PlayerView> seats = new ArrayList<>();
            seats.add(human);
            final FCollectionView<PlayerView> announced = gameView.getPlayers();
            if (announced != null) {
                for (final PlayerView seat : announced) {
                    if (seat == null || seat.getId() == 0) {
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
                seats.add(ensurePlayer(tracker, 1, "AI", true));
            }
            gameView.set(TrackableProperty.Players, new TrackableCollection<>(seats));
            gui.setOriginalGameController(human, controller);
            gui.openView(new TrackableCollection<>(human));
            session.notifyViewOpened();
            controller.setOnActionSent(session::clearPromptUi);
        }

        /**
         * Returns the seat's {@link PlayerView} from the tracker, or creates a
         * minimal one when the snapshot omitted it. A {@code null} name keeps
         * the server-emitted {@code Name} and mirrors it into
         * {@code LobbyPlayerName}, which the wire never carries.
         */
        private static PlayerView ensurePlayer(final Tracker tracker, final int id,
                                               final String name, final boolean isAI) {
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

        @Override
        public void close() {
            try {
                client.close();
            } catch (final IOException ignored) {
                // best-effort teardown
            }
            try {
                socket.close();
            } catch (final IOException ignored) {
                // best-effort teardown
            }
        }
    }

    /**
     * Answers the GUI's modal {@code getChoices} RPCs (off-tabletop card
     * pickers, ability/mode choosers) headlessly with the choice at
     * {@link #scriptedIndex}, clamped to the offered pool. Every other RPC
     * returns null, which the session treats as "no choice made".
     */
    private static final class ScriptedRemote implements IRemote {
        volatile int scriptedIndex = 0;

        @Override
        public void send(final NetEvent event) {
        }

        @Override
        public Object sendAndWait(final IdentifiableNetEvent event) {
            if (event instanceof GuiGameEvent gameEvent
                    && gameEvent.getMethod() == ProtocolMethod.getChoices) {
                final Object[] objects = gameEvent.getObjects();
                if (objects.length > 3 && objects[3] instanceof List<?> choices && !choices.isEmpty()) {
                    final int index = Math.min(Math.max(scriptedIndex, 0), choices.size() - 1);
                    return List.of(choices.get(index));
                }
            }
            return null;
        }
    }

    /** Writer that records every completed line sent over the socket for wire assertions. */
    private static final class TeeWriter extends Writer {
        private final Writer delegate;
        private final StringBuilder pending = new StringBuilder();
        private final List<String> lines = new ArrayList<>();

        TeeWriter(final Writer delegate) {
            this.delegate = delegate;
        }

        @Override
        public void write(final int c) throws IOException {
            delegate.write(c);
            record((char) c);
        }

        @Override
        public void write(final char[] cbuf, final int off, final int len) throws IOException {
            delegate.write(cbuf, off, len);
            for (int i = off; i < off + len; i++) {
                record(cbuf[i]);
            }
        }

        @Override
        public void write(final String s) throws IOException {
            delegate.write(s);
            for (int i = 0; i < s.length(); i++) {
                record(s.charAt(i));
            }
        }

        @Override
        public void write(final String s, final int off, final int len) throws IOException {
            delegate.write(s, off, len);
            for (int i = off; i < off + len; i++) {
                record(s.charAt(i));
            }
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }

        private void record(final char c) {
            pending.append(c);
            if (c == '\n') {
                String line = pending.toString();
                if (line.endsWith("\r")) {
                    line = line.substring(0, line.length() - 1);
                }
                lines.add(line);
                pending.setLength(0);
            }
        }

        /** Counts unit actions (bare-string actions like {@code Ok}) sent on the wire. */
        int countUnitAction(final String name) {
            int count = 0;
            for (final JsonElement action : sentActions()) {
                if (action.isJsonPrimitive() && name.equals(action.getAsString())) {
                    count++;
                }
            }
            return count;
        }

        /**
         * Counts object actions — a variant carrying fields, e.g.
         * {@code {"UseMana":{"color":2}}} or {@code {"SelectCard":{…}}} — sent on
         * the wire, which {@link #countUnitAction} (bare-string only) never matches.
         */
        int countObjectAction(final String name) {
            int count = 0;
            for (final JsonElement action : sentActions()) {
                if (action.isJsonObject() && action.getAsJsonObject().has(name)) {
                    count++;
                }
            }
            return count;
        }

        /** Whether any sent action line's JSON contains the given needle (e.g. a variant name). */
        boolean sawActionContaining(final String needle) {
            for (final String line : lines) {
                final JsonObject action = actionLine(line);
                if (action != null && action.get("action").toString().contains(needle)) {
                    return true;
                }
            }
            return false;
        }

        /** The last {@code n} wire lines, newest last, for failure diagnostics. */
        String recent(final int n) {
            final int from = Math.max(0, lines.size() - n);
            return String.join(" | ", lines.subList(from, lines.size()));
        }

        private List<JsonElement> sentActions() {
            final List<JsonElement> actions = new ArrayList<>();
            for (final String line : lines) {
                final JsonObject action = actionLine(line);
                if (action != null) {
                    actions.add(action.get("action"));
                }
            }
            return actions;
        }

        private static JsonObject actionLine(final String line) {
            if (!line.startsWith("{")) {
                return null;
            }
            try {
                final JsonObject object = JsonParser.parseString(line).getAsJsonObject();
                if (object.has("line") && "action".equals(object.get("line").getAsString())
                        && object.has("action")) {
                    return object;
                }
            } catch (final RuntimeException ignored) {
                // not a JSON line we care about
            }
            return null;
        }
    }

    // ---------------------------------------------------------------------
    // prompt accessors & fixtures
    // ---------------------------------------------------------------------

    private static String kind(final JsonObject prompt) {
        return prompt.get("kind").getAsString();
    }

    private static String message(final JsonObject prompt) {
        final JsonElement message = prompt.get("message");
        return message == null || message.isJsonNull() ? "" : message.getAsString();
    }

    private static boolean optional(final JsonObject prompt) {
        final JsonElement optional = prompt.get("optional");
        return optional == null || optional.isJsonNull() || optional.getAsBoolean();
    }

    private static int minCount(final JsonObject prompt) {
        final JsonElement min = prompt.get("minCount");
        return min == null || min.isJsonNull() ? 0 : min.getAsInt();
    }

    private static int maxCount(final JsonObject prompt) {
        final JsonElement max = prompt.get("maxCount");
        return max == null || max.isJsonNull() ? 0 : max.getAsInt();
    }

    /** The prompt's pass-priority undo depth; the wire omits a zero count. */
    private static int undoCount(final JsonObject prompt) {
        final JsonElement undo = prompt.get("undoCount");
        return undo == null || undo.isJsonNull() ? 0 : undo.getAsInt();
    }

    private static boolean hasCardCandidates(final JsonObject prompt) {
        final JsonElement ids = prompt.get("cardCandidates");
        return ids != null && ids.isJsonArray() && !ids.getAsJsonArray().isEmpty();
    }

    private static int firstCardCandidate(final JsonObject prompt) {
        final JsonElement ids = prompt.get("cardCandidates");
        assertNotNull(ids, "prompt has no card candidates: " + prompt);
        assertTrue(ids.isJsonArray(), "cardCandidates must be an array: " + prompt);
        for (final JsonElement id : ids.getAsJsonArray()) {
            if (!id.isJsonNull()) {
                return id.getAsInt();
            }
        }
        throw new AssertionError("prompt has no card candidates: " + prompt);
    }

    /** The prompt's string channel (the ChooseColor / ChooseMode name pool). */
    private static List<String> stringCandidates(final JsonObject prompt) {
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

    /**
     * Answers an open optional priority stop from its live candidates: casts a
     * creature when one is payable, else plays a land, else passes priority.
     * Shared by the combat scenario's first stop and its drive loop.
     */
    private static void playFromOpenPriority(final LiveMatch match) {
        CardView creature = null;
        CardView land = null;
        for (final CardView card : match.promptCards()) {
            if (card.getZone() != ZoneType.Hand) {
                continue;
            }
            if (creature == null
                    && ("Llanowar Elves".equals(card.getName())
                            || "Grizzly Bears".equals(card.getName()))) {
                creature = card;
            }
            if (land == null && "Forest".equals(card.getName())) {
                land = card;
            }
        }
        if (creature != null) {
            match.selectCardId(creature.getId());
        } else if (land != null) {
            match.selectCardId(land.getId());
        } else {
            match.ok();
        }
    }

    /**
     * Picks a mulligan tuck card that is not one of the two cards the drive needs,
     * so a mulligan never tucks the hand it is hunting for. The server re-offers
     * the whole hand for every pick and rejects an id it has already tucked, so
     * the driver tracks its own picks.
     */
    private static int untuckedCardId(final LiveMatch match, final Set<Integer> tucked) {
        return untuckedCardId(match, tucked, "Scryb Sprites", "Web");
    }

    /**
     * The {@link #untuckedCardId(LiveMatch, Set)} overload with the hunt's
     * protected card names: protected cards are only tucked as a last resort
     * when the offered hand holds nothing else.
     */
    private static int untuckedCardId(final LiveMatch match, final Set<Integer> tucked,
                                      final String... protectedNames) {
        int fallback = -1;
        for (final CardView card : match.promptCards()) {
            if (card.getZone() != ZoneType.Hand || tucked.contains(card.getId())) {
                continue;
            }
            boolean isProtected = false;
            for (final String name : protectedNames) {
                if (name.equals(card.getName())) {
                    isProtected = true;
                    break;
                }
            }
            if (isProtected) {
                if (fallback < 0) {
                    fallback = card.getId();
                }
                continue;
            }
            return card.getId();
        }
        assertTrue(fallback > 0,
                "the tuck prompt offered no untucked card; wire=" + match.tee.recent(8));
        return fallback;
    }

    /**
     * Answers an open optional priority stop from its live candidates: cast the
     * Aura once the Faerie is on the battlefield and the Aura is offered, else cast
     * the Faerie when it is offered, else drop a Forest, else pass priority. The
     * server only offers a card the human can actually pay for and that has a
     * legal target, so an offered candidate needs no mana or colour accounting.
     */
    private static void playAttachStop(final LiveMatch match, final int faerieId, final int auraId) {
        CardView faerie = null;
        CardView aura = null;
        CardView forest = null;
        for (final CardView card : match.promptCards()) {
            if (card.getZone() != ZoneType.Hand) {
                continue;
            }
            if (faerie == null && card.getId() == faerieId) {
                faerie = card;
            }
            if (aura == null && card.getId() == auraId) {
                aura = card;
            }
            if (forest == null && "Forest".equals(card.getName())) {
                forest = card;
            }
        }
        final CardView onField = match.card(faerieId);
        final boolean faerieOnField = onField != null && onField.getZone() == ZoneType.Battlefield;
        final CardView resolved = match.card(auraId);
        final boolean auraOnField = resolved != null && resolved.getZone() == ZoneType.Battlefield;
        if (faerieOnField && !auraOnField && aura != null) {
            match.selectCardId(aura.getId());
        } else if (!faerieOnField && faerie != null) {
            match.selectCardId(faerie.getId());
        } else if (forest != null) {
            match.selectCardId(forest.getId());
        } else {
            match.ok();
        }
    }

    /**
     * Drives manual prompts until the Aura resolves and attaches to the Faerie:
     * answers open priority stops through {@link #playAttachStop}, settles stack
     * windows and mandatory selections, and answers combat prompts (the passive AI
     * fields no creatures, so they only ever pass). Returns false when the guard
     * ran out first.
     */
    private static boolean driveUntilAttached(final LiveMatch match, final int faerieId,
                                              final int auraId) {
        int guard = 0;
        while (guard++ < 1200) {
            final JsonObject prompt = match.nextManualPrompt("attach drive");
            if (isAttached(match, faerieId, auraId)) {
                return true;
            }
            final String promptKind = kind(prompt);
            if ("SELECT_CARD".equals(promptKind) && optional(prompt) && minCount(prompt) == 0) {
                playAttachStop(match, faerieId, auraId);
                continue;
            }
            if ("SELECT_CARD".equals(promptKind)) {
                // A mandatory selection (e.g. the cleanup discard).
                if (hasCardCandidates(prompt)) {
                    match.selectCardId(firstCardCandidate(prompt));
                } else {
                    match.ok();
                }
                continue;
            }
            if ("CONFIRM".equals(promptKind)) {
                match.ok();
                continue;
            }
            if ("ATTACK".equals(promptKind)) {
                if (hasCardCandidates(prompt)) {
                    match.alphaStrike();
                } else {
                    match.ok();
                }
                continue;
            }
            if ("BLOCK".equals(promptKind)) {
                if (hasCardCandidates(prompt)) {
                    match.selectCardId(firstCardCandidate(prompt));
                }
                match.ok();
                continue;
            }
            if ("PAY_MANA".equals(promptKind)) {
                // A paused cast payment: Auto taps the minimum sources and casts.
                match.ok();
                continue;
            }
            throw new AssertionError("unexpected prompt in the attach drive: "
                    + promptKind + " " + message(prompt) + "; wire=" + match.tee.recent(8));
        }
        return false;
    }

    /**
     * Whether the live decode shows the Aura resolved and attached: both cards on
     * the battlefield, the Aura's {@code EntityAttachedTo} naming the Faerie, and
     * the Faerie's {@code AttachedCards} naming the Aura back.
     */
    private static boolean isAttached(final LiveMatch match, final int faerieId, final int auraId) {
        final CardView aura = match.card(auraId);
        final CardView faerie = match.card(faerieId);
        if (aura == null || faerie == null
                || aura.getZone() != ZoneType.Battlefield
                || faerie.getZone() != ZoneType.Battlefield) {
            return false;
        }
        final GameEntityView host = aura.getEntityAttachedTo();
        return host != null && host.getId() == faerieId
                && faerie.getAttachedCards().stream().anyMatch(c -> c.getId() == auraId);
    }

    private static List<CardView> handCards(final PlayerView human) {
        final List<CardView> cards = new ArrayList<>();
        human.getHand().forEach(cards::add);
        return cards;
    }

    private static int findHandCardId(final PlayerView human, final String name) {
        for (final CardView card : handCards(human)) {
            if (name.equals(card.getName())) {
                return card.getId();
            }
        }
        return -1;
    }

    /**
     * Probes throwaway matches on successive seeds (the parity suite's
     * {@code probe_seed} pattern) until one deals a human opening hand holding
     * every wanted card, and returns that seed. Each probe is a fresh connection:
     * start the match, read the mulligan prompt, check the dealt hand, drop it —
     * the server deals deterministically from the seed, so the probed seed replays
     * the same opening on the real match.
     */
    private static long probeOpeningSeed(final String humanDeck, final String aiDeck,
                                         final String... wanted) throws Exception {
        for (long seed = 42_000L; seed <= 42_600L; seed++) {
            try {
                try (final LiveMatch probe = new LiveMatch(seed, humanDeck, aiDeck, "You", "AI")) {
                    final JsonObject prompt = probe.nextManualPrompt("probe " + seed);
                    if (!"MULLIGAN".equals(kind(prompt))) {
                        continue;
                    }
                    final PlayerView human = probe.human();
                    boolean found = human != null;
                    for (final String name : wanted) {
                        if (found && findHandCardId(human, name) < 0) {
                            found = false;
                        }
                    }
                    if (found) {
                        return seed;
                    }
                }
            } catch (final AssertionError ignored) {
                // a probe seed that errors or stalls is simply not the seed
            }
        }
        throw new AssertionError("no seed in 42000..42600 deals an opening hand with: "
                + String.join(", ", wanted));
    }

    /**
     * Probes throwaway matches on successive seeds (the parity suite's
     * {@code probe_seat_seed} pattern) until one both seats the desired player as
     * the active player and deals a human opening hand holding every wanted card.
     * The seat is read from the mulligan prompt's message — the human-first opening
     * reads "you are going first", the AI-first opening names the AI and gives the
     * human its departure position ("you are going 2nd") — so no raw
     * {@code PlayerTurn} wire field is needed. Each probe is a fresh connection:
     * start the match, read the mulligan prompt, check the seat and the dealt hand,
     * drop it — the server deals deterministically from the seed, so the probed
     * seed replays the same opening on the real match.
     */
    private static long probeSeatOpeningSeed(final String humanDeck, final String aiDeck,
                                             final boolean humanFirst,
                                             final String... wanted) throws Exception {
        for (long seed = 42_000L; seed <= 42_600L; seed++) {
            try {
                try (final LiveMatch probe = new LiveMatch(seed, humanDeck, aiDeck, "You", "AI")) {
                    final JsonObject prompt = probe.nextManualPrompt("probe " + seed);
                    if (!"MULLIGAN".equals(kind(prompt))) {
                        continue;
                    }
                    if (message(prompt).contains("you are going first") != humanFirst) {
                        continue;
                    }
                    final PlayerView human = probe.human();
                    boolean found = human != null;
                    for (final String name : wanted) {
                        if (found && findHandCardId(human, name) < 0) {
                            found = false;
                        }
                    }
                    if (found) {
                        return seed;
                    }
                }
            } catch (final AssertionError ignored) {
                // a probe seed that errors or stalls is simply not the seed
            }
        }
        throw new AssertionError("no seed in 42000..42600 seats "
                + (humanFirst ? "the human" : "the AI")
                + " first and deals an opening hand with: " + String.join(", ", wanted));
    }

    /**
     * The {@code probeSeatOpeningSeed} probe above for a hand that must hold every
     * named card in {@code wanted} at least as many times as its count — a
     * multiplicity requirement the {@code String...} form cannot express.
     */
    private static long probeSeatOpeningSeed(final String humanDeck, final String aiDeck,
                                             final boolean humanFirst,
                                             final Map<String, Integer> wanted) throws Exception {
        for (long seed = 42_000L; seed <= 42_600L; seed++) {
            try {
                try (final LiveMatch probe = new LiveMatch(seed, humanDeck, aiDeck, "You", "AI")) {
                    final JsonObject prompt = probe.nextManualPrompt("probe " + seed);
                    if (!"MULLIGAN".equals(kind(prompt))) {
                        continue;
                    }
                    if (message(prompt).contains("you are going first") != humanFirst) {
                        continue;
                    }
                    final PlayerView human = probe.human();
                    boolean found = human != null;
                    for (final Map.Entry<String, Integer> entry : wanted.entrySet()) {
                        if (found && handCount(human, entry.getKey()) < entry.getValue()) {
                            found = false;
                        }
                    }
                    if (found) {
                        return seed;
                    }
                }
            } catch (final AssertionError ignored) {
                // a probe seed that errors or stalls is simply not the seed
            }
        }
        throw new AssertionError("no seed in 42000..42600 seats "
                + (humanFirst ? "the human" : "the AI")
                + " first and deals an opening hand with: " + wanted);
    }

    /**
     * Whether the decoded card is a creature: its {@code Original} CardStateView
     * carries the effective type line (the server's {@code csv_props} Type string,
     * parsed by the bridge, or the real-card enrichment). Null-safe for a card
     * whose state has not decoded yet.
     */
    private static boolean isCreature(final CardView card) {
        if (card == null) {
            return false;
        }
        final CardView.CardStateView state = card.getCurrentState();
        return state != null && state.getType().isCreature();
    }

    private static void startDaemon(final String name, final java.io.InputStream stream,
                                    final java.util.function.Consumer<String> onLine) {
        final Thread thread = new Thread(() -> {
            try (final BufferedReader reader =
                         new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    onLine.accept(line);
                }
            } catch (final IOException ignored) {
                // the process is going away; the drain thread is best-effort
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
    }

    private static Path findForgeRoot() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            if (Files.isDirectory(dir.resolve("forge-gui/res/cardsfolder"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        return null;
    }

    private static Path findServerBinary(final Path forgeRoot) {
        final Path target = forgeRoot.resolveSibling("forge-rs").resolve("target");
        for (final String profile : List.of("debug", "release")) {
            for (final String name : List.of("forge-server", "forge-server.exe")) {
                final Path binary = target.resolve(profile).resolve(name);
                if (Files.isExecutable(binary)) {
                    return binary;
                }
            }
        }
        return null;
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
}