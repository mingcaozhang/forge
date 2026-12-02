package forge.gamemodes.net.rust;

import forge.card.CardRarity;
import forge.card.CardRules;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.item.PaperCard;
import forge.util.Localizer;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class RustDeckSpecShould {

    @BeforeClass
    public void initializeLocalizer() {
        File languagesDirectory = findLanguagesDirectory();
        if (languagesDirectory != null) {
            Localizer.getInstance().initialize("en-US", languagesDirectory.getAbsolutePath());
        }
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

    private static PaperCard card(final String name) {
        return new PaperCard(CardRules.fromScript(List.of("Name:" + name)), "", CardRarity.Common);
    }

    @Test
    public void serializesCommanderAndMainWithNamesAndCounts() {
        final Deck deck = new Deck();
        deck.getOrCreate(DeckSection.Commander).add(card("Baseline Bear"), 1);
        deck.getOrCreate(DeckSection.Main).add(card("Baseline Island"), 19);

        final String spec = RustDeckSpec.toDeckSpec(deck, "Alice");

        assertThat(spec).isEqualTo(
                "version=1\n"
                        + "name=Alice\n"
                        + "[Commander]\n"
                        + "count=1\n"
                        + "Name:Baseline Bear\n"
                        + "[Main]\n"
                        + "count=19\n"
                        + "Name:Baseline Island\n");
    }

    @Test
    public void promotesFirstMainCardWhenNoCommanderSection() {
        final Deck deck = new Deck();
        deck.getOrCreate(DeckSection.Main).add(card("Baseline Island"), 5);

        final String spec = RustDeckSpec.toDeckSpec(deck, "Alice");

        assertThat(countOccurrences(spec, "[Commander]")).isEqualTo(1);
        assertThat(spec).contains("Name:Baseline Island");
        // promoted commander + the main copy
        assertThat(countOccurrences(spec, "Name:Baseline Island")).isEqualTo(2);
    }

    @Test
    public void fallsBackToDefaultNameWhenBlank() {
        final Deck deck = new Deck();
        deck.getOrCreate(DeckSection.Commander).add(card("Baseline Bear"), 1);

        final String spec = RustDeckSpec.toDeckSpec(deck, "   ");

        assertThat(spec).contains("name=Player\n");
    }

    @Test
    public void rejectsDeckWithNoCards() {
        final Deck deck = new Deck();

        assertThatThrownBy(() -> RustDeckSpec.toDeckSpec(deck, "Alice"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static int countOccurrences(final String haystack, final String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) != -1) {
            count++;
            idx += needle.length();
        }
        return count;
    }
}
