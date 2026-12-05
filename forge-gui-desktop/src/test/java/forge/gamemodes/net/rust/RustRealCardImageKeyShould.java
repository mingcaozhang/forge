package forge.gamemodes.net.rust;

import forge.ImageKeys;
import forge.game.card.CardView;
import forge.gamemodes.net.IRemote;
import forge.gamemodes.net.ProtocolGuiGame;
import forge.gamemodes.net.event.IdentifiableNetEvent;
import forge.gamemodes.net.event.NetEvent;
import forge.headless.TestUtils;
import forge.item.PaperCard;
import forge.trackable.TrackableTypes;
import forge.util.ImageUtil;
import org.testng.annotations.Test;

import java.io.StringReader;
import java.io.StringWriter;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertTrue;

/**
 * Verifies Phase 39.7: when a Rust-backed snapshot carries a real card name, the
 * {@code RustGameSession} replaces the generic {@code "card"} image key with the
 * real Forge art key before the state reaches the tracker, so card panels render
 * actual art instead of a placeholder.
 *
 * <p>Lives in {@code forge-gui-desktop} because resolving a card name to an image
 * key requires the card database, which the desktop test bootstrap loads.
 */
public class RustRealCardImageKeyShould {

    @Test(timeOut = 300_000)
    public void snapshotResolvesRealCardNameToRealImageKey() throws Exception {
        TestUtils.ensureFModelInitialized();

        // Mirror forge-rs key encoding: make_key(type, id) = (type << 28) | id.
        // GameView id 7 (type 3), PlayerView 0 (type 1), CardView id 20 (type 0),
        // and that card's Original CSV state (type 4, composite id = cardId * 16 + 0).
        final int cardId = 20;
        final int cardViewKey = (0 << 28) | cardId;
        final int csvOriginalKey = (4 << 28) | (cardId * 16);
        final String input = String.format(
                "{\"line\":\"hello\",\"version\":2}\n"
                        + "{\"line\":\"snapshot\",\"version\":2,\"sequenceNumber\":0,\"gameView\":7,"
                        + "\"objects\":{\"805306375\":{\"Turn\":0,\"Phase\":\"MAIN1\"},"
                        + "\"268435456\":{\"Name\":\"Alice\"},"
                        + "\"%d\":{\"Zone\":\"battlefield\"},"
                        + "\"%d\":{\"Name\":\"Island\",\"ImageKey\":\"card\"}}}",
                cardViewKey, csvOriginalKey);

        final StringWriter output = new StringWriter();
        try (RustClient client = new RustClient(new StringReader(input), output)) {
            ProtocolGuiGame gui = new ProtocolGuiGame(noOpRemote());
            RustGameSession session = new RustGameSession(client, gui);

            session.startMatch(123L, "human-deck", "ai-deck", "Alice", "Bob");
            session.applyNextLine();

            CardView card = session.getTracker().getObj(TrackableTypes.CardViewType, cardId);
            assertNotNull(card, "expected a CardView to be created for the snapshot card");

            String imageKey = card.getCurrentState().getTrackableImageKey();
            assertNotEquals("card", imageKey,
                    "the generic 'card' placeholder must be replaced by a real Forge art key");
            assertTrue(imageKey.startsWith(ImageKeys.CARD_PREFIX),
                    "expected a real card art key, got: " + imageKey);

            PaperCard resolved = ImageUtil.getPaperCardFromImageKey(imageKey);
            assertNotNull(resolved, "the resolved image key must map back to a real paper card");
            assertEquals("Island", resolved.getName());
        }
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
