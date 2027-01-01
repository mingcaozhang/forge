package forge.gamemodes.net.rust;

import com.google.common.collect.Multiset;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import forge.CardStorageReader;
import forge.StaticData;
import forge.card.CardEdition;
import forge.card.CardType;
import forge.game.GameLogEntry;
import forge.game.GameLogEntryType;
import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.card.CounterEnumType;
import forge.game.card.CounterType;
import forge.game.keyword.Keyword;
import forge.game.keyword.KeywordCollectionView;
import forge.game.phase.PhaseType;
import forge.game.player.PlayerView;
import forge.game.spellability.StackItemView;
import forge.game.zone.ZoneType;
import forge.gamemodes.net.DeltaPacket;
import forge.gamemodes.net.IRemote;
import forge.gamemodes.net.ProtocolGuiGame;
import forge.gamemodes.net.event.IdentifiableNetEvent;
import forge.gamemodes.net.event.NetEvent;
import forge.gamemodes.match.DrawOfferMessage;
import forge.gamemodes.match.NextGameDecision;
import forge.gamemodes.match.Selection;
import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiBase;
import forge.gui.interfaces.IGuiGame;
import forge.item.PaperCard;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.player.PlayerZoneUpdate;
import forge.trackable.TrackableProperty;
import forge.trackable.TrackableTypes;
import forge.trackable.Tracker;
import forge.util.Localizer;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;

public class RustProtocolAdapterShould {

    private static final int ROOT_KEY = 805306375;

    private IGuiBase previousGuiBase;

    @BeforeClass
    public void initializeLocalizer() {
        File languagesDirectory = findLanguagesDirectory();
        if (languagesDirectory != null) {
            Localizer.getInstance().initialize("en-US", languagesDirectory.getAbsolutePath());
        }
    }

    @BeforeMethod
    public void mockGuiBase() {
        previousGuiBase = GuiBase.getInterface();
        final IGuiBase guiBase = Mockito.mock(IGuiBase.class);
        Mockito.doAnswer(inv -> {
            ((Runnable) inv.getArgument(0)).run();
            return null;
        }).when(guiBase).invokeInEdtLater(any());
        GuiBase.setInterface(guiBase);
    }

    @AfterMethod
    public void restoreGuiBase() {
        GuiBase.setInterface(previousGuiBase);
    }

    private static File findLanguagesDirectory() {
        for (Path path : List.of(
                Path.of("res/languages"),
                Path.of("../forge-gui/res/languages"),
                Path.of("../../forge-gui/res/languages"))) {
            if (Files.isDirectory(path)) {
                return path.toFile();
            }
        }
        return null;
    }

    private static StaticData cardDb;

    /** Builds (once per JVM) a lazily-loaded card DB from the real forge-gui res data. */
    private static synchronized StaticData initCardDb() {
        if (cardDb != null) {
            return cardDb;
        }
        final Path resDir = findResDirectory();
        cardDb = new StaticData(
                new CardStorageReader(resDir.resolve("cardsfolder").toString(), null, true),
                new CardStorageReader(resDir.resolve("tokenscripts").toString(), null, false),
                null,
                null,
                resDir.resolve("editions").toString(),
                resDir.resolve("custom/editions").toString(),
                resDir.resolve("blockdata").toString(),
                "",
                "Latest Art All Editions",
                true,
                false,
                false,
                false);
        return cardDb;
    }

    private static Path findResDirectory() {
        for (Path path : List.of(
                Path.of("res"),
                Path.of("../forge-gui/res"),
                Path.of("../../forge-gui/res"))) {
            if (Files.isDirectory(path.resolve("cardsfolder"))) {
                return path;
            }
        }
        throw new IllegalStateException("forge-gui res directory with cardsfolder not found");
    }

    @Test
    public void encodeHelloStartAndActionLines() {
        JsonObject hello = parse(RustJsonLines.helloLine());
        assertThat(hello.get("line").getAsString()).isEqualTo("hello");
        assertThat(hello.get("version").getAsInt()).isEqualTo(2);

        JsonObject start = parse(RustJsonLines.startLine(
                42,
                List.of("human-deck", "ai-deck"),
                List.of(
                        new RustJsonLines.PlayerSpec("Alice", "human"),
                        new RustJsonLines.PlayerSpec("Bob", "ai")
                )
        ));
        assertThat(start.get("line").getAsString()).isEqualTo("start");
        assertThat(start.get("seed").getAsLong()).isEqualTo(42);
        assertThat(start.getAsJsonArray("decks").size()).isEqualTo(2);
        assertThat(start.getAsJsonArray("decks").get(0).getAsString()).isEqualTo("human-deck");
        assertThat(start.getAsJsonArray("players").get(0).getAsJsonObject().get("kind").getAsString()).isEqualTo("human");
        assertThat(start.getAsJsonArray("players").get(1).getAsJsonObject().get("kind").getAsString()).isEqualTo("ai");

        JsonObject action = parse(RustJsonLines.actionLine(new JsonPrimitive("Ok")));
        assertThat(action.get("line").getAsString()).isEqualTo("action");
        assertThat(action.get("action").isJsonPrimitive()).isTrue();
        assertThat(action.get("action").getAsString()).isEqualTo("Ok");
    }

    @Test
    public void decodeRejectsUnsupportedVersion() {
        assertThatThrownBy(() -> RustJsonLines.decodeLine("{\"line\":\"hello\",\"version\":1}"))
                .isInstanceOf(RustProtocolException.class);
    }

    @Test
    public void decodeSnapshotIntoDeltaPacket() {
        JsonObject snapshot = parse("""
                {
                  "sequenceNumber": 9,
                  "objects": {
                    "805306375": {
                      "Turn": 3,
                      "Phase": "UPKEEP",
                      "GameOver": false
                    }
                  }
                }
                """);

        DeltaPacket packet = RustStateDecoder.decodeSnapshot(snapshot);

        assertThat(packet.getSequenceNumber()).isEqualTo(9);
        Map<TrackableProperty, Object> props = packet.getNewObjects().get(ROOT_KEY);
        assertThat(props).isNotNull();
        assertThat(props.get(TrackableProperty.Turn)).isEqualTo(3);
        assertThat(props.get(TrackableProperty.Phase)).isEqualTo(PhaseType.UPKEEP);
        assertThat(props.get(TrackableProperty.GameOver)).isEqualTo(false);
    }

    @Test
    public void decodeDeltaIntoDeltaPacket() {
        JsonObject delta = parse("""
                {
                  "sequenceNumber": 10,
                  "objectDeltas": {
                    "805306375": {
                      "Turn": 4,
                      "Phase": "END_OF_TURN"
                    }
                  },
                  "newObjects": {
                    "67108864": {
                      "Name": "Alice"
                    }
                  }
                }
                """);

        DeltaPacket packet = RustStateDecoder.decodeDelta(delta);

        assertThat(packet.getSequenceNumber()).isEqualTo(10);
        Map<TrackableProperty, Object> rootProps = packet.getObjectDeltas().get(ROOT_KEY);
        assertThat(rootProps).isNotNull();
        assertThat(rootProps.get(TrackableProperty.Turn)).isEqualTo(4);
        assertThat(rootProps.get(TrackableProperty.Phase)).isEqualTo(PhaseType.END_OF_TURN);
        assertThat(packet.getNewObjects().get(67108864)).containsKey(TrackableProperty.Name);
    }

    @Test
    public void bootstrapSnapshotAndApplyDeltaThroughGui() throws IOException {
        String input = """
                {"line":"hello","version":2}
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false}}}
                {"line":"delta","version":2,"sequenceNumber":1,"objectDeltas":{"805306375":{"Turn":2,"Phase":"END_OF_TURN","GameOver":true}}}
                {"line":"outcome","version":2,"outcome":"human"}
                """;
        StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            ProtocolGuiGame gui = new ProtocolGuiGame(noOpRemote());
            RustGameSession session = new RustGameSession(client, gui);

            session.startMatch(123L, "human-deck", "ai-deck", "Alice", "Bob");
            session.applyNextLine();

            GameView gameView = session.getGameView();
            assertThat(session.getTracker()).isNotNull();
            assertThat(gameView).isNotNull();
            assertThat(gameView.getTurn()).isEqualTo(1);
            assertThat(gameView.getPhase()).isEqualTo(PhaseType.MAIN1);
            assertThat(gameView.isGameOver()).isFalse();

            session.applyNextLine();
            assertThat(gameView.getTurn()).isEqualTo(2);
            assertThat(gameView.getPhase()).isEqualTo(PhaseType.END_OF_TURN);
            assertThat(gameView.isGameOver()).isTrue();
            assertThat(session.getLastSequence()).isEqualTo(1);

            session.applyNextLine();
            assertThat(session.getOutcome()).isEqualTo("human");
            assertThat(session.getError()).isNull();
        }

        List<String> lines = lines(output);
        assertThat(lines).hasSize(2);
        JsonObject hello = parse(lines.get(0));
        assertThat(hello.get("line").getAsString()).isEqualTo("hello");

