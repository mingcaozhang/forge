package forge.baseline.parity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class DckToDeckSpec {

    private static final Pattern CARD_LINE = Pattern.compile("^(\\d+)\\s+(.+)$");

    private DckToDeckSpec() {
    }

    public static void main(String[] args) {
        Path dck = null;
        Path out = null;
        Path cardsDir = null;
        String name = null;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            String value;
            switch (arg) {
                case "--dck" -> dck = Path.of(value(args, ++i, arg));
                case "--out" -> out = Path.of(value(args, ++i, arg));
                case "--cards-dir" -> cardsDir = Path.of(value(args, ++i, arg));
                case "--name" -> name = value(args, ++i, arg);
                case "--help", "-h" -> {
                    printUsage();
                    return;
                }
                default -> {
                    System.err.println("unknown option: " + arg);
                    printUsage();
                    System.exit(2);
                }
            }
        }

        try {
            if (dck == null) {
                throw new ParityException("--dck is required");
            }
            if (out == null) {
                throw new ParityException("--out is required");
            }
            if (name == null || name.isBlank()) {
                throw new ParityException("--name is required");
            }
            if (cardsDir == null) {
                cardsDir = Path.of("..", "forge-gui", "res", "cardsfolder");
            }
            convert(dck, out, cardsDir, name.strip());
        } catch (ParityException | IOException e) {
            System.err.println("deck spec conversion failed: " + e.getMessage());
            if (e.getCause() != null) {
                System.err.println("caused by: " + e.getCause());
            }
            System.exit(1);
        }
    }

    static void convert(Path dck, Path out, Path cardsDir, String playerName) throws IOException {
        Map<String, Path> cardScripts = indexCardScripts(cardsDir);
        List<String> lines = Files.readAllLines(dck, StandardCharsets.UTF_8);

        List<String> commander = new ArrayList<>();
        List<String> main = new ArrayList<>();
        List<String> sideboard = new ArrayList<>();
        String section = null;

        for (String rawLine : lines) {
            String line = rawLine.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("[") && line.endsWith("]")) {
                String header = line.substring(1, line.length() - 1).strip().toLowerCase();
                section = switch (header) {
                    case "commander" -> "commander";
                    case "main" -> "main";
                    case "sideboard" -> "sideboard";
                    default -> null;
                };
                continue;
            }
            if (section == null) {
                continue;
            }
            Matcher matcher = CARD_LINE.matcher(line);
            if (!matcher.matches()) {
                continue;
            }
            int count = Integer.parseInt(matcher.group(1));
            String cardPart = matcher.group(2);
            int pipe = cardPart.lastIndexOf('|');
            if (pipe >= 0) {
                cardPart = cardPart.substring(0, pipe);
            }
            if (cardPart.endsWith("+")) {
                cardPart = cardPart.substring(0, cardPart.length() - 1);
            }
            String cardName = cardPart.strip();
            Path scriptPath = cardScripts.get(cardName);
            if (scriptPath == null) {
                throw new ParityException("cannot find a card script for: " + cardName);
            }
            List<String> script = readScript(scriptPath);
            List<String> target = switch (section) {
                case "commander" -> commander;
                case "main" -> main;
                default -> sideboard;
            };
            appendEntry(target, count, script);
        }

        StringBuilder sb = new StringBuilder();
        sb.append("version=1\n");
        sb.append("name=").append(playerName).append('\n');
        appendSection(sb, "Commander", commander);
        appendSection(sb, "Main", main);
        appendSection(sb, "Sideboard", sideboard);

        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
    }

    /**
     * Builds an inline-card-script deck spec from card-name/count maps. Used by
     * the Phase 40.2.2 sweep harness to synthesize the deterministic sweep
     * decks. The {@code main} section is emitted grouped by name and sorted
     * case-insensitively, so the Java file order equals the Rust
     * {@code RealDeck::load} sorted order and the pre-shuffle libraries match.
     */
    public static String buildDeckspec(Path cardsDir, String playerName,
                                       Map<String, Integer> commander, Map<String, Integer> main)
            throws IOException {
        return buildDeckspec(indexCardScripts(cardsDir), playerName, commander, main);
    }

    /**
     * Same as {@link #buildDeckspec(Path, String, Map, Map)}, reusing an already
     * indexed {@code cardsfolder} map so batched sweeps scan disk only once.
     */
    static String buildDeckspec(Map<String, Path> cardScripts, String playerName,
                                Map<String, Integer> commander, Map<String, Integer> main)
            throws IOException {
        List<String> commanderLines = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : sortedByCaseInsensitiveName(commander)) {
            appendEntry(commanderLines, entry.getValue(), scriptFor(cardScripts, entry.getKey()));
        }
        List<String> mainLines = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : sortedByCaseInsensitiveName(main)) {
            appendEntry(mainLines, entry.getValue(), scriptFor(cardScripts, entry.getKey()));
        }
        StringBuilder sb = new StringBuilder();
        sb.append("version=1\n");
        sb.append("name=").append(playerName).append('\n');
        appendSection(sb, "Commander", commanderLines);
        appendSection(sb, "Main", mainLines);
        return sb.toString();
    }

    private static List<Map.Entry<String, Integer>> sortedByCaseInsensitiveName(Map<String, Integer> cards) {
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(cards.entrySet());
        entries.sort(Map.Entry.comparingByKey(String.CASE_INSENSITIVE_ORDER));
        return entries;
    }

    private static List<String> scriptFor(Map<String, Path> cardScripts, String name) throws IOException {
        Path scriptPath = cardScripts.get(name);
        if (scriptPath == null) {
            throw new ParityException("cannot find a card script for: " + name);
        }
        return readScript(scriptPath);
    }

    static Map<String, Path> indexCardScripts(Path cardsDir) throws IOException {
        Map<String, Path> byName = new HashMap<>();
        try (Stream<Path> stream = Files.walk(cardsDir)) {
            List<Path> files = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".txt"))
                    .sorted()
                    .toList();
            for (Path file : files) {
                String name = firstName(file);
                if (name != null) {
                    byName.putIfAbsent(name, file);
                }
            }
        }
        return byName;
    }

    private static String firstName(Path file) throws IOException {
        for (String rawLine : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String line = rawLine.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("Name:")) {
                return line.substring("Name:".length()).strip();
            }
            return null;
        }
        return null;
    }

    private static List<String> readScript(Path file) throws IOException {
        List<String> script = new ArrayList<>();
        for (String rawLine : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String line = rawLine.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.contains(":")) {
                script.add(line);
            }
        }
        return script;
    }

    private static void appendEntry(List<String> sectionLines, int count, List<String> script) {
        if (script.isEmpty() || !script.get(0).startsWith("Name:")) {
            throw new ParityException("card script has no Name: line: " + script);
        }
        sectionLines.add("count=" + count);
        sectionLines.addAll(script);
    }

    private static void appendSection(StringBuilder sb, String header, List<String> lines) {
        if (lines.isEmpty()) {
            return;
        }
        sb.append('[').append(header).append("]\n");
        for (String line : lines) {
            sb.append(line).append('\n');
        }
    }

    private static String value(String[] args, int index, String option) {
        if (index >= args.length) {
            throw new ParityException(option + " needs a value");
        }
        return args[index];
    }

    private static void printUsage() {
        System.out.println("""
                usage: DckToDeckSpec --dck <file.dck> --out <file.deckspec> --name <player>
                                     [--cards-dir <cardsfolder>]
                """);
    }
}
