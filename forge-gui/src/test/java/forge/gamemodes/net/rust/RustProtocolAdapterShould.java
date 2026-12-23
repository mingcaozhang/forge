package forge.gamemodes.net.rust;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.phase.PhaseType;
import forge.game.player.PlayerView;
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
import forge.localinstance.properties.ForgePreferences.FPref;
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
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;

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
