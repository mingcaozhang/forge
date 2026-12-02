package forge.gamemodes.net.rust;

import forge.deck.CardPool;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.item.PaperCard;

import java.util.ArrayList;
import java.util.List;
import java.util.Map.Entry;

/**
 * Serializes a Forge {@link Deck} into the v1 deckspec grammar the Rust server
 * expects. The golden-rig engine only validates the spec (it does not read card
 * identities), so each card is emitted as a single {@code Name:} line.
 */
public final class RustDeckSpec {

    private RustDeckSpec() {
    }

    public static String toDeckSpec(final Deck deck, final String playerName) {
        if (deck == null) {
            throw new IllegalArgumentException("deck must not be null");
        }
        final CardPool main = deck.get(DeckSection.Main);
        final Entry<PaperCard, Integer> commander = firstCard(deck.get(DeckSection.Commander), main);
        if (commander == null) {
            throw new IllegalArgumentException("deck has no cards to use as a commander");
        }

        StringBuilder sb = new StringBuilder();
        sb.append("version=1\n");
        sb.append("name=").append(sanitize(playerName)).append('\n');

        sb.append("[Commander]\n");
        sb.append("count=").append(commander.getValue()).append('\n');
        sb.append("Name:").append(commander.getKey().getName()).append('\n');

        appendSection(sb, "Main", main);
        appendSection(sb, "Sideboard", deck.get(DeckSection.Sideboard));
        return sb.toString();
    }

    private static Entry<PaperCard, Integer> firstCard(final CardPool preferred, final CardPool fallback) {
        if (preferred != null) {
            for (Entry<PaperCard, Integer> entry : preferred) {
                return entry;
            }
        }
        if (fallback != null) {
            for (Entry<PaperCard, Integer> entry : fallback) {
                return entry;
            }
        }
        return null;
    }

    private static void appendSection(final StringBuilder sb, final String section, final CardPool pool) {
        final List<Entry<PaperCard, Integer>> entries = new ArrayList<>();
        if (pool != null) {
            for (Entry<PaperCard, Integer> entry : pool) {
                entries.add(entry);
            }
        }
        if (entries.isEmpty()) {
            return;
        }
        sb.append('[').append(section).append("]\n");
        for (Entry<PaperCard, Integer> entry : entries) {
            sb.append("count=").append(entry.getValue()).append('\n');
            sb.append("Name:").append(entry.getKey().getName()).append('\n');
        }
    }

    private static String sanitize(final String name) {
        if (name == null) {
            return "Player";
        }
        String trimmed = name.trim();
        return trimmed.isEmpty() ? "Player" : trimmed;
    }
}