        JsonObject start = parse(lines.get(1));
        assertThat(start.get("line").getAsString()).isEqualTo("start");
        assertThat(start.get("seed").getAsLong()).isEqualTo(123);
        assertThat(start.getAsJsonArray("decks").get(0).getAsString()).isEqualTo("human-deck");
        assertThat(start.getAsJsonArray("decks").get(1).getAsString()).isEqualTo("ai-deck");
        assertThat(start.getAsJsonArray("players").get(0).getAsJsonObject().get("kind").getAsString()).isEqualTo("human");
        assertThat(start.getAsJsonArray("players").get(1).getAsJsonObject().get("kind").getAsString()).isEqualTo("ai");
    }

    @Test
    public void readErrorLineThroughGui() throws IOException {
        String input = """
                {"line":"hello","version":2}
                {"line":"error","version":2,"message":"boom"}
                """;
        StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            ProtocolGuiGame gui = new ProtocolGuiGame(noOpRemote());
            RustGameSession session = new RustGameSession(client, gui);

            session.startMatch(1L, "deck-1", "deck-2", "Alice", "Bob");
            session.applyNextLine();

            assertThat(session.getError()).isEqualTo("boom");
            assertThat(session.getOutcome()).isNull();
        }
    }

    @Test
    public void encodeControllerActions() throws IOException {
        StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(""), output)) {
            RustGameController controller = new RustGameController(client);
            Tracker tracker = new Tracker();
            CardView card = new CardView(11, tracker);
            CardView other = new CardView(12, tracker);
            PlayerView player = new PlayerView(1, tracker);

            controller.selectButtonOk();
            assertThat(actionLine(output)).isEqualTo("Ok");

            controller.concede();
            assertThat(actionLine(output)).isEqualTo("Concede");

            controller.useMana((byte) 3);
            JsonObject useMana = actionObject(output);
            assertThat(useMana.get("color").getAsInt()).isEqualTo(3);

            controller.selectCard(card, List.of(other), null);
            JsonObject selectCard = actionObject(output);
            assertThat(selectCard.get("card").getAsInt()).isEqualTo(11);
            assertThat(selectCard.getAsJsonArray("otherCards").get(0).getAsInt()).isEqualTo(12);

            controller.selectPlayer(player, null);
            JsonObject selectPlayer = actionObject(output);
            assertThat(selectPlayer.get("player").getAsInt()).isEqualTo(1);

            controller.nextGameDecision(NextGameDecision.NEW);
            JsonObject nextGameDecision = actionObject(output);
            assertThat(nextGameDecision.get("decision").getAsString()).isEqualTo("NEW");

            controller.drawOfferAction(DrawOfferMessage.Action.OFFER);
            JsonObject drawOffer = actionObject(output);
            assertThat(drawOffer.get("action").getAsString()).isEqualTo("OFFER");

            controller.reorderHand(card, 4);
            JsonObject reorderHand = actionObject(output);
            assertThat(reorderHand.get("card").getAsInt()).isEqualTo(11);
            assertThat(reorderHand.get("index").getAsInt()).isEqualTo(4);
        }
    }

    @Test
    public void encodeYieldPrefAction() throws IOException {
        StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(""), output)) {
            RustGameController controller = new RustGameController(client);

            controller.setYieldPref(FPref.PLAYER_NAME, "Alice");

            JsonObject yieldUpdate = yieldUpdateObject(output);
            assertThat(yieldUpdate.get("pref").getAsString()).isEqualTo("PLAYER_NAME");
            assertThat(yieldUpdate.get("value").getAsString()).isEqualTo("Alice");
        }
    }

    @Test
    public void surfacePromptHandlesMulliganAttackSelectPlayerAndChooseMode() throws IOException {
        final String input = """
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40},"134217729":{"Name":"AI","Life":40},"67108874":{"Name":"Grizzly Bears"}},"prompt":{"kind":"MULLIGAN","playerId":0,"message":"Keep or mulligan?"}}
                {"line":"snapshot","version":2,"sequenceNumber":1,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"COMBAT_DECLARE_ATTACKERS","GameOver":false}},"prompt":{"kind":"ATTACK","playerId":0,"message":"Declare attackers","cardCandidates":[10],"minCount":0,"maxCount":1,"optional":true}}
                {"line":"snapshot","version":2,"sequenceNumber":2,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false}},"prompt":{"kind":"SELECT_PLAYER","playerId":0,"message":"Choose target player","playerCandidates":[1],"minCount":1,"maxCount":1,"optional":false}}
                {"line":"snapshot","version":2,"sequenceNumber":3,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false}},"prompt":{"kind":"CHOOSE_MODE","playerId":0,"message":"Choose a mode","stringCandidates":["Draw a card","Deal 3 damage"],"minCount":1,"maxCount":1,"optional":false}}
                """;
        final StringWriter output = new StringWriter();
        final IGuiGame gui = Mockito.mock(IGuiGame.class);
        Mockito.when(gui.getChoices(Mockito.eq("Choose a mode"), Mockito.eq(1), Mockito.eq(1), Mockito.anyList()))
                .thenReturn(List.of("Deal 3 damage"));

        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            // 1. MULLIGAN surfaces Keep/Mulligan buttons and ignores stray card clicks
            session.applyNextLine();
            final PlayerView human = new PlayerView(0, session.getTracker());
            final PlayerView ai = new PlayerView(1, session.getTracker());
            final CardView bear = new CardView(10, session.getTracker());
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 0, human);
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 1, ai);
            session.getTracker().putObj(TrackableTypes.CardViewType, 10, bear);
            session.surfacePrompt();
            Mockito.verify(gui).updateButtons(human, "Keep", "Mulligan", true, true, true);
            assertThat(controller.selectCard(bear, null, null)).isFalse();
            assertThat(output.toString()).isEmpty();

            // 2. ATTACK populates card selection candidates and allows clicking listed cards only
            session.applyNextLine();
            session.surfacePrompt();
            final ArgumentCaptor<Selection> selectionCaptor = ArgumentCaptor.forClass(Selection.class);
            Mockito.verify(gui, Mockito.atLeastOnce()).setSelection(selectionCaptor.capture());
            assertThat(selectionCaptor.getValue().cards()).containsExactly(bear);
            assertThat(controller.selectCard(new CardView(99, session.getTracker()), null, null)).isFalse();
            assertThat(output.toString()).isEmpty();
            assertThat(controller.selectCard(bear, null, null)).isTrue();
            assertThat(actionObject(output).get("card").getAsInt()).isEqualTo(10);

            // 3. SELECT_PLAYER populates player targets
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui, Mockito.atLeastOnce()).setSelection(selectionCaptor.capture());
            assertThat(selectionCaptor.getValue().targets()).containsExactly(ai);

            // 4. CHOOSE_MODE invokes getChoices and sends 1-based SelectAbility { ability: 2 }
            session.applyNextLine();
            session.surfacePrompt();
            final JsonObject sent = actionObject(output);
            assertThat(sent.get("ability").getAsInt()).isEqualTo(2);
        }
    }

    @Test
    public void passPriorityPromptsShowEndTurnAndCancelEndsTurnUntilNewPrompt() throws IOException {
        final String input = """
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"CONFIRM","playerId":0,"message":"Grizzly Bears is on the stack — press Ok to pass priority","optional":true}}
                {"line":"snapshot","version":2,"sequenceNumber":1,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40},"67108874":{"Name":"Grizzly Bears"}},"prompt":{"kind":"SELECT_CARD","playerId":0,"message":"You may act","cardCandidates":[10],"minCount":0,"maxCount":1,"optional":true}}
                {"line":"snapshot","version":2,"sequenceNumber":2,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"CONFIRM","playerId":0,"message":"May you gain 1 life?","optional":true}}
                {"line":"snapshot","version":2,"sequenceNumber":3,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40},"134217729":{"Name":"AI","Life":40}},"prompt":{"kind":"SELECT_PLAYER","playerId":0,"message":"Choose a target","playerCandidates":[1],"minCount":1,"maxCount":1,"optional":false}}
                """;
        final StringWriter output = new StringWriter();
        final IGuiGame gui = Mockito.mock(IGuiGame.class);
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            // 1. Pass-priority CONFIRM (no candidate pool): OK + End Turn, both enabled.
            session.applyNextLine();
            final PlayerView human = new PlayerView(0, session.getTracker());
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 0, human);
            session.surfacePrompt();
            Mockito.verify(gui).updateButtons(human, "OK", "End Turn", true, true, true);

            // Cancel in the End-Turn state arms SetAutoPassUntilEndOfTurn(true) + Ok (pass priority).
            controller.selectButtonCancel();
            List<String> written = lines(output);
            assertThat(written).hasSize(2);
            JsonObject autoPass = parse(written.get(0)).getAsJsonObject("action")
                    .getAsJsonObject("Yield").getAsJsonObject("update").getAsJsonObject("SetAutoPassUntilEndOfTurn");
            assertThat(autoPass.get("player").getAsInt()).isEqualTo(0);
            assertThat(autoPass.get("active").getAsBoolean()).isTrue();
            assertThat(parse(written.get(1)).get("action").getAsString()).isEqualTo("Ok");
            output.getBuffer().setLength(0);

            // The arm is cleared once sent: the next Cancel is a stray Cancel again.
            controller.selectButtonCancel();
            assertThat(actionLine(output)).isEqualTo("Cancel");

            // 2. Optional pass-priority SELECT_CARD (minCount 0) gets the same End Turn treatment.
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui, Mockito.times(2)).updateButtons(human, "OK", "End Turn", true, true, true);
            controller.selectButtonCancel();
            written = lines(output);
            assertThat(written).hasSize(2);
            autoPass = parse(written.get(0)).getAsJsonObject("action")
                    .getAsJsonObject("Yield").getAsJsonObject("update").getAsJsonObject("SetAutoPassUntilEndOfTurn");
            assertThat(autoPass.get("active").getAsBoolean()).isTrue();
            assertThat(parse(written.get(1)).get("action").getAsString()).isEqualTo("Ok");
            output.getBuffer().setLength(0);

            // 3. A fresh pass-priority CONFIRM re-arms the End Turn state.
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui, Mockito.times(3)).updateButtons(human, "OK", "End Turn", true, true, true);

            // 4. A new non-pass-priority prompt clears the armed End-Turn mode: Cancel stays plain.
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui).updateButtons(human, false, true, false);
            assertThat(output.toString()).isEmpty();
            controller.selectButtonCancel();
            assertThat(actionLine(output)).isEqualTo("Cancel");
            assertThat(output.toString()).isEmpty();
        }
    }

    @Test
    public void passPriorityUndoCountShowsUndoButtonAndCancelRewinds() throws IOException {
        final String input = """
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"SELECT_CARD","playerId":0,"message":"You may act","minCount":0,"maxCount":1,"optional":true,"undoCount":2}}
                {"line":"snapshot","version":2,"sequenceNumber":1,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"CONFIRM","playerId":0,"message":"Pass priority?","optional":true,"undoCount":1}}
                {"line":"snapshot","version":2,"sequenceNumber":2,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40},"134217729":{"Name":"AI","Life":40}},"prompt":{"kind":"SELECT_PLAYER","playerId":0,"message":"Choose a target","playerCandidates":[1],"minCount":1,"maxCount":1,"optional":false}}
                {"line":"snapshot","version":2,"sequenceNumber":3,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"CONFIRM","playerId":0,"message":"Pass priority?","optional":true}}
                """;
        final StringWriter output = new StringWriter();
        final IGuiGame gui = Mockito.mock(IGuiGame.class);
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final RustGameSession session = new RustGameSession(client, gui, controller);
            session.applyNextLine();
            final PlayerView human = new PlayerView(0, session.getTracker());
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 0, human);

            // 1. Pass-priority SELECT_CARD with undoCount=2: the second button
            //    reads "Undo (2)" (native InputPassPriority.showNormalPrompt)
            //    and Cancel rewinds with UndoLastAction instead of ending the
            //    turn.
            session.surfacePrompt();
            Mockito.verify(gui).updateButtons(human, "OK", "Undo (2)", true, true, true);
            controller.selectButtonCancel();
            assertThat(actionLine(output)).isEqualTo("UndoLastAction");
            output.getBuffer().setLength(0);

            // The undo arm is consumed by the dispatch: the next Cancel is plain.
            controller.selectButtonCancel();
            assertThat(actionLine(output)).isEqualTo("Cancel");
            output.getBuffer().setLength(0);

            // 2. Pass-priority CONFIRM with undoCount=1 gets the same treatment.
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui).updateButtons(human, "OK", "Undo (1)", true, true, true);

            // 3. A new prompt that arms neither state clears the undo arm:
            //    Cancel stays plain instead of rewinding.
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui).updateButtons(human, false, true, false);
            controller.selectButtonCancel();
            assertThat(actionLine(output)).isEqualTo("Cancel");
            output.getBuffer().setLength(0);

            // 4. Without undoCount the pass-priority CONFIRM keeps "End Turn":
            //    Cancel dispatches SetAutoPassUntilEndOfTurn + Ok.
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui).updateButtons(human, "OK", "End Turn", true, true, true);
            controller.selectButtonCancel();
            List<String> written = lines(output);
            assertThat(written).hasSize(2);
            JsonObject autoPass = parse(written.get(0)).getAsJsonObject("action")
                    .getAsJsonObject("Yield").getAsJsonObject("update").getAsJsonObject("SetAutoPassUntilEndOfTurn");
            assertThat(autoPass.get("player").getAsInt()).isEqualTo(0);
            assertThat(parse(written.get(1)).get("action").getAsString()).isEqualTo("Ok");
        }
    }

    @Test
    public void normalPassPrioritySelectCardClearsHighlightSelectionWhileClicksStillWork() throws IOException {
        final String input = """
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"SELECT_CARD","playerId":0,"message":"Main phase — you may act","cardCandidates":[10,11],"minCount":0,"maxCount":1,"optional":true}}
                """;
        final StringWriter output = new StringWriter();
        final IGuiGame gui = Mockito.mock(IGuiGame.class);
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            session.applyNextLine();
            final PlayerView human = new PlayerView(0, session.getTracker());
            final CardView bear = new CardView(10, session.getTracker());
            bear.set(TrackableProperty.Zone, ZoneType.Battlefield);
            final CardView bolt = new CardView(11, session.getTracker());
            bolt.set(TrackableProperty.Zone, ZoneType.Hand);
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 0, human);
            session.getTracker().putObj(TrackableTypes.CardViewType, 10, bear);
            session.getTracker().putObj(TrackableTypes.CardViewType, 11, bolt);
            session.surfacePrompt();

            // Native InputPassPriority marks no cards: Swing must not paint
            // highlight borders around every playable card in Main1/Main2.
            final ArgumentCaptor<Selection> selectionCaptor = ArgumentCaptor.forClass(Selection.class);
            Mockito.verify(gui, Mockito.atLeastOnce()).setSelection(selectionCaptor.capture());
            assertThat(selectionCaptor.getAllValues()).containsExactly(Selection.NONE);
            // The pass-priority End Turn treatment is unchanged.
            Mockito.verify(gui).updateButtons(human, "OK", "End Turn", true, true, true);
            // Clicking playable cards works identically to native Java Forge:
            // the controller's allowed-selection filter still accepts candidates.
            assertThat(controller.selectCard(bear, null, null)).isTrue();
            assertThat(actionObject(output).get("card").getAsInt()).isEqualTo(10);
            assertThat(controller.selectCard(new CardView(99, session.getTracker()), null, null)).isFalse();
        }
    }

    @Test
    public void explicitTargetAttackAndBlockPromptsKeepCardSelectionMarks() throws IOException {
        final String input = """
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"SELECT_CARD","playerId":0,"message":"Destroy target creature","cardCandidates":[10],"minCount":1,"maxCount":1,"optional":false}}
                {"line":"snapshot","version":2,"sequenceNumber":1,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"COMBAT_DECLARE_ATTACKERS","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"ATTACK","playerId":0,"message":"Declare attackers","cardCandidates":[10],"minCount":0,"maxCount":1,"optional":true}}
                {"line":"snapshot","version":2,"sequenceNumber":2,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"COMBAT_DECLARE_BLOCKERS","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"BLOCK","playerId":0,"message":"Declare blockers","cardCandidates":[10],"minCount":0,"maxCount":1,"optional":true}}
                """;
        final StringWriter output = new StringWriter();
        final IGuiGame gui = Mockito.mock(IGuiGame.class);
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            session.applyNextLine();
            final PlayerView human = new PlayerView(0, session.getTracker());
            final CardView bear = new CardView(10, session.getTracker());
            bear.set(TrackableProperty.Zone, ZoneType.Battlefield);
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 0, human);
            session.getTracker().putObj(TrackableTypes.CardViewType, 10, bear);
            final ArgumentCaptor<Selection> selectionCaptor = ArgumentCaptor.forClass(Selection.class);

            // Required (non-optional) SELECT_CARD target: selection marks the cards.
            session.surfacePrompt();
            Mockito.verify(gui, Mockito.atLeastOnce()).setSelection(selectionCaptor.capture());
            assertThat(selectionCaptor.getValue()).isNotEqualTo(Selection.NONE);
            assertThat(selectionCaptor.getValue().cards()).containsExactly(bear);
            assertThat(selectionCaptor.getValue().min()).isEqualTo(1);

            // ATTACK: selection marks the candidate attackers.
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui, Mockito.atLeastOnce()).setSelection(selectionCaptor.capture());
            assertThat(selectionCaptor.getValue()).isNotEqualTo(Selection.NONE);
            assertThat(selectionCaptor.getValue().cards()).containsExactly(bear);

            // BLOCK: selection marks the candidate blockers.
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui, Mockito.atLeastOnce()).setSelection(selectionCaptor.capture());
            assertThat(selectionCaptor.getValue()).isNotEqualTo(Selection.NONE);
            assertThat(selectionCaptor.getValue().cards()).containsExactly(bear);
        }
    }

    @Test
    public void confirmWithYesNoCandidatesRendersLabeledButtonsAnsweredWithOkOrCancel() throws IOException {
        final String input = """
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"CONFIRM","playerId":0,"message":"May you gain 2 life?","stringCandidates":["Yes","No"],"optional":true}}
                """;
        final StringWriter output = new StringWriter();
        final IGuiGame gui = Mockito.mock(IGuiGame.class);
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            session.applyNextLine();
            final PlayerView human = new PlayerView(0, session.getTracker());
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 0, human);
            session.surfacePrompt();
            Mockito.verify(gui).updateButtons(human, "Yes", "No", true, true, true);

            // Yes = Ok resolves the trigger; No = plain Cancel skips it (no End-Turn arming).
            controller.selectButtonOk();
            assertThat(actionLine(output)).isEqualTo("Ok");
            controller.selectButtonCancel();
            assertThat(actionLine(output)).isEqualTo("Cancel");
            assertThat(output.toString()).isEmpty();
        }
    }

    @Test
    public void attackPromptTogglesAlphaStrikeAndCallBackWhileBlockDisablesCancel() throws IOException {
        final String input = """
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"COMBAT_DECLARE_ATTACKERS","GameOver":false},"134217728":{"Name":"You","Life":40},"134217729":{"Name":"AI","Life":40},"67108874":{"Name":"Grizzly Bears"}},"prompt":{"kind":"ATTACK","playerId":0,"message":"Declare attackers","cardCandidates":[10],"minCount":0,"maxCount":1,"optional":true}}
                {"line":"snapshot","version":2,"sequenceNumber":1,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"COMBAT_DECLARE_ATTACKERS","GameOver":false},"134217728":{"Name":"You","Life":40},"134217729":{"Name":"AI","Life":40},"67108874":{"Name":"Grizzly Bears"}},"prompt":{"kind":"ATTACK","playerId":0,"message":"Declare attackers","cardCandidates":[10],"minCount":0,"maxCount":1,"optional":true}}
                {"line":"snapshot","version":2,"sequenceNumber":2,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"COMBAT_DECLARE_ATTACKERS","GameOver":false},"134217728":{"Name":"You","Life":40},"134217729":{"Name":"AI","Life":40},"67108874":{"Name":"Grizzly Bears"}},"prompt":{"kind":"ATTACK","playerId":0,"message":"Declare attackers","cardCandidates":[10],"minCount":0,"maxCount":1,"optional":true}}
                {"line":"snapshot","version":2,"sequenceNumber":3,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"COMBAT_DECLARE_BLOCKERS","GameOver":false},"134217728":{"Name":"You","Life":40},"134217729":{"Name":"AI","Life":40},"67108874":{"Name":"Grizzly Bears"}},"prompt":{"kind":"BLOCK","playerId":0,"message":"Declare blockers","cardCandidates":[10],"minCount":0,"maxCount":1,"optional":true}}
                """;
        final StringWriter output = new StringWriter();
        final IGuiGame gui = Mockito.mock(IGuiGame.class);
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            // 1. Fresh ATTACK prompt (nothing staged): native InputAttack's second
            //    button reads "Alpha Strike" (lblAlphaStrike), both enabled, focus OK.
            session.applyNextLine();
            final PlayerView human = new PlayerView(0, session.getTracker());
            final CardView bear = new CardView(10, session.getTracker());
            bear.set(TrackableProperty.Zone, ZoneType.Battlefield);
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 0, human);
            session.getTracker().putObj(TrackableTypes.CardViewType, 10, bear);
            session.surfacePrompt();
            Mockito.verify(gui).updateButtons(human, "OK", "Alpha Strike", true, true, true);

            // 2. Nothing staged → Cancel alpha strikes (native InputAttack.onCancel).
            controller.selectButtonCancel();
            assertThat(actionLine(output)).isEqualTo("AlphaStrike");

            // 3. The re-emitted ATTACK prompt re-arms with an empty mirror; a
            //    click stages the creature (the session toggles its staging).
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui, Mockito.times(2)).updateButtons(human, "OK", "Alpha Strike", true, true, true);
            assertThat(controller.selectCard(bear, null, null)).isTrue();
            assertThat(actionObject(output).get("card").getAsInt()).isEqualTo(10);

            // 4. The next re-emit reads "Call Back" (lblCallBack) — staging mirrored.
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui).updateButtons(human, "OK", "Call Back", true, true, true);

            // 5. Staged → Cancel recalls every staged attacker (session clears staging).
            controller.selectButtonCancel();
            assertThat(actionLine(output)).isEqualTo("Cancel");

            // 6. BLOCK: native InputBlock enables OK but disables Cancel
            //    (lblOK/lblCancel, focus OK); staged blockers are recalled by
            //    re-clicking them, and the session treats Cancel as a stray re-emit.
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui).updateButtons(human, true, false, true);
        }
    }

    @Test
    public void okDuringAttackConsumesStagingMirrorSoReEmittedPromptReadsAlphaStrike() throws IOException {
        final String input = """
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"COMBAT_DECLARE_ATTACKERS","GameOver":false},"134217728":{"Name":"You","Life":40},"134217729":{"Name":"AI","Life":40},"67108874":{"Name":"Grizzly Bears"}},"prompt":{"kind":"ATTACK","playerId":0,"message":"Declare attackers","cardCandidates":[10],"minCount":0,"maxCount":1,"optional":true}}
                {"line":"snapshot","version":2,"sequenceNumber":1,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"COMBAT_DECLARE_ATTACKERS","GameOver":false},"134217728":{"Name":"You","Life":40},"134217729":{"Name":"AI","Life":40},"67108874":{"Name":"Grizzly Bears"}},"prompt":{"kind":"ATTACK","playerId":0,"message":"Declare attackers","cardCandidates":[10],"minCount":0,"maxCount":1,"optional":true}}
                {"line":"snapshot","version":2,"sequenceNumber":2,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"COMBAT_DECLARE_ATTACKERS","GameOver":false},"134217728":{"Name":"You","Life":40},"134217729":{"Name":"AI","Life":40},"67108874":{"Name":"Grizzly Bears"}},"prompt":{"kind":"ATTACK","playerId":0,"message":"Declare attackers","cardCandidates":[10],"minCount":0,"maxCount":1,"optional":true}}
                """;
        final StringWriter output = new StringWriter();
        final IGuiGame gui = Mockito.mock(IGuiGame.class);
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            session.applyNextLine();
            final PlayerView human = new PlayerView(0, session.getTracker());
            final CardView bear = new CardView(10, session.getTracker());
            bear.set(TrackableProperty.Zone, ZoneType.Battlefield);
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 0, human);
            session.getTracker().putObj(TrackableTypes.CardViewType, 10, bear);
            session.surfacePrompt();

            // Stage a creature; the re-emitted ATTACK prompt reads "Call Back".
            assertThat(controller.selectCard(bear, null, null)).isTrue();
            assertThat(actionObject(output).get("card").getAsInt()).isEqualTo(10);
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui).updateButtons(human, "OK", "Call Back", true, true, true);

            // Ok confirms the staged attackers (an engine rejection re-offers the
            // prompt); the mirror is consumed either way, so the re-emit reads
            // "Alpha Strike" again.
            controller.selectButtonOk();
            assertThat(actionLine(output)).isEqualTo("Ok");
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui, Mockito.times(2)).updateButtons(human, "OK", "Alpha Strike", true, true, true);
        }
    }

    @Test
    public void attackStagingMirrorIgnoresOpponentPlaneswalkerDefenderClicks() throws IOException {
        final String input = """
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"COMBAT_DECLARE_ATTACKERS","GameOver":false},"134217728":{"Name":"You","Life":40},"134217729":{"Name":"AI","Life":40},"67108874":{"Name":"Grizzly Bears"},"67108875":{"Name":"Jace, Memorial Genius"}},"prompt":{"kind":"ATTACK","playerId":0,"message":"Declare attackers","cardCandidates":[10,12],"minCount":0,"maxCount":2,"optional":true}}
                {"line":"snapshot","version":2,"sequenceNumber":1,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"COMBAT_DECLARE_ATTACKERS","GameOver":false},"134217728":{"Name":"You","Life":40},"134217729":{"Name":"AI","Life":40},"67108874":{"Name":"Grizzly Bears"},"67108875":{"Name":"Jace, Memorial Genius"}},"prompt":{"kind":"ATTACK","playerId":0,"message":"Declare attackers","cardCandidates":[10,12],"minCount":0,"maxCount":2,"optional":true}}
                {"line":"snapshot","version":2,"sequenceNumber":2,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"COMBAT_DECLARE_ATTACKERS","GameOver":false},"134217728":{"Name":"You","Life":40},"134217729":{"Name":"AI","Life":40},"67108874":{"Name":"Grizzly Bears"},"67108875":{"Name":"Jace, Memorial Genius"}},"prompt":{"kind":"ATTACK","playerId":0,"message":"Declare attackers","cardCandidates":[10,12],"minCount":0,"maxCount":2,"optional":true}}
                {"line":"snapshot","version":2,"sequenceNumber":3,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"COMBAT_DECLARE_ATTACKERS","GameOver":false},"134217728":{"Name":"You","Life":40},"134217729":{"Name":"AI","Life":40},"67108874":{"Name":"Grizzly Bears"},"67108875":{"Name":"Jace, Memorial Genius"}},"prompt":{"kind":"ATTACK","playerId":0,"message":"Declare attackers","cardCandidates":[10,12],"minCount":0,"maxCount":2,"optional":true}}
                """;
        final StringWriter output = new StringWriter();
        final IGuiGame gui = Mockito.mock(IGuiGame.class);
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            // 1. The ATTACK prompt offers the human's Grizzly Bears AND the AI's
            //    planeswalker as a defender click (CR 508.1b: an attacking
            //    creature may be redirected to a planeswalker the defender
            //    controls; stage_attackers sets that defender server-side).
            session.applyNextLine();
            final PlayerView human = new PlayerView(0, session.getTracker());
            final PlayerView ai = new PlayerView(1, session.getTracker());
            final CardView bear = new CardView(10, session.getTracker());
            bear.set(TrackableProperty.Zone, ZoneType.Battlefield);
            bear.set(TrackableProperty.Controller, human);
            final CardView jace = new CardView(12, session.getTracker());
            jace.set(TrackableProperty.Zone, ZoneType.Battlefield);
            jace.set(TrackableProperty.Controller, ai);
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 0, human);
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 1, ai);
            session.getTracker().putObj(TrackableTypes.CardViewType, 10, bear);
            session.getTracker().putObj(TrackableTypes.CardViewType, 12, jace);
            session.surfacePrompt();
            Mockito.verify(gui).updateButtons(human, "OK", "Alpha Strike", true, true, true);

            // 2. Clicking the opponent planeswalker is a defender click: the
            //    SelectCard goes out, but no attacker is staged — the
            //    re-emitted prompt still reads "Alpha Strike".
            assertThat(controller.selectCard(jace, null, null)).isTrue();
            assertThat(actionObject(output).get("card").getAsInt()).isEqualTo(12);
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui, Mockito.times(2)).updateButtons(human, "OK", "Alpha Strike", true, true, true);

            // 3. With nothing staged, Cancel alpha strikes instead of recalling
            //    — a defender click must not flip the button to "Call Back".
            controller.selectButtonCancel();
            assertThat(actionLine(output)).isEqualTo("AlphaStrike");

            // 4. The human's own creature still stages normally: the re-emit
            //    reads "Call Back" (lblCallBack).
            session.applyNextLine();
            session.surfacePrompt();
            assertThat(controller.selectCard(bear, null, null)).isTrue();
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui).updateButtons(human, "OK", "Call Back", true, true, true);
        }
    }

    @Test
    public void attackStagingSurvivesIntermediateCombatDeltaUntilReEmittedSnapshot() throws IOException {
        final int p0Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 0);
        final int p1Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 1);
        final int cardKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 10);
        final String input = String.format("""
                {"line":"hello","version":2}
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"DeclareAttackers","PlayerTurn":0,"Players":[0,1],"GameOver":false,"CombatView":{"bandAttackerIds":[],"bandDefenderRefs":[],"bandBlockerIds":[],"bandPlannedBlockerIds":[]}},"%d":{"Name":"You","Life":40,"Hand":[],"Battlefield":[10]},"%d":{"Name":"AI","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Name":"Grizzly Bears","Owner":0,"Controller":0,"Zone":"Battlefield"}},"prompt":{"kind":"ATTACK","playerId":0,"message":"Declare attackers","cardCandidates":[10],"minCount":0,"maxCount":1,"optional":true}}
                {"line":"delta","version":2,"sequenceNumber":1,"objectDeltas":{"%d":{"CombatView":{"bandAttackerIds":[[10]],"bandDefenderRefs":[[1,1]],"bandBlockerIds":[null],"bandPlannedBlockerIds":[null]}}}}
                {"line":"snapshot","version":2,"sequenceNumber":2,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"DeclareAttackers","PlayerTurn":0,"Players":[0,1],"GameOver":false,"CombatView":{"bandAttackerIds":[[10]],"bandDefenderRefs":[[1,1]],"bandBlockerIds":[null],"bandPlannedBlockerIds":[null]}},"%d":{"Name":"You","Life":40,"Hand":[],"Battlefield":[10]},"%d":{"Name":"AI","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Name":"Grizzly Bears","Owner":0,"Controller":0,"Zone":"Battlefield","Attacking":true,"Tapped":true}},"prompt":{"kind":"ATTACK","playerId":0,"message":"Declare attackers","cardCandidates":[10],"minCount":0,"maxCount":1,"optional":true}}
                """, ROOT_KEY, p0Key, p1Key, cardKey, ROOT_KEY, ROOT_KEY, p0Key, p1Key, cardKey);

        final StringWriter output = new StringWriter();
        final ProtocolGuiGame gui = Mockito.spy(new ProtocolGuiGame(noOpRemote()));
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            session.startMatch(1L, "d0", "d1", "Alice", "Bob");
            session.applyNextLine();
            session.notifyViewOpened();
            session.syncMatchChrome();
            session.surfacePrompt();
            final PlayerView human = session.getTracker().getObj(TrackableTypes.PlayerViewType, 0);
            Mockito.verify(gui).updateButtons(human, "OK", "Alpha Strike", true, true, true);

            // Stage the bear; the SelectCard goes out and the mirror tracks it.
            final CardView bear = session.getTracker().getObj(TrackableTypes.CardViewType, 10);
            assertThat(controller.selectCard(bear, null, null)).isTrue();

            // The intermediate delta carries the server's live CombatView with
            // the staged attacker: combat repaints (showCombat) on the delta
            // alone, before any re-emitted snapshot.
            session.applyNextLine();
            session.syncMatchChrome();
            assertThat(session.getGameView().getCombat().getNumAttackers()).isEqualTo(1);
            Mockito.verify(gui, Mockito.times(2)).showCombat();

            // The delta must NOT clear the staging mirror (the launcher only
            // surfaces prompts on snapshots): the re-emitted ATTACK prompt
            // still reads "Call Back".
            assertThat(controller.hasStagedAttackers()).isTrue();
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui).updateButtons(human, "OK", "Call Back", true, true, true);
        }
    }

    @Test
    public void blockStagingKeepsPromptUpAndCallBackTracksStagedBlockers() throws IOException {
        final int p0Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 0);
        final int p1Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 1);
        final int cardKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 10);
        final int attackerKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 11);
        final String input = String.format("""
                {"line":"hello","version":2}
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"DeclareBlockers","PlayerTurn":1,"Players":[0,1],"GameOver":false,"CombatView":{"bandAttackerIds":[],"bandDefenderRefs":[],"bandBlockerIds":[],"bandPlannedBlockerIds":[]}},"%d":{"Name":"You","Life":40,"Hand":[],"Battlefield":[10]},"%d":{"Name":"AI","Life":40,"Hand":[],"Battlefield":[11]},"%d":{"Name":"Grizzly Bears","Owner":0,"Controller":0,"Zone":"Battlefield"},"%d":{"Name":"Elvish Warrior","Owner":1,"Controller":1,"Zone":"Battlefield","Attacking":true}},"prompt":{"kind":"BLOCK","playerId":0,"message":"Declare blockers","cardCandidates":[10],"minCount":0,"maxCount":1,"optional":true}}
                {"line":"delta","version":2,"sequenceNumber":1,"objectDeltas":{"%d":{"CombatView":{"bandAttackerIds":[[11]],"bandDefenderRefs":[[1,0]],"bandBlockerIds":[null],"bandPlannedBlockerIds":[[10]]}}}}
                {"line":"snapshot","version":2,"sequenceNumber":2,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"DeclareBlockers","PlayerTurn":1,"Players":[0,1],"GameOver":false,"CombatView":{"bandAttackerIds":[[11]],"bandDefenderRefs":[[1,0]],"bandBlockerIds":[null],"bandPlannedBlockerIds":[[10]]}},"%d":{"Name":"You","Life":40,"Hand":[],"Battlefield":[10]},"%d":{"Name":"AI","Life":40,"Hand":[],"Battlefield":[11]},"%d":{"Name":"Grizzly Bears","Owner":0,"Controller":0,"Zone":"Battlefield"},"%d":{"Name":"Elvish Warrior","Owner":1,"Controller":1,"Zone":"Battlefield","Attacking":true}},"prompt":{"kind":"BLOCK","playerId":0,"message":"Declare blockers","cardCandidates":[10],"minCount":0,"maxCount":1,"optional":true}}
                """, ROOT_KEY, p0Key, p1Key, cardKey, attackerKey, ROOT_KEY, ROOT_KEY, p0Key, p1Key, cardKey, attackerKey);

        final StringWriter output = new StringWriter();
        final ProtocolGuiGame gui = Mockito.spy(new ProtocolGuiGame(noOpRemote()));
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final int[] hookCalls = {0};
            controller.setOnActionSent(() -> hookCalls[0]++);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            session.startMatch(1L, "d0", "d1", "Alice", "Bob");
            output.getBuffer().setLength(0); // drop the hello/start handshake lines
            session.applyNextLine();
            session.notifyViewOpened();
            session.surfacePrompt();
            final PlayerView human = session.getTracker().getObj(TrackableTypes.PlayerViewType, 0);
            // Native InputBlock parity: with nothing staged, Cancel stays disabled.
            Mockito.verify(gui).updateButtons(human, true, false, true);

            // Blocker clicks during BLOCK route through sendControlAction, so
            // the prompt UI is never cleared for even a frame.
            final CardView blocker = session.getTracker().getObj(TrackableTypes.CardViewType, 10);
            assertThat(controller.selectCard(blocker, null, null)).isTrue();
            assertThat(actionObject(output).get("card").getAsInt()).isEqualTo(10);
            assertThat(hookCalls[0]).isZero();

            // The server re-emits the BLOCK prompt with the planned blocker in
            // the live CombatView: the second button becomes a functional
            // "Call Back" that recalls every staged blocker.
            session.applyNextLine();
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui).updateButtons(human, "OK", "Call Back", true, true, true);

            controller.selectButtonCancel();
            assertThat(actionLine(output)).isEqualTo("Cancel");
        }
    }

    @Test
    public void attackStagingRoutesSelectPlayerThroughControlAction() throws IOException {
        final int p0Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 0);
        final int p1Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 1);
        final int cardKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 10);
        final String input = String.format("""
                {"line":"hello","version":2}
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"DeclareAttackers","PlayerTurn":0,"Players":[0,1],"GameOver":false,"CombatView":{"bandAttackerIds":[],"bandDefenderRefs":[],"bandBlockerIds":[],"bandPlannedBlockerIds":[]}},"%d":{"Name":"You","Life":40,"Hand":[],"Battlefield":[10]},"%d":{"Name":"AI","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Name":"Grizzly Bears","Owner":0,"Controller":0,"Zone":"Battlefield"}},"prompt":{"kind":"ATTACK","playerId":0,"message":"Declare attackers","cardCandidates":[10],"playerCandidates":[1],"minCount":0,"maxCount":1,"optional":true}}
                {"line":"snapshot","version":2,"sequenceNumber":1,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"MAIN1","PlayerTurn":0,"Players":[0,1],"GameOver":false},"%d":{"Name":"You","Life":40,"Hand":[],"Battlefield":[10]},"%d":{"Name":"AI","Life":40,"Hand":[],"Battlefield":[]}},"prompt":{"kind":"SELECT_PLAYER","playerId":0,"message":"Lightning Bolt - select a player","playerCandidates":[1],"minCount":1,"maxCount":1,"optional":false}}
                """, ROOT_KEY, p0Key, p1Key, cardKey, ROOT_KEY, p0Key, p1Key);

        final StringWriter output = new StringWriter();
        final ProtocolGuiGame gui = Mockito.spy(new ProtocolGuiGame(noOpRemote()));
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final int[] hookCalls = {0};
            controller.setOnActionSent(() -> hookCalls[0]++);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            session.startMatch(1L, "d0", "d1", "Alice", "Bob");
            output.getBuffer().setLength(0); // drop the hello/start handshake lines
            session.applyNextLine();
            session.notifyViewOpened();
            session.surfacePrompt();
            final PlayerView ai = session.getTracker().getObj(TrackableTypes.PlayerViewType, 1);

            // While ATTACK staging is armed, a defender click routes through
            // sendControlAction: the SelectPlayer goes out but the
            // prompt-clearing hook never fires, so the prompt UI stays up.
            controller.selectPlayer(ai, null);
            assertThat(actionObject(output).get("player").getAsInt()).isEqualTo(1);
            assertThat(hookCalls[0]).isZero();

            // Once the ATTACK prompt is gone, the staging route is released:
            // a normal target click fires the hook again.
            output.getBuffer().setLength(0);
            session.applyNextLine();
            session.surfacePrompt();
            controller.selectPlayer(ai, null);
            assertThat(actionObject(output).get("player").getAsInt()).isEqualTo(1);
            assertThat(hookCalls[0]).isEqualTo(1);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void combatDeltaUpdatesCombatantCardPanelsThroughChrome() throws IOException {
        final int p0Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 0);
        final int p1Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 1);
        final int cardKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 10);
        final String input = String.format("""
                {"line":"hello","version":2}
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"DeclareAttackers","PlayerTurn":0,"Players":[0,1],"GameOver":false,"CombatView":{"bandAttackerIds":[],"bandDefenderRefs":[],"bandBlockerIds":[],"bandPlannedBlockerIds":[]}},"%d":{"Name":"You","Life":40,"Hand":[],"Battlefield":[10]},"%d":{"Name":"AI","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Name":"Grizzly Bears","Owner":0,"Controller":0,"Zone":"Battlefield"}},"prompt":{"kind":"ATTACK","playerId":0,"message":"Declare attackers","cardCandidates":[10],"minCount":0,"maxCount":1,"optional":true}}
                {"line":"delta","version":2,"sequenceNumber":1,"objectDeltas":{"%d":{"CombatView":{"bandAttackerIds":[[10]],"bandDefenderRefs":[[1,1]],"bandBlockerIds":[null],"bandPlannedBlockerIds":[null]}}}}
                """, ROOT_KEY, p0Key, p1Key, cardKey, ROOT_KEY);

        final StringWriter output = new StringWriter();
        final ProtocolGuiGame gui = Mockito.spy(new ProtocolGuiGame(noOpRemote()));
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            session.startMatch(1L, "d0", "d1", "Alice", "Bob");
            session.applyNextLine();
            session.notifyViewOpened();
            session.syncMatchChrome();
            final CardView bear = session.getTracker().getObj(TrackableTypes.CardViewType, 10);
            Mockito.clearInvocations(gui);

            // The combat delta changes the root CombatView bands only: chrome
            // repaints the combat arcs and refreshes the attacker's card panel
            // immediately (red attack arrow + staged state), without waiting
            // for a re-emitted snapshot. The defender is a PlayerView, so only
            // the bear card repaints.
            session.applyNextLine();
            session.syncMatchChrome();

            Mockito.verify(gui).showCombat();
            final ArgumentCaptor<Iterable<CardView>> cardCaptor = ArgumentCaptor.forClass(Iterable.class);
            Mockito.verify(gui).updateCards(cardCaptor.capture());
            final List<CardView> cards = new ArrayList<>();
            for (final CardView cv : cardCaptor.getValue()) {
                cards.add(cv);
            }
            assertThat(cards).containsExactly(bear);
        }
    }

    @Test
    public void selectCardWithOffTabletopCandidatesOpensModalPickerAndSendsSelectCard() throws IOException {
        final String input = """
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"SELECT_CARD","playerId":0,"message":"Search your library","cardCandidates":[10,11],"minCount":1,"maxCount":2,"optional":false}}
                {"line":"snapshot","version":2,"sequenceNumber":1,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"SELECT_CARD","playerId":0,"message":"Choose a creature","cardCandidates":[12],"minCount":1,"maxCount":1,"optional":false}}
                """;
        final StringWriter output = new StringWriter();
        final IGuiGame gui = Mockito.mock(IGuiGame.class);
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            // 1. Library candidates are hidden on the tabletop: answer via the modal picker.
            session.applyNextLine();
            final PlayerView human = new PlayerView(0, session.getTracker());
            final CardView expanse = new CardView(10, session.getTracker());
            expanse.set(TrackableProperty.Zone, ZoneType.Library);
            final CardView island = new CardView(11, session.getTracker());
            island.set(TrackableProperty.Zone, ZoneType.Library);
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 0, human);
            session.getTracker().putObj(TrackableTypes.CardViewType, 10, expanse);
            session.getTracker().putObj(TrackableTypes.CardViewType, 11, island);
            Mockito.when(gui.getChoices(Mockito.eq("Search your library"), Mockito.eq(1), Mockito.eq(2), Mockito.anyList()))
                    .thenReturn(List.of(expanse, island));
            session.surfacePrompt();
            final JsonObject selectCard = actionObject(output);
            assertThat(selectCard.get("card").getAsInt()).isEqualTo(10);
            assertThat(selectCard.getAsJsonArray("otherCards").get(0).getAsInt()).isEqualTo(11);

            // 2. A Battlefield candidate stays clickable on the tabletop: no modal picker.
            output.getBuffer().setLength(0);
            session.applyNextLine();
            final CardView bear = new CardView(12, session.getTracker());
            bear.set(TrackableProperty.Zone, ZoneType.Battlefield);
            session.getTracker().putObj(TrackableTypes.CardViewType, 12, bear);
            session.surfacePrompt();
            Mockito.verify(gui, Mockito.never()).getChoices(
                    Mockito.eq("Choose a creature"), Mockito.anyInt(), Mockito.anyInt(), Mockito.anyList());
            Mockito.verify(gui).updateButtons(human, false, true, false);
            assertThat(output.toString()).isEmpty();
            assertThat(controller.selectCard(bear, null, null)).isTrue();
        }
    }

    @Test
    public void selectPlayerAnyTargetPromptMarksAndAcceptsCardCandidatesAlongsidePlayers() throws IOException {
        // The wire contract for an "any target" spell (Lightning Bolt): a
        // SELECT_PLAYER prompt that also carries the creature/planeswalker
        // candidates, so Swing must let the human click either kind of target.
        final String input = """
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40},"134217729":{"Name":"AI","Life":40}},"prompt":{"kind":"SELECT_PLAYER","playerId":0,"message":"Lightning Bolt (123) - Select any target","playerCandidates":[1],"cardCandidates":[10],"minCount":1,"maxCount":1,"optional":false}}
                """;
        final StringWriter output = new StringWriter();
        final IGuiGame gui = Mockito.mock(IGuiGame.class);
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            session.applyNextLine();
            final PlayerView human = new PlayerView(0, session.getTracker());
            final PlayerView ai = new PlayerView(1, session.getTracker());
            final CardView bear = new CardView(10, session.getTracker());
            bear.set(TrackableProperty.Zone, ZoneType.Battlefield);
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 0, human);
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 1, ai);
            session.getTracker().putObj(TrackableTypes.CardViewType, 10, bear);
            session.surfacePrompt();

            // The Selection marks both the player targets and the card candidates.
            final ArgumentCaptor<Selection> selectionCaptor = ArgumentCaptor.forClass(Selection.class);
            Mockito.verify(gui, Mockito.atLeastOnce()).setSelection(selectionCaptor.capture());
            assertThat(selectionCaptor.getValue().targets()).containsExactly(ai);
            assertThat(selectionCaptor.getValue().cards()).containsExactly(bear);
            assertThat(selectionCaptor.getValue().actionable()).containsExactly(bear);

            // Clicking the creature target sends SelectCard (the Rust session
            // accepts either answer while target selection is pending)...
            assertThat(controller.selectCard(bear, null, null)).isTrue();
            assertThat(actionObject(output).get("card").getAsInt()).isEqualTo(10);
            // ...and clicking the player target still sends SelectPlayer.
            controller.selectPlayer(ai, null);
            assertThat(actionObject(output).get("player").getAsInt()).isEqualTo(1);
            // A non-candidate card stays unclickable.
            assertThat(controller.selectCard(new CardView(99, session.getTracker()), null, null)).isFalse();
        }
    }

    @Test
    public void passPrioritySelectCardWithGraveyardFlashbackCandidateKeepsTabletopNotModal() throws IOException {
        // A main-phase pass-priority stop whose candidates include a Flashback
        // card in the Graveyard must NOT hijack into the modal picker: native
        // InputPassPriority keeps the tabletop, marks no cards, and the
        // graveyard click still routes through the controller.
        final String input = """
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"SELECT_CARD","playerId":0,"message":"Main phase — you may act","cardCandidates":[10,11],"minCount":0,"maxCount":1,"optional":true}}
                """;
        final StringWriter output = new StringWriter();
        final IGuiGame gui = Mockito.mock(IGuiGame.class);
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            session.applyNextLine();
            final PlayerView human = new PlayerView(0, session.getTracker());
            final CardView bolt = new CardView(10, session.getTracker());
            bolt.set(TrackableProperty.Zone, ZoneType.Hand);
            final CardView flashback = new CardView(11, session.getTracker());
            flashback.set(TrackableProperty.Zone, ZoneType.Graveyard);
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 0, human);
            session.getTracker().putObj(TrackableTypes.CardViewType, 10, bolt);
            session.getTracker().putObj(TrackableTypes.CardViewType, 11, flashback);
            session.surfacePrompt();

            // No modal picker: the pass-priority stop stays on the tabletop.
            Mockito.verify(gui, Mockito.never()).getChoices(
                    Mockito.anyString(), Mockito.anyInt(), Mockito.anyInt(), Mockito.anyList());
            // Native InputPassPriority marks no cards.
            final ArgumentCaptor<Selection> selectionCaptor = ArgumentCaptor.forClass(Selection.class);
            Mockito.verify(gui, Mockito.atLeastOnce()).setSelection(selectionCaptor.capture());
            assertThat(selectionCaptor.getAllValues()).containsExactly(Selection.NONE);
            // The End Turn treatment is unchanged.
            Mockito.verify(gui).updateButtons(human, "OK", "End Turn", true, true, true);
            // Playable hand cards and the graveyard Flashback card both stay
            // clickable through the controller's allowed-selection filter.
            assertThat(controller.selectCard(bolt, null, null)).isTrue();
            assertThat(actionObject(output).get("card").getAsInt()).isEqualTo(10);
            assertThat(controller.selectCard(flashback, null, null)).isTrue();
            assertThat(actionObject(output).get("card").getAsInt()).isEqualTo(11);
        }
    }

    @Test
    public void passPrioritySelectCardWithAllOffTabletopCandidatesStillOpensModalPicker() throws IOException {
        // When every candidate of an optional stop is hidden (a MayPlay card in
        // Exile), no tabletop click can land, so the modal picker is still the
        // only way to answer.
        final String input = """
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"SELECT_CARD","playerId":0,"message":"May you play this card?","cardCandidates":[10],"minCount":0,"maxCount":1,"optional":true}}
                """;
        final StringWriter output = new StringWriter();
        final IGuiGame gui = Mockito.mock(IGuiGame.class);
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            session.applyNextLine();
            final PlayerView human = new PlayerView(0, session.getTracker());
            final CardView mayPlay = new CardView(10, session.getTracker());
            mayPlay.set(TrackableProperty.Zone, ZoneType.Exile);
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 0, human);
            session.getTracker().putObj(TrackableTypes.CardViewType, 10, mayPlay);
            Mockito.when(gui.getChoices(Mockito.eq("May you play this card?"), Mockito.eq(0), Mockito.eq(1), Mockito.anyList()))
                    .thenReturn(List.of(mayPlay));
            session.surfacePrompt();

            final JsonObject selectCard = actionObject(output);
            assertThat(selectCard.get("card").getAsInt()).isEqualTo(10);
        }
    }

    @Test
    public void chooseColorOptionNumberAndOrderPromptsRouteThroughChoiceDialog() throws IOException {
        final String input = """
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"CHOOSE_COLOR","playerId":0,"message":"Choose a color","stringCandidates":["White","Blue"],"minCount":1,"maxCount":1,"optional":false}}
                {"line":"snapshot","version":2,"sequenceNumber":1,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"CHOOSE_OPTION","playerId":0,"message":"Choose a card type","stringCandidates":["Creature","Land"],"minCount":1,"maxCount":1,"optional":false}}
                {"line":"snapshot","version":2,"sequenceNumber":2,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"CHOOSE_NUMBER","playerId":0,"message":"Choose a number","numberCandidates":[2,3,5],"minCount":1,"maxCount":1,"optional":false}}
                {"line":"snapshot","version":2,"sequenceNumber":3,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"ORDER","playerId":0,"message":"Order triggers","stringCandidates":["Draw a card","Gain 2 life"],"minCount":1,"maxCount":1,"optional":false}}
                {"line":"snapshot","version":2,"sequenceNumber":4,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"ORDER","playerId":0,"message":"Order triggers again","stringCandidates":["Draw a card","Gain 2 life"],"minCount":1,"maxCount":1,"optional":false}}
                """;
        final StringWriter output = new StringWriter();
        final IGuiGame gui = Mockito.mock(IGuiGame.class);
        Mockito.when(gui.getChoices(Mockito.eq("Choose a color"), Mockito.eq(1), Mockito.eq(1), Mockito.anyList()))
                .thenReturn(List.of("Blue"));
        Mockito.when(gui.getChoices(Mockito.eq("Choose a card type"), Mockito.eq(1), Mockito.eq(1), Mockito.anyList()))
                .thenReturn(List.of("Land"));
        Mockito.when(gui.getChoices(Mockito.eq("Choose a number"), Mockito.eq(1), Mockito.eq(1), Mockito.anyList()))
                .thenReturn(List.of("5"));
        Mockito.when(gui.getChoices(Mockito.eq("Order triggers"), Mockito.eq(1), Mockito.eq(1), Mockito.anyList()))
                .thenReturn(List.of("Gain 2 life"));
        Mockito.when(gui.getChoices(Mockito.eq("Order triggers again"), Mockito.eq(1), Mockito.eq(1), Mockito.anyList()))
                .thenReturn(List.of());
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final RustGameSession session = new RustGameSession(client, gui, controller);
            final PlayerView human = new PlayerView(0, session.getTracker());

            // CHOOSE_COLOR: 1-based SelectAbility into stringCandidates.
            session.applyNextLine();
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 0, human);
            session.surfacePrompt();
            assertThat(actionObject(output).get("ability").getAsInt()).isEqualTo(2);

            // CHOOSE_OPTION: same wire contract.
            session.applyNextLine();
            session.surfacePrompt();
            assertThat(actionObject(output).get("ability").getAsInt()).isEqualTo(2);

            // CHOOSE_NUMBER: stringified numberCandidates, 1-based index.
            session.applyNextLine();
            session.surfacePrompt();
            Mockito.verify(gui).getChoices(Mockito.eq("Choose a number"), Mockito.eq(1), Mockito.eq(1),
                    Mockito.eq(List.of("2", "3", "5")));
            assertThat(actionObject(output).get("ability").getAsInt()).isEqualTo(3);

            // ORDER: picking a trigger sends the 1-based SelectAbility index.
            session.applyNextLine();
            session.surfacePrompt();
            assertThat(actionObject(output).get("ability").getAsInt()).isEqualTo(2);

            // ORDER with no pick keeps the collected order: Ok, never Cancel.
            session.applyNextLine();
            session.surfacePrompt();
            assertThat(actionLine(output)).isEqualTo("Ok");
        }
    }

    @Test
    public void decodePascalCasePhasesCardTypeAndManaCost() {
        assertThat(RustStateDecoder.parsePhaseType("Untap")).isEqualTo(PhaseType.UNTAP);
        assertThat(RustStateDecoder.parsePhaseType("Upkeep")).isEqualTo(PhaseType.UPKEEP);
        assertThat(RustStateDecoder.parsePhaseType("Draw")).isEqualTo(PhaseType.DRAW);
        assertThat(RustStateDecoder.parsePhaseType("Main1")).isEqualTo(PhaseType.MAIN1);
        assertThat(RustStateDecoder.parsePhaseType("BeginCombat")).isEqualTo(PhaseType.COMBAT_BEGIN);
        assertThat(RustStateDecoder.parsePhaseType("DeclareAttackers")).isEqualTo(PhaseType.COMBAT_DECLARE_ATTACKERS);
        assertThat(RustStateDecoder.parsePhaseType("DeclareBlockers")).isEqualTo(PhaseType.COMBAT_DECLARE_BLOCKERS);
        assertThat(RustStateDecoder.parsePhaseType("CombatDamage")).isEqualTo(PhaseType.COMBAT_DAMAGE);
        assertThat(RustStateDecoder.parsePhaseType("EndCombat")).isEqualTo(PhaseType.COMBAT_END);
        assertThat(RustStateDecoder.parsePhaseType("Main2")).isEqualTo(PhaseType.MAIN2);
        assertThat(RustStateDecoder.parsePhaseType("End")).isEqualTo(PhaseType.END_OF_TURN);
        assertThat(RustStateDecoder.parsePhaseType("MAIN1")).isEqualTo(PhaseType.MAIN1);

        final int csvKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CSV, 10 * 16);
        final JsonObject snapshot = parse(String.format("""
                {
                  "sequenceNumber": 1,
                  "objects": {
                    "%d": {
                      "Turn": 2,
                      "Phase": "DeclareAttackers"
                    },
                    "%d": {
                      "Name": "Grizzly Bears",
                      "OracleName": "",
                      "Type": "Creature Bear",
                      "ManaCost": "1 G"
                    }
                  }
                }
                """, ROOT_KEY, csvKey));

        final DeltaPacket packet = RustStateDecoder.decodeSnapshot(snapshot);
        assertThat(packet.getNewObjects().get(ROOT_KEY).get(TrackableProperty.Phase))
                .isEqualTo(PhaseType.COMBAT_DECLARE_ATTACKERS);
        final Map<TrackableProperty, Object> csvProps = packet.getNewObjects().get(csvKey);
        assertThat(csvProps.get(TrackableProperty.Type)).isNotNull();
        assertThat(((forge.card.CardTypeView) csvProps.get(TrackableProperty.Type)).isCreature()).isTrue();
        assertThat(csvProps.get(TrackableProperty.ManaCost)).isNotNull();
        assertThat(((forge.card.mana.ManaCost) csvProps.get(TrackableProperty.ManaCost)).getCMC()).isEqualTo(2);
        assertThat(RustStateDecoder.parseManaCost("{3}{R}{G}").getCMC()).isEqualTo(5);
        assertThat(RustStateDecoder.parseManaCost("no cost").isNoCost()).isTrue();
    }

    @Test
    public void subsequentSnapshotsUpdateTrackedObjectsInPlaceAndSyncChrome() throws IOException {
        final int p0Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 0);
        final int p1Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 1);
        final int cardKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 10);
        final int csvKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CSV, 10 * 16);
        final String input = String.format("""
                {"line":"hello","version":2}
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"Main1","PlayerTurn":0,"Players":[0,1],"GameOver":false},"%d":{"Name":"You","Life":40,"Command":[10],"Hand":[],"Battlefield":[]},"%d":{"Name":"AI","Life":40,"Command":[],"Hand":[],"Battlefield":[]},"%d":{"Owner":0,"Controller":0,"Zone":"Command"},"%d":{"Name":"Grizzly Bears","OracleName":"","Type":"Creature Bear","ManaCost":"1 G"}}}
                {"line":"snapshot","version":2,"sequenceNumber":1,"gameView":7,"objects":{"%d":{"Turn":2,"Phase":"DeclareAttackers","PlayerTurn":1,"Players":[0,1],"GameOver":false},"%d":{"Name":"You","Life":37,"Command":[],"Hand":[],"Battlefield":[]},"%d":{"Name":"AI","Life":40,"Command":[],"Hand":[],"Battlefield":[10]},"%d":{"Owner":0,"Controller":1,"Zone":"Battlefield","Tapped":true,"Attacking":true},"%d":{"Name":"Grizzly Bears","OracleName":"","Type":"Creature Bear","ManaCost":"1 G"}}}
                """, ROOT_KEY, p0Key, p1Key, cardKey, csvKey, ROOT_KEY, p0Key, p1Key, cardKey, csvKey);

        final StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final ProtocolGuiGame gui = Mockito.spy(new ProtocolGuiGame(noOpRemote()));
            final RustGameSession session = new RustGameSession(client, gui);

            session.startMatch(1L, "d0", "d1", "Alice", "Bob");
            session.applyNextLine();
            session.notifyViewOpened();
            session.syncMatchChrome();

            final GameView gv = session.getGameView();
            final PlayerView human = session.getTracker().getObj(TrackableTypes.PlayerViewType, 0);
            final CardView bear = session.getTracker().getObj(TrackableTypes.CardViewType, 10);
            assertThat(gv.getTurn()).isEqualTo(1);
            assertThat(gv.getPhase()).isEqualTo(PhaseType.MAIN1);
            assertThat(gv.getTitle()).isEqualTo("Alice vs Bob");
            assertThat(gv.getGameType()).isEqualTo(forge.game.GameType.Commander);
            assertThat(human.getCommanders()).containsExactly(bear);
            assertThat(bear.getName()).isEqualTo("Grizzly Bears");
            assertThat(bear.getCurrentState().getOracleName()).isEqualTo("Grizzly Bears");
            Mockito.verify(gui).updateTurn(human);
            Mockito.verify(gui).updatePhase(false);

            // Second snapshot reuses existing CardView/PlayerView/GameView instances without wiping metadata
            session.applyNextLine();
            session.syncMatchChrome();
            assertThat(session.getTracker().getObj(TrackableTypes.CardViewType, 10)).isSameAs(bear);
            assertThat(gv.getTurn()).isEqualTo(2);
            assertThat(gv.getPhase()).isEqualTo(PhaseType.COMBAT_DECLARE_ATTACKERS);
            assertThat(gv.getTitle()).isEqualTo("Alice vs Bob");
            assertThat(human.getLife()).isEqualTo(37);
            assertThat(human.getCommanders()).containsExactly(bear);
            assertThat(bear.isTapped()).isTrue();
            final PlayerView ai = session.getTracker().getObj(TrackableTypes.PlayerViewType, 1);
            Mockito.verify(gui).updateTurn(ai);
            Mockito.verify(gui, Mockito.times(2)).updatePhase(false);
        }
    }

    @Test
    public void setGameViewFiresOnceAndIdenticalResnapshotDispatchesNoIncrementalUpdates() throws IOException {
        final int p0Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 0);
        final int p1Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 1);
        final int cardKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 10);
        final int csvKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CSV, 10 * 16);
        final String body = String.format(
                "\"%d\":{\"Turn\":1,\"Phase\":\"Main1\",\"PlayerTurn\":0,\"Players\":[0,1],\"GameOver\":false},"
                        + "\"%d\":{\"Name\":\"You\",\"Life\":40,\"Command\":[10],\"Hand\":[],\"Battlefield\":[]},"
                        + "\"%d\":{\"Name\":\"AI\",\"Life\":40,\"Command\":[],\"Hand\":[],\"Battlefield\":[]},"
                        + "\"%d\":{\"Owner\":0,\"Controller\":0,\"Zone\":\"Command\"},"
                        + "\"%d\":{\"Name\":\"Grizzly Bears\",\"OracleName\":\"\",\"Type\":\"Creature Bear\",\"ManaCost\":\"1 G\"}",
                ROOT_KEY, p0Key, p1Key, cardKey, csvKey);
        final String input = "{\"line\":\"hello\",\"version\":2}\n"
                + String.format("{\"line\":\"snapshot\",\"version\":2,\"sequenceNumber\":0,\"gameView\":7,\"objects\":{%s}}\n", body)
                + String.format("{\"line\":\"snapshot\",\"version\":2,\"sequenceNumber\":1,\"gameView\":7,\"objects\":{%s}}\n", body);

        final StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final ProtocolGuiGame gui = Mockito.spy(new ProtocolGuiGame(noOpRemote()));
            final RustGameSession session = new RustGameSession(client, gui);

            session.startMatch(1L, "d0", "d1", "Alice", "Bob");
            session.applyNextLine();

            // Before notifyViewOpened(), CMatchUI.openView() has not initialized
            // sortedPlayers / VField / VHand yet — only setGameView may run, never
            // the incremental zone/life/mana/card channels (which would NPE in
            // CMatchUI.getPlayerIndex).
            Mockito.verify(gui).setGameView(session.getGameView());
            Mockito.verify(gui, Mockito.never()).updateZones(any());
            Mockito.verify(gui, Mockito.never()).updateLives(any());
            Mockito.verify(gui, Mockito.never()).updateManaPool(any());
            Mockito.verify(gui, Mockito.never()).updateCards(any());

            session.notifyViewOpened();
            session.syncMatchChrome();

            // Opening the view flushes the deferred initial packet's four incremental
            // channels so the opening hand, zone counts, life totals, and cards render.
            Mockito.verify(gui).updateZones(any());
            Mockito.verify(gui).updateLives(any());
            Mockito.verify(gui).updateManaPool(any());
            Mockito.verify(gui).updateCards(any());

            Mockito.clearInvocations(gui);
            session.applyNextLine();
            session.syncMatchChrome();

            // A re-emitted snapshot carrying identical state must neither re-drive
            // setGameView (which tears down every PlayArea/VHand, flashing the UI on
            // each click) nor dispatch any incremental update.
            Mockito.verify(gui, Mockito.never()).setGameView(any());
            Mockito.verify(gui, Mockito.never()).updateZones(any());
            Mockito.verify(gui, Mockito.never()).updateLives(any());
            Mockito.verify(gui, Mockito.never()).updateManaPool(any());
            Mockito.verify(gui, Mockito.never()).updateCards(any());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void changedSnapshotDispatchesTargetedLifeManaZoneAndCardUpdates() throws IOException {
        final int p0Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 0);
        final int p1Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 1);
        final int cardKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 10);
        final int csvKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CSV, 10 * 16);
        final String body = String.format(
                "\"%d\":{\"Turn\":1,\"Phase\":\"Main1\",\"PlayerTurn\":0,\"Players\":[0,1],\"GameOver\":false},"
                        + "\"%d\":{\"Name\":\"You\",\"Life\":40,\"Command\":[10],\"Hand\":[],\"Battlefield\":[]},"
                        + "\"%d\":{\"Name\":\"AI\",\"Life\":40,\"Command\":[],\"Hand\":[],\"Battlefield\":[]},"
                        + "\"%d\":{\"Owner\":0,\"Controller\":0,\"Zone\":\"Command\"},"
                        + "\"%d\":{\"Name\":\"Grizzly Bears\",\"OracleName\":\"\",\"Type\":\"Creature Bear\",\"ManaCost\":\"1 G\"}",
                ROOT_KEY, p0Key, p1Key, cardKey, csvKey);
        final String changed = String.format(
                "{\"line\":\"snapshot\",\"version\":2,\"sequenceNumber\":1,\"gameView\":7,\"objects\":{"
                        + "\"%d\":{\"Turn\":2,\"Phase\":\"DeclareAttackers\",\"PlayerTurn\":0,\"Players\":[0,1],\"GameOver\":false},"
                        + "\"%d\":{\"Name\":\"You\",\"Life\":37,\"Mana\":{\"0\":2},\"Command\":[],\"Hand\":[],\"Battlefield\":[10]},"
                        + "\"%d\":{\"Name\":\"AI\",\"Life\":40,\"Command\":[],\"Hand\":[],\"Battlefield\":[]},"
                        + "\"%d\":{\"Owner\":0,\"Controller\":0,\"Zone\":\"Battlefield\",\"Tapped\":true,\"Attacking\":false},"
                        + "\"%d\":{\"Name\":\"Grizzly Bears\",\"OracleName\":\"\",\"Type\":\"Creature Bear\",\"ManaCost\":\"1 G\"}}}",
                ROOT_KEY, p0Key, p1Key, cardKey, csvKey);
        final String input = "{\"line\":\"hello\",\"version\":2}\n"
                + String.format("{\"line\":\"snapshot\",\"version\":2,\"sequenceNumber\":0,\"gameView\":7,\"objects\":{%s}}\n", body)
                + changed + "\n";

        final StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final ProtocolGuiGame gui = Mockito.spy(new ProtocolGuiGame(noOpRemote()));
            final RustGameSession session = new RustGameSession(client, gui);

            session.startMatch(1L, "d0", "d1", "Alice", "Bob");
            session.applyNextLine();
            session.notifyViewOpened();
            session.syncMatchChrome();
            final PlayerView human = session.getTracker().getObj(TrackableTypes.PlayerViewType, 0);
            final CardView bear = session.getTracker().getObj(TrackableTypes.CardViewType, 10);
            Mockito.clearInvocations(gui);

            session.applyNextLine();
            session.syncMatchChrome();

            // Life 40 -> 37 on p0 only: the details panel refreshes for that player alone.
            final ArgumentCaptor<Iterable<PlayerView>> livesCaptor = ArgumentCaptor.forClass(Iterable.class);
            Mockito.verify(gui).updateLives(livesCaptor.capture());
            final List<PlayerView> lives = new ArrayList<>();
            for (final PlayerView pv : livesCaptor.getValue()) {
                lives.add(pv);
            }
            assertThat(lives).containsExactly(human);

            // Mana appears on p0: only that player's mana pool repaints.
            final ArgumentCaptor<Iterable<PlayerView>> manaCaptor = ArgumentCaptor.forClass(Iterable.class);
            Mockito.verify(gui).updateManaPool(manaCaptor.capture());
            final List<PlayerView> mana = new ArrayList<>();
            for (final PlayerView pv : manaCaptor.getValue()) {
                mana.add(pv);
            }
            assertThat(mana).containsExactly(human);

            // Command [10] -> [] and Battlefield [] -> [10] drive exactly those two
            // zone panels for p0; p1 and the untouched Hand zone are not dispatched.
            final ArgumentCaptor<Iterable<PlayerZoneUpdate>> zoneCaptor = ArgumentCaptor.forClass(Iterable.class);
            Mockito.verify(gui).updateZones(zoneCaptor.capture());
            final List<String> zoneKeys = new ArrayList<>();
            for (final PlayerZoneUpdate update : zoneCaptor.getValue()) {
                for (final ZoneType zone : update.getZones()) {
                    zoneKeys.add(update.getPlayer().getId() + ":" + zone.name());
                }
            }
            assertThat(zoneKeys).containsExactlyInAnyOrder("0:Command", "0:Battlefield");

            // The card moved Command -> Battlefield (Tapped true): one card repaint.
            final ArgumentCaptor<Iterable<CardView>> cardCaptor = ArgumentCaptor.forClass(Iterable.class);
            Mockito.verify(gui).updateCards(cardCaptor.capture());
            final List<CardView> cards = new ArrayList<>();
            for (final CardView cv : cardCaptor.getValue()) {
                cards.add(cv);
            }
            assertThat(cards).containsExactly(bear);

            Mockito.verify(gui, Mockito.never()).setGameView(any());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void deltaLineDispatchesOnlyChangedObjectsAndZones() throws IOException {
        final int p0Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 0);
        final int p1Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 1);
        final int cardKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 10);
        final int csvKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CSV, 10 * 16);
        final String body = String.format(
                "\"%d\":{\"Turn\":1,\"Phase\":\"Main1\",\"PlayerTurn\":0,\"Players\":[0,1],\"GameOver\":false},"
                        + "\"%d\":{\"Name\":\"You\",\"Life\":40,\"Command\":[10],\"Hand\":[],\"Battlefield\":[]},"
                        + "\"%d\":{\"Name\":\"AI\",\"Life\":40,\"Command\":[],\"Hand\":[],\"Battlefield\":[]},"
                        + "\"%d\":{\"Owner\":0,\"Controller\":0,\"Zone\":\"Command\"},"
                        + "\"%d\":{\"Name\":\"Grizzly Bears\",\"OracleName\":\"\",\"Type\":\"Creature Bear\",\"ManaCost\":\"1 G\"}",
                ROOT_KEY, p0Key, p1Key, cardKey, csvKey);
        final String delta = String.format(
                "{\"line\":\"delta\",\"version\":2,\"sequenceNumber\":1,\"objectDeltas\":{"
                        + "\"%d\":{\"Name\":\"You\",\"Life\":40,\"Command\":[],\"Hand\":[],\"Battlefield\":[10]},"
                        + "\"%d\":{\"Owner\":0,\"Controller\":0,\"Zone\":\"Battlefield\",\"Tapped\":true}"
                        + "},\"newObjects\":{}}",
                p0Key, cardKey);
        final String input = "{\"line\":\"hello\",\"version\":2}\n"
                + String.format("{\"line\":\"snapshot\",\"version\":2,\"sequenceNumber\":0,\"gameView\":7,\"objects\":{%s}}\n", body)
                + delta + "\n";

        final StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final ProtocolGuiGame gui = Mockito.spy(new ProtocolGuiGame(noOpRemote()));
            final RustGameSession session = new RustGameSession(client, gui);

            session.startMatch(1L, "d0", "d1", "Alice", "Bob");
            session.applyNextLine();
            session.notifyViewOpened();
            session.syncMatchChrome();
            final CardView bear = session.getTracker().getObj(TrackableTypes.CardViewType, 10);
            Mockito.clearInvocations(gui);

            session.applyNextLine();
            session.syncMatchChrome();

            // Only p0's Command/Battlefield collections changed: two zone panels,
            // no lives or mana updates (Life 40 and no Mana on either line), and no
            // chrome re-drive (the delta carries no root GameView change).
            final ArgumentCaptor<Iterable<PlayerZoneUpdate>> zoneCaptor = ArgumentCaptor.forClass(Iterable.class);
            Mockito.verify(gui).updateZones(zoneCaptor.capture());
            final List<String> zoneKeys = new ArrayList<>();
            for (final PlayerZoneUpdate update : zoneCaptor.getValue()) {
                for (final ZoneType zone : update.getZones()) {
                    zoneKeys.add(update.getPlayer().getId() + ":" + zone.name());
                }
            }
            assertThat(zoneKeys).containsExactlyInAnyOrder("0:Command", "0:Battlefield");

            final ArgumentCaptor<Iterable<CardView>> cardCaptor = ArgumentCaptor.forClass(Iterable.class);
            Mockito.verify(gui).updateCards(cardCaptor.capture());
            final List<CardView> cards = new ArrayList<>();
            for (final CardView cv : cardCaptor.getValue()) {
                cards.add(cv);
            }
            assertThat(cards).containsExactly(bear);

            Mockito.verify(gui, Mockito.never()).updateLives(any());
            Mockito.verify(gui, Mockito.never()).updateManaPool(any());
            Mockito.verify(gui, Mockito.never()).updateTurn(any());
            Mockito.verify(gui, Mockito.never()).updatePhase(anyBoolean());
            Mockito.verify(gui, Mockito.never()).setGameView(any());
        }
    }

    @Test
    public void paperPrintingsPreferredOverArenaAnthologyArt() {
        initCardDb();
        // Both cards are reprinted in Arena Anthology 3 (Type=Online); the bridge
        // must derive art/rules metadata from a paper printing instead (SU5).
        for (final String cardName : List.of("Broadside Bombardiers", "Flickerwisp")) {
            final PaperCard printing = RustGameSession.selectPaperFirstPrinting(cardName);
            assertThat(printing).as("paper printing for %s", cardName).isNotNull();
            assertThat(printing.getEdition()).as("AA3 printing for %s", cardName).isNotEqualTo("AA3");
            final CardEdition edition = StaticData.instance().getCardEdition(printing.getEdition());
            assertThat(edition).as("edition %s for %s", printing.getEdition(), cardName).isNotNull();
            assertThat(edition.getType()).as("edition type for %s", cardName)
                    .isNotEqualTo(CardEdition.Type.ONLINE);
        }
    }

    @Test
    public void arenaOnlyCardFallsBackToOnlinePrinting() {
        initCardDb();
        // Housemeld exists only in Alchemy: Duskmourn (Type=Online) — the online
        // printing is the only legitimate fallback when no paper printing exists.
        final PaperCard housemeld = RustGameSession.selectPaperFirstPrinting("Housemeld");
        assertThat(housemeld).isNotNull();
        final CardEdition edition = StaticData.instance().getCardEdition(housemeld.getEdition());
        assertThat(edition).isNotNull();
        assertThat(edition.getType()).isEqualTo(CardEdition.Type.ONLINE);
    }

    @Test
    public void tokenCardKeepsOwnIdentityAndIsNotEnrichedFromPaperDb() throws IOException {
        initCardDb();
        final int p0Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 0);
        final int p1Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 1);
        final int tokenKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 12);
        final int tokenCsvKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CSV, 12 * 16);
        final int controlKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 11);
        final int controlCsvKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CSV, 11 * 16);
        final String input = String.format("""
                {"line":"hello","version":2}
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"Main1","PlayerTurn":0,"Players":[0,1],"GameOver":false},"%d":{"Name":"You","Life":40,"Command":[],"Hand":[],"Battlefield":[]},"%d":{"Name":"AI","Life":40,"Command":[],"Hand":[],"Battlefield":[]},"%d":{"Owner":0,"Controller":0,"Zone":"Battlefield","Token":true},"%d":{"Name":"Grizzly Bears","OracleName":"","ImageKey":"card"},"%d":{"Owner":0,"Controller":0,"Zone":"Battlefield"},"%d":{"Name":"Grizzly Bears","OracleName":"","ImageKey":"card"}}}
                """, ROOT_KEY, p0Key, p1Key, tokenKey, tokenCsvKey, controlKey, controlCsvKey);

        final StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final ProtocolGuiGame gui = new ProtocolGuiGame(noOpRemote());
            final RustGameSession session = new RustGameSession(client, gui);

            session.startMatch(1L, "d0", "d1", "Alice", "Bob");
            session.applyNextLine();

            final CardView token = session.getTracker().getObj(TrackableTypes.CardViewType, 12);
            final CardView control = session.getTracker().getObj(TrackableTypes.CardViewType, 11);
            assertThat(token).isNotNull();
            assertThat(control).isNotNull();
            assertThat(token.isToken()).isTrue();

            // Name mirroring onto the CardView and OracleName filling still run
            // for tokens — only the paper-DB lookup is skipped (CR 110.5).
            assertThat(token.getName()).isEqualTo("Grizzly Bears");
            assertThat(token.getCurrentState().getOracleName()).isEqualTo("Grizzly Bears");

            // The token keeps its own minimal identity: no Arena/paper art key,
            // no backfilled Type/ManaCost from the same-named real card.
            assertThat(token.getCurrentState().getTrackableImageKey()).isEqualTo("card");
            assertThat(token.getCurrentState().getType()).isSameAs(CardType.EMPTY);
            assertThat(token.getCurrentState().getManaCost().getCMC()).isZero();
            assertThat(token.getCurrentState().getOracleText()).isEmpty();

            // Control: the same name on a non-token gets the real art + rules metadata.
            assertThat(control.isToken()).isFalse();
            assertThat(control.getCurrentState().getTrackableImageKey()).isNotEqualTo("card");
            assertThat(control.getCurrentState().getType().isCreature()).isTrue();
            assertThat(control.getCurrentState().getManaCost().getCMC()).isEqualTo(2);
        }
    }

    @Test
    public void controllerClearsPromptBeforeWritingActionToWire() throws IOException {
        final StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(""), output)) {
            final RustGameController controller = new RustGameController(client);
            final int[] observedLengthDuringHook = {-1};
            controller.setOnActionSent(() -> observedLengthDuringHook[0] = output.getBuffer().length());

            controller.selectButtonOk();

            assertThat(observedLengthDuringHook[0]).isEqualTo(0);
            assertThat(actionLine(output)).isEqualTo("Ok");
        }
    }

    @Test
    public void yieldAndReorderControlActionsDoNotClearPromptUi() throws IOException {
        final StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(""), output)) {
            final RustGameController controller = new RustGameController(client);
            final int[] hookCalls = {0};
            controller.setOnActionSent(() -> hookCalls[0]++);
            final Tracker tracker = new Tracker();
            final PlayerView human = new PlayerView(0, tracker);
            final CardView card = new CardView(10, tracker);

            controller.seedYieldStateOnHost(Map.of(human, java.util.EnumSet.of(PhaseType.UPKEEP, PhaseType.DRAW)));
            final JsonObject seed = actionObject(output).getAsJsonObject("update").getAsJsonObject("SeedFromClient");
            assertThat(seed.getAsJsonObject("snapshot").getAsJsonObject("skipPhases").getAsJsonArray("0")).hasSize(2);

            controller.sendYieldUpdate(new forge.gamemodes.match.YieldUpdate.SkipPhase(human, PhaseType.MAIN2, false));
            final JsonObject skip = actionObject(output).getAsJsonObject("update").getAsJsonObject("SkipPhase");
            assertThat(skip.get("phase").getAsString()).isEqualTo("MAIN2");
            assertThat(skip.get("skip").getAsBoolean()).isFalse();

            controller.reorderHand(card, 1);
            assertThat(actionObject(output).get("card").getAsInt()).isEqualTo(10);

            assertThat(hookCalls[0]).isEqualTo(0);
        }
    }

    @Test
    public void payManaPromptMakesSourcesClickableAndKeepsPaymentPromptAcrossTaps() throws IOException {
        final String input = """
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40},"134217729":{"Name":"AI","Life":40}},"prompt":{"kind":"PAY_MANA","playerId":0,"message":"Pay {2}{G} for Grizzly Bears","cardCandidates":[10,11],"minCount":0,"maxCount":1,"optional":false}}
                {"line":"snapshot","version":2,"sequenceNumber":1,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false}},"prompt":{"kind":"SELECT_CARD","playerId":0,"message":"Choose a card","cardCandidates":[12],"minCount":1,"maxCount":1,"optional":false}}
                """;
        final StringWriter output = new StringWriter();
        final IGuiGame gui = Mockito.mock(IGuiGame.class);
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final int[] hookCalls = {0};
            controller.setOnActionSent(() -> hookCalls[0]++);
            final RustGameSession session = new RustGameSession(client, gui, controller);

            // The untapped mana sources ride cardCandidates: the remaining-cost
            // message shows, nothing is highlighted (native InputPayMana marks
            // only auto-payable sources), and Auto (auto-pay the remainder) /
            // Cancel (abort + revert taps) are both enabled.
            session.applyNextLine();
            final PlayerView human = new PlayerView(0, session.getTracker());
            final CardView forest = new CardView(10, session.getTracker());
            final CardView mountain = new CardView(11, session.getTracker());
            final CardView bear = new CardView(12, session.getTracker());
            bear.set(TrackableProperty.Zone, ZoneType.Battlefield);
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 0, human);
            session.getTracker().putObj(TrackableTypes.CardViewType, 10, forest);
            session.getTracker().putObj(TrackableTypes.CardViewType, 11, mountain);
            session.getTracker().putObj(TrackableTypes.CardViewType, 12, bear);
            session.surfacePrompt();
            Mockito.verify(gui).showPromptMessage(human, "Pay {2}{G} for Grizzly Bears");
            final ArgumentCaptor<Selection> selectionCaptor = ArgumentCaptor.forClass(Selection.class);
            Mockito.verify(gui, Mockito.atLeastOnce()).setSelection(selectionCaptor.capture());
            assertThat(selectionCaptor.getValue()).isEqualTo(Selection.NONE);
            Mockito.verify(gui).updateButtons(human, "Auto", "Cancel", true, true, true);

            // Only the offered sources are clickable. Tapping one sends
            // SelectCard WITHOUT firing the prompt-clearing hook: the server
            // re-emits the PAY_MANA prompt via a snapshot after every tap, so
            // wiping the prompt UI in between would flicker it away.
            assertThat(controller.selectCard(bear, null, null)).isFalse();
            assertThat(output.toString()).isEmpty();
            assertThat(controller.selectCard(forest, null, null)).isTrue();
            assertThat(actionObject(output).get("card").getAsInt()).isEqualTo(10);
            assertThat(controller.selectCard(mountain, null, null)).isTrue();
            assertThat(actionObject(output).get("card").getAsInt()).isEqualTo(11);
            assertThat(hookCalls[0]).isZero();

            // Floating mana pool icons route through useMana; during PAY_MANA
            // that also skips the hook (the server re-emits the prompt).
            controller.useMana((byte) 3);
            assertThat(actionObject(output).get("color").getAsInt()).isEqualTo(3);
            assertThat(hookCalls[0]).isZero();

            // Ok/Cancel consume the payment prompt: they fire the hook (the
            // launcher's clearPromptUi) — Ok auto-taps the deficit and casts,
            // Cancel aborts and reverts the payment taps server-side.
            controller.selectButtonOk();
            assertThat(actionLine(output)).isEqualTo("Ok");
            assertThat(hookCalls[0]).isEqualTo(1);
            controller.selectButtonCancel();
            assertThat(actionLine(output)).isEqualTo("Cancel");
            assertThat(hookCalls[0]).isEqualTo(2);

            // Any other prompt disarms PayMana mode: under the next prompt the
            // card click and pool click fire the hook again like any
            // prompt-consuming action.
            session.applyNextLine();
            session.surfacePrompt();
            assertThat(controller.selectCard(bear, null, null)).isTrue();
            assertThat(actionObject(output).get("card").getAsInt()).isEqualTo(12);
            assertThat(hookCalls[0]).isEqualTo(3);
            controller.useMana((byte) 1);
            assertThat(actionObject(output).get("color").getAsInt()).isEqualTo(1);
            assertThat(hookCalls[0]).isEqualTo(4);
        }
    }

    @Test
    public void tornDownPaymentPromptDisarmsPayManaModeSoStrayManaClicksClearUiAgain() throws IOException {
        final String input = """
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"805306375":{"Turn":1,"Phase":"MAIN1","GameOver":false},"134217728":{"Name":"You","Life":40}},"prompt":{"kind":"PAY_MANA","playerId":0,"message":"Pay {G} for Llanowar Elves","cardCandidates":[10],"minCount":0,"maxCount":1,"optional":false}}
                """;
        final StringWriter output = new StringWriter();
        final IGuiGame gui = Mockito.mock(IGuiGame.class);
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final RustGameController controller = new RustGameController(client);
            final RustGameSession session = new RustGameSession(client, gui, controller);
            // Production wiring (RustGameLauncher): every prompt-consuming
            // action tears the prompt UI down.
            controller.setOnActionSent(session::clearPromptUi);

            session.applyNextLine();
            final PlayerView human = new PlayerView(0, session.getTracker());
            final CardView forest = new CardView(10, session.getTracker());
            session.getTracker().putObj(TrackableTypes.PlayerViewType, 0, human);
            session.getTracker().putObj(TrackableTypes.CardViewType, 10, forest);
            session.surfacePrompt();

            // A source tap keeps the prompt up (no hook), then Cancel consumes
            // the payment prompt: clearPromptUi tears the UI down and disarms
            // PayMana mode.
            assertThat(controller.selectCard(forest, null, null)).isTrue();
            assertThat(actionObject(output).get("card").getAsInt()).isEqualTo(10);
            controller.selectButtonCancel();
            assertThat(actionLine(output)).isEqualTo("Cancel");
            Mockito.verify(gui).updateButtons(human, false, false, false);

            // With PayMana mode disarmed, a stray floating-mana click after
            // the teardown goes through the prompt-clearing path again.
            controller.useMana((byte) 1);
            assertThat(actionObject(output).get("color").getAsInt()).isEqualTo(1);
            Mockito.verify(gui, Mockito.times(2)).updateButtons(human, false, false, false);
        }
    }

    @Test
    public void syncMatchChromeUpdatesStackAndSurfacePromptGuardsCancelButton() throws IOException {
        final int p0Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 0);
        final int p1Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 1);
        final int cardKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 10);
        final int csvKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CSV, 10 * 16);
        final int stackItemKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_STACK_ITEM_VIEW, 100);
        final String input = String.format("""
                {"line":"hello","version":2}
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"MAIN1","PlayerTurn":1,"Players":[0,1],"Stack":[100],"GameOver":false},"%d":{"Name":"You","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Name":"AI","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Owner":1,"Controller":1,"Zone":"Stack"},"%d":{"Name":"Grizzly Bears","OracleName":"Grizzly Bears","Type":"Creature Bear","ManaCost":"1 G"},"%d":{"SourceCard":10,"ActivatingPlayer":1,"Description":"Grizzly Bears","Key":"Grizzly Bears","Ability":false}},"prompt":{"kind":"CONFIRM","playerId":0,"message":"Grizzly Bears is on the stack — press Ok to pass priority","optional":true}}
                {"line":"snapshot","version":2,"sequenceNumber":1,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"MAIN1","PlayerTurn":0,"Players":[0,1],"Stack":[],"GameOver":false},"%d":{"Name":"You","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Name":"AI","Life":40,"Hand":[],"Battlefield":[10]},"%d":{"Owner":1,"Controller":1,"Zone":"Battlefield"},"%d":{"Name":"Grizzly Bears","OracleName":"Grizzly Bears","Type":"Creature Bear","ManaCost":"1 G"}},"prompt":{"kind":"SELECT_CARD","playerId":0,"message":"Choose target","cardCandidates":[10],"minCount":1,"maxCount":1,"optional":false}}
                """, ROOT_KEY, p0Key, p1Key, cardKey, csvKey, stackItemKey, ROOT_KEY, p0Key, p1Key, cardKey, csvKey);

        final StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final ProtocolGuiGame gui = Mockito.spy(new ProtocolGuiGame(noOpRemote()));
            final RustGameSession session = new RustGameSession(client, gui);

            session.startMatch(1L, "d0", "d1", "Alice", "Bob");
            session.applyNextLine();
            session.notifyViewOpened();
            session.syncMatchChrome();
            session.surfacePrompt();

            final PlayerView human = session.getTracker().getObj(TrackableTypes.PlayerViewType, 0);
            assertThat(session.getGameView().getStack()).hasSize(1);
            Mockito.verify(gui, Mockito.times(1)).updateStack();
            // Pass-priority CONFIRM (no candidate pool) now renders the End Turn button.
            Mockito.verify(gui).updateButtons(human, "OK", "End Turn", true, true, true);

            // Second snapshot clears the stack and prompts for a required target (Cancel enabled, OK disabled)
            session.applyNextLine();
            session.syncMatchChrome();
            session.surfacePrompt();

            assertThat(session.getGameView().getStack()).isEmpty();
            Mockito.verify(gui, Mockito.times(2)).updateStack();
            Mockito.verify(gui).updateButtons(human, false, true, false);
        }
    }

    @Test
    public void combatViewPropertyDecodesIntoCombatDataBands() {
        final JsonObject snapshot = parse(String.format("""
                {"sequenceNumber":1,"objects":{"%d":{"Turn":1,"Phase":"DeclareAttackers","CombatView":{"bandAttackerIds":[[10],[11]],"bandDefenderRefs":[[1,1],[1,1]],"bandBlockerIds":[[12],null],"bandPlannedBlockerIds":[[13],null]}}}}
                """, ROOT_KEY));
        final DeltaPacket packet = RustStateDecoder.decodeSnapshot(snapshot);
        final DeltaPacket.CombatData data =
                (DeltaPacket.CombatData) packet.getNewObjects().get(ROOT_KEY).get(TrackableProperty.CombatView);
        assertThat(data.bandAttackerIds).containsExactly(List.of(10), List.of(11));
        assertThat(data.bandDefenderRefs).hasSize(2);
        assertThat(data.bandDefenderRefs.get(0)).containsExactly(1, 1);
        assertThat(data.bandDefenderRefs.get(1)).containsExactly(1, 1);
        assertThat(data.bandBlockerIds).containsExactly(List.of(12), null);
        assertThat(data.bandPlannedBlockerIds).containsExactly(List.of(13), null);

        // Outside combat the engine emits empty lists: decode to an empty CombatData.
        final JsonObject empty = parse(String.format("""
                {"sequenceNumber":2,"objects":{"%d":{"Turn":1,"CombatView":{"bandAttackerIds":[],"bandDefenderRefs":[],"bandBlockerIds":[],"bandPlannedBlockerIds":[]}}}}
                """, ROOT_KEY));
        final DeltaPacket.CombatData emptyData = (DeltaPacket.CombatData)
                RustStateDecoder.decodeSnapshot(empty).getNewObjects().get(ROOT_KEY).get(TrackableProperty.CombatView);
        assertThat(emptyData.bandAttackerIds).isEmpty();
        assertThat(emptyData.bandDefenderRefs).isEmpty();
        assertThat(emptyData.bandBlockerIds).isEmpty();
        assertThat(emptyData.bandPlannedBlockerIds).isEmpty();
    }

    @Test
    public void syncMatchChromeShowsCombatOnlyWhenBandsChange() throws IOException {
        final int p0Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 0);
        final int p1Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 1);
        final int cardKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 10);
        final int blockerKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 12);
        final String input = String.format("""
                {"line":"hello","version":2}
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"DeclareAttackers","PlayerTurn":1,"Players":[0,1],"GameOver":false,"CombatView":{"bandAttackerIds":[[10]],"bandDefenderRefs":[[1,1]],"bandBlockerIds":[null],"bandPlannedBlockerIds":[null]}},"%d":{"Name":"You","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Name":"AI","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Owner":1,"Controller":1,"Zone":"Battlefield","Attacking":true}}}
                {"line":"snapshot","version":2,"sequenceNumber":1,"gameView":7,"objects":{"%d":{"Turn":2,"Phase":"DeclareBlockers","PlayerTurn":1,"Players":[0,1],"GameOver":false,"CombatView":{"bandAttackerIds":[[10]],"bandDefenderRefs":[[1,1]],"bandBlockerIds":[null],"bandPlannedBlockerIds":[null]}},"%d":{"Name":"You","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Name":"AI","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Owner":1,"Controller":1,"Zone":"Battlefield","Attacking":true}}}
                {"line":"snapshot","version":2,"sequenceNumber":2,"gameView":7,"objects":{"%d":{"Turn":2,"Phase":"DeclareBlockers","PlayerTurn":1,"Players":[0,1],"GameOver":false,"CombatView":{"bandAttackerIds":[[10]],"bandDefenderRefs":[[1,1]],"bandBlockerIds":[[12]],"bandPlannedBlockerIds":[[12]]}},"%d":{"Name":"You","Life":40,"Hand":[],"Battlefield":[12]},"%d":{"Name":"AI","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Owner":1,"Controller":1,"Zone":"Battlefield","Attacking":true},"%d":{"Owner":0,"Controller":0,"Zone":"Battlefield"}}}
                """, ROOT_KEY, p0Key, p1Key, cardKey, ROOT_KEY, p0Key, p1Key, cardKey, ROOT_KEY, p0Key, p1Key, cardKey, blockerKey);

        final StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final ProtocolGuiGame gui = Mockito.spy(new ProtocolGuiGame(noOpRemote()));
            final RustGameSession session = new RustGameSession(client, gui);

            session.startMatch(1L, "d0", "d1", "Alice", "Bob");
            session.applyNextLine();
            session.notifyViewOpened();
            session.syncMatchChrome();

            final GameView gv = session.getGameView();
            final CardView bear = session.getTracker().getObj(TrackableTypes.CardViewType, 10);
            final PlayerView ai = session.getTracker().getObj(TrackableTypes.PlayerViewType, 1);
            assertThat(gv.getCombat().getNumAttackers()).isEqualTo(1);
            assertThat(gv.getCombat().getDefender(bear)).isSameAs(ai);
            Mockito.verify(gui).showCombat();

            // An identical CombatView re-decoded on a later snapshot must not repaint.
            session.applyNextLine();
            session.syncMatchChrome();
            Mockito.verify(gui, Mockito.times(1)).showCombat();

            // A blocker joining the band changes the signature: repaint and expose the blocker.
            session.applyNextLine();
            session.syncMatchChrome();
            final CardView blocker = session.getTracker().getObj(TrackableTypes.CardViewType, 12);
            assertThat(gv.getCombat().isBlocking(blocker)).isTrue();
            Mockito.verify(gui, Mockito.times(2)).showCombat();
        }
    }

    @Test
    public void counterEntityRefAndKeywordPropertiesDecode() {
        final JsonObject snapshot = parse(String.format("""
                {"sequenceNumber":1,"objects":{"%d":{"Name":"Granted","Counters":{"P1P1":2,"M1M1":1,"LOYALTY":3},"EntityAttachedTo":[0,5],"Keywords":["Flying","Vigilance"]}}}
                """, ROOT_KEY));
        final Map<TrackableProperty, Object> props =
                RustStateDecoder.decodeSnapshot(snapshot).getNewObjects().get(ROOT_KEY);
        final Multiset<CounterType> counters = (Multiset<CounterType>) props.get(TrackableProperty.Counters);
        assertThat(counters.count(CounterEnumType.P1P1)).isEqualTo(2);
        assertThat(counters.count(CounterEnumType.M1M1)).isEqualTo(1);
        assertThat(counters.count(CounterEnumType.LOYALTY)).isEqualTo(3);
        assertThat((int[]) props.get(TrackableProperty.EntityAttachedTo)).containsExactly(0, 5);
        final KeywordCollectionView keywords = (KeywordCollectionView) props.get(TrackableProperty.Keywords);
        assertThat(keywords.size()).isEqualTo(2);
        assertThat(keywords.contains(Keyword.FLYING)).isTrue();
        assertThat(keywords.contains(Keyword.VIGILANCE)).isTrue();
    }

    @Test
    public void countersAndAttachmentsPopulateTrackedViews() throws IOException {
        final int p0Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 0);
        final int p1Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 1);
        final int hostKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 10);
        final int attachedKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 11);
        final String input = String.format("""
                {"line":"hello","version":2}
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"Main1","PlayerTurn":0,"Players":[0,1],"GameOver":false},"%d":{"Name":"You","Life":40,"Hand":[],"Battlefield":[10],"Counters":{"POISON":2}},"%d":{"Name":"AI","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Name":"Host","Owner":0,"Controller":0,"Zone":"Battlefield","Keywords":["Flying"]},"%d":{"Name":"Granted","Owner":0,"Controller":0,"Zone":"Battlefield","EntityAttachedTo":[0,10],"Counters":{"P1P1":1}}}}
                """, ROOT_KEY, p0Key, p1Key, hostKey, attachedKey);

        final StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final ProtocolGuiGame gui = Mockito.spy(new ProtocolGuiGame(noOpRemote()));
            final RustGameSession session = new RustGameSession(client, gui);

            session.startMatch(1L, "d0", "d1", "Alice", "Bob");
            session.applyNextLine();
            session.notifyViewOpened();

            final PlayerView human = session.getTracker().getObj(TrackableTypes.PlayerViewType, 0);
            final CardView host = session.getTracker().getObj(TrackableTypes.CardViewType, 10);
            final CardView attached = session.getTracker().getObj(TrackableTypes.CardViewType, 11);
            assertThat(human.getCounters(CounterType.getType("POISON"))).isEqualTo(2);
            assertThat(attached.getEntityAttachedTo()).isSameAs(host);
            assertThat(attached.getCounters(CounterType.getType("P1P1"))).isEqualTo(1);
            final KeywordCollectionView hostKeywords =
                    (KeywordCollectionView) host.getProps().get(TrackableProperty.Keywords);
            assertThat(hostKeywords.contains(Keyword.FLYING)).isTrue();
        }
    }

    @Test
    public void emptyCollectionAndDetachedEntityPayloadsDecode() {
        final JsonObject snapshot = parse(String.format("""
                {"sequenceNumber":1,"objects":{"%d":{"Name":"Granted","Counters":{},"EntityAttachedTo":[],"Keywords":[]}}}
                """, ROOT_KEY));
        final Map<TrackableProperty, Object> props =
                RustStateDecoder.decodeSnapshot(snapshot).getNewObjects().get(ROOT_KEY);
        final Multiset<CounterType> counters = (Multiset<CounterType>) props.get(TrackableProperty.Counters);
        assertThat(counters).isEmpty();
        // An empty EntityAttachedTo array is the server's explicit detach signal
        // (view_props.rs emits [] instead of null): it must decode to the -1 id
        // sentinel so resolveFromNetwork clears the stale host link instead of
        // the property being skipped and the attachment surviving.
        assertThat((int[]) props.get(TrackableProperty.EntityAttachedTo)).containsExactly(0, -1);
        final KeywordCollectionView keywords = (KeywordCollectionView) props.get(TrackableProperty.Keywords);
        assertThat(keywords).isSameAs(KeywordCollectionView.EMPTY);
    }

    @Test
    public void detachedCountersKeywordsAndEntityAttachmentClearOnLaterSnapshot() throws IOException {
        final int p0Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 0);
        final int p1Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 1);
        final int hostKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 10);
        final int attachedKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 11);
        final String input = String.format("""
                {"line":"hello","version":2}
                {"line":"snapshot","version":2,"sequenceNumber":1,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"Main1","PlayerTurn":0,"Players":[0,1],"GameOver":false},"%d":{"Name":"You","Life":40,"Hand":[],"Battlefield":[10]},"%d":{"Name":"AI","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Name":"Host","Owner":0,"Controller":0,"Zone":"Battlefield","Keywords":["Flying"]},"%d":{"Name":"Granted","Owner":0,"Controller":0,"Zone":"Battlefield","EntityAttachedTo":[0,10],"Counters":{"P1P1":1},"Keywords":["Vigilance"]}}}
                {"line":"snapshot","version":2,"sequenceNumber":2,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"Main1","PlayerTurn":0,"Players":[0,1],"GameOver":false},"%d":{"Name":"You","Life":40,"Hand":[],"Battlefield":[10]},"%d":{"Name":"AI","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Name":"Host","Owner":0,"Controller":0,"Zone":"Battlefield","Keywords":[]},"%d":{"Name":"Granted","Owner":0,"Controller":0,"Zone":"Battlefield","EntityAttachedTo":[],"Counters":{},"Keywords":[]}}}
                """, ROOT_KEY, p0Key, p1Key, hostKey, attachedKey, ROOT_KEY, p0Key, p1Key, hostKey, attachedKey);

        final StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final ProtocolGuiGame gui = new ProtocolGuiGame(noOpRemote());
            final RustGameSession session = new RustGameSession(client, gui);

            session.startMatch(1L, "d0", "d1", "Alice", "Bob");
            session.applyNextLine();
            session.notifyViewOpened();

            final Tracker tracker = session.getTracker();
            final CardView host = tracker.getObj(TrackableTypes.CardViewType, 10);
            final CardView granted = tracker.getObj(TrackableTypes.CardViewType, 11);
            assertThat(granted.getEntityAttachedTo()).isSameAs(host);
            assertThat(granted.getCounters(CounterType.getType("P1P1"))).isEqualTo(1);
            final KeywordCollectionView grantedKeywords =
                    (KeywordCollectionView) granted.getProps().get(TrackableProperty.Keywords);
            assertThat(grantedKeywords.contains(Keyword.VIGILANCE)).isTrue();

            // Second snapshot: the aura detaches, its counters are removed and
            // its granted keywords are stripped. The empty-array payloads must
            // clear the stale trackable props instead of being skipped.
            session.applyNextLine();
            assertThat(granted.getEntityAttachedTo()).isNull();
            assertThat(granted.getAttachedTo()).isNull();
            assertThat(granted.getCounters(CounterType.getType("P1P1"))).isEqualTo(0);
            // Empty keyword collections equal the property default, so the
            // tracker drops the prop and reads fall back to KeywordCollectionView.EMPTY.
            assertThat(granted.getProps()).doesNotContainKey(TrackableProperty.Keywords);
            assertThat(host.getProps()).doesNotContainKey(TrackableProperty.Keywords);
        }
    }

    @Test
    public void minimalStackItemsDefaultTargetCollectionsToEmpty() throws IOException {
        final int p0Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 0);
        final int p1Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 1);
        final int cardKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 10);
        final int spellKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_STACK_ITEM_VIEW, 100);
        final int abilityKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_STACK_ITEM_VIEW, 101);
        // Wire objects omit every target/optional field, exactly like a minimal
        // forge-rs snapshot: TargetingOverlay must not NPE iterating them.
        final String input = String.format("""
                {"line":"hello","version":2}
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"Main1","PlayerTurn":0,"Players":[0,1],"Stack":[100,101],"GameOver":false},"%d":{"Name":"You","Life":40},"%d":{"Name":"AI","Life":40},"%d":{"Name":"Grizzly Bears","Owner":1,"Controller":1,"Zone":"Stack"},"%d":{"SourceCard":10,"ActivatingPlayer":0,"Description":"Grizzly Bears","Key":"Grizzly Bears","Ability":false},"%d":{"SourceCard":10,"ActivatingPlayer":1,"Description":"Storm","Key":"Storm","Ability":true}}}
                """, ROOT_KEY, p0Key, p1Key, cardKey, spellKey, abilityKey);

        final StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final ProtocolGuiGame gui = new ProtocolGuiGame(noOpRemote());
            final RustGameSession session = new RustGameSession(client, gui);

            session.startMatch(1L, "d0", "d1", "Alice", "Bob");
            session.applyNextLine();

            final Tracker tracker = session.getTracker();
            final StackItemView spell = tracker.getObj(TrackableTypes.StackItemViewType, 100);
            final StackItemView ability = tracker.getObj(TrackableTypes.StackItemViewType, 101);
            assertThat(spell.isAbility()).isFalse();
            assertThat(ability.isAbility()).isTrue();
            for (final StackItemView item : List.of(spell, ability)) {
                assertThat(item.getTargetCards().iterator().hasNext()).isFalse();
                assertThat(item.getTargetPlayers().iterator().hasNext()).isFalse();
                assertThat(item.getTargetStackItems().iterator().hasNext()).isFalse();
                assertThat(item.getOptionalCostString()).isEmpty();
                assertThat(item.isOptionalTrigger()).isFalse();
            }

            // New CardView/PlayerView objects also default their collection props
            // to empty instead of null.
            final CardView bear = tracker.getObj(TrackableTypes.CardViewType, 10);
            assertThat(bear.getProps()).containsKey(TrackableProperty.AttachedCards);
            assertThat(bear.getAllAttachedCards()).isEmpty();
            final PlayerView ai = tracker.getObj(TrackableTypes.PlayerViewType, 1);
            for (final TrackableProperty zone : List.of(TrackableProperty.Hand, TrackableProperty.Library,
                    TrackableProperty.Graveyard, TrackableProperty.Battlefield, TrackableProperty.Exile,
                    TrackableProperty.Command)) {
                assertThat(ai.getProps()).containsKey(zone);
            }
            assertThat(ai.getHand()).isEmpty();
            assertThat(ai.getBattlefield()).isEmpty();
        }
    }

    @Test
    public void stackItemTargetsResolveAndObjectDeltasPreserveThem() throws IOException {
        final int p0Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 0);
        final int p1Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 1);
        final int cardKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 10);
        final int spellKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_STACK_ITEM_VIEW, 100);
        final int targetKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_STACK_ITEM_VIEW, 101);
        final int freshKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_STACK_ITEM_VIEW, 102);
        final String input = String.format("""
                {"line":"hello","version":2}
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"Main1","PlayerTurn":0,"Players":[0,1],"Stack":[100,101],"GameOver":false},"%d":{"Name":"You","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Name":"AI","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Name":"Grizzly Bears","Owner":1,"Controller":1,"Zone":"Stack"},"%d":{"SourceCard":10,"ActivatingPlayer":0,"Description":"Grizzly Bears","Key":"Grizzly Bears","Ability":false,"TargetCards":[10],"TargetPlayers":[1],"TargetStackItems":[101],"OptionalCosts":"Kicker","OptionalTrigger":false},"%d":{"SourceCard":10,"ActivatingPlayer":1,"Description":"Counterspell","Key":"Counterspell","Ability":false}}}
                {"line":"delta","version":2,"sequenceNumber":1,"objectDeltas":{"%d":{"Description":"Grizzly Bears (updated)"}},"newObjects":{"%d":{"SourceCard":10,"ActivatingPlayer":0,"Description":"Lightning Bolt","Key":"Lightning Bolt","Ability":false}}}
                """, ROOT_KEY, p0Key, p1Key, cardKey, spellKey, targetKey, spellKey, freshKey);

        final StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final ProtocolGuiGame gui = new ProtocolGuiGame(noOpRemote());
            final RustGameSession session = new RustGameSession(client, gui);

            session.startMatch(1L, "d0", "d1", "Alice", "Bob");
            session.applyNextLine();
            session.applyNextLine();

            final Tracker tracker = session.getTracker();
            final StackItemView spell = tracker.getObj(TrackableTypes.StackItemViewType, 100);
            final CardView bear = tracker.getObj(TrackableTypes.CardViewType, 10);
            final PlayerView ai = tracker.getObj(TrackableTypes.PlayerViewType, 1);
            final StackItemView counterspell = tracker.getObj(TrackableTypes.StackItemViewType, 101);
            assertThat(spell.getTargetCards()).containsExactly(bear);
            assertThat(spell.getTargetPlayers()).containsExactly(ai);
            assertThat(spell.getTargetStackItems()).containsExactly(counterspell);
            assertThat(spell.getOptionalCostString()).isEqualTo("Kicker");

            // A delta touching only Description must not wipe the resolved
            // targets with empty defaults; a brand-new stack item in the same
            // delta's newObjects still gets them.
            assertThat(spell.getText()).isEqualTo("Grizzly Bears (updated)");
            assertThat(spell.getTargetCards()).containsExactly(bear);
            final StackItemView fresh = tracker.getObj(TrackableTypes.StackItemViewType, 102);
            assertThat(fresh.getTargetCards().iterator().hasNext()).isFalse();
            assertThat(fresh.getTargetPlayers().iterator().hasNext()).isFalse();
            assertThat(fresh.getTargetStackItems().iterator().hasNext()).isFalse();
            assertThat(fresh.getOptionalCostString()).isEmpty();
            assertThat(fresh.isOptionalTrigger()).isFalse();
        }
    }

    @Test
    public void snapshotLogEntriesPopulateGameLogAndResolveSourceCards() throws IOException {
        final int p0Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 0);
        final int p1Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 1);
        final int cardKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 10);
        final String input = String.format("""
                {"line":"hello","version":2}
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"Main1","PlayerTurn":0,"Players":[0,1],"GameOver":false},"%d":{"Name":"You","Life":40,"Hand":[],"Battlefield":[10]},"%d":{"Name":"AI","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Name":"Grizzly Bears","Owner":0,"Controller":0,"Zone":"Battlefield"}},"logEntries":["TURN|-1|Turn 1, Alice's turn","DAMAGE|10|Grizzly Bears took 2 damage","BOGUS_TYPE|-1|Unknown types are skipped","MALFORMED"]}
                """, ROOT_KEY, p0Key, p1Key, cardKey);

        final StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final ProtocolGuiGame gui = Mockito.spy(new ProtocolGuiGame(noOpRemote()));
            final RustGameSession session = new RustGameSession(client, gui);

            session.startMatch(1L, "d0", "d1", "Alice", "Bob");
            session.applyNextLine();
            session.notifyViewOpened();

            final List<GameLogEntry> entries = session.getGameView().getGameLog().getAllEntries();
            assertThat(entries).hasSize(2);
            assertThat(entries.get(0).type()).isEqualTo(GameLogEntryType.TURN);
            assertThat(entries.get(0).message()).isEqualTo("Turn 1, Alice's turn");
            assertThat(entries.get(0).sourceCard()).isNull();
            assertThat(entries.get(1).type()).isEqualTo(GameLogEntryType.DAMAGE);
            assertThat(entries.get(1).message()).isEqualTo("Grizzly Bears took 2 damage");
            assertThat(entries.get(1).sourceCard())
                    .isSameAs(session.getTracker().getObj(TrackableTypes.CardViewType, 10));
        }
    }

    @Test
    public void deltaLogEntriesAppendToGameLogAndNotifyObservers() throws IOException {
        final int p0Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 0);
        final int p1Key = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_PLAYER_VIEW, 1);
        final int cardKey = DeltaPacket.makeDeltaKey(DeltaPacket.TYPE_CARD_VIEW, 10);
        final String input = String.format("""
                {"line":"hello","version":2}
                {"line":"snapshot","version":2,"sequenceNumber":0,"gameView":7,"objects":{"%d":{"Turn":1,"Phase":"Main1","PlayerTurn":0,"Players":[0,1],"GameOver":false},"%d":{"Name":"You","Life":40,"Hand":[],"Battlefield":[10]},"%d":{"Name":"AI","Life":40,"Hand":[],"Battlefield":[]},"%d":{"Name":"Grizzly Bears","Owner":0,"Controller":0,"Zone":"Battlefield"}}}
                {"line":"delta","version":2,"sequenceNumber":1,"objectDeltas":{},"newObjects":{},"logEntries":["LIFE|-1|Alice gained 2 life","LAND|10|Alice plays Mountain|with a pipe in the message"]}
                """, ROOT_KEY, p0Key, p1Key, cardKey);

        final StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            final ProtocolGuiGame gui = Mockito.spy(new ProtocolGuiGame(noOpRemote()));
            final RustGameSession session = new RustGameSession(client, gui);

            session.startMatch(1L, "d0", "d1", "Alice", "Bob");
            session.applyNextLine();
            session.notifyViewOpened();
            assertThat(session.getGameView().getGameLog().size()).isZero();

            final int[] notifications = {0};
            session.getGameView().getGameLog().addObserver((o, arg) -> notifications[0]++);
            session.applyNextLine();

            final List<GameLogEntry> entries = session.getGameView().getGameLog().getAllEntries();
            assertThat(entries).hasSize(2);
            assertThat(entries.get(0).type()).isEqualTo(GameLogEntryType.LIFE);
            assertThat(entries.get(0).message()).isEqualTo("Alice gained 2 life");
            assertThat(entries.get(0).sourceCard()).isNull();
            assertThat(entries.get(1).type()).isEqualTo(GameLogEntryType.LAND);
            assertThat(entries.get(1).message()).isEqualTo("Alice plays Mountain|with a pipe in the message");
            assertThat(entries.get(1).sourceCard())
                    .isSameAs(session.getTracker().getObj(TrackableTypes.CardViewType, 10));
            assertThat(notifications[0]).isEqualTo(2);
        }
    }

    private static JsonObject parse(final String line) {
        return JsonParser.parseString(line).getAsJsonObject();
    }

    private static List<String> lines(final StringWriter writer) {
        return List.of(writer.toString().trim().split("\\R"));
    }

    private static String actionLine(final StringWriter writer) {
        String line = writer.toString().trim().split("\\R")[0];
        writer.getBuffer().setLength(0);
        return parse(line).get("action").getAsString();
    }

    private static JsonObject actionObject(final StringWriter writer) {
        String line = writer.toString().trim().split("\\R")[0];
        writer.getBuffer().setLength(0);
        JsonObject action = parse(line).get("action").getAsJsonObject();
        return action.entrySet().iterator().next().getValue().getAsJsonObject();
    }

    private static JsonObject yieldUpdateObject(final StringWriter writer) {
        JsonObject yieldAction = actionObject(writer);
        return yieldAction.get("update").getAsJsonObject().get("SetYieldPref").getAsJsonObject();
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
}
