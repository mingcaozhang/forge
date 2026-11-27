package forge.baseline.parity;

import forge.CardStorageReader;
import forge.StaticData;
import forge.ai.simulation.AiCardLists;
import forge.card.CardDb;
import forge.card.CardEdition;
import forge.card.CardRules;
import forge.card.ICardFace;
import forge.game.GameFormat;
import forge.localinstance.properties.ForgeConstants;
import forge.util.FileUtil;
import forge.util.Lang;
import forge.util.Localizer;

import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Emits a per-card field-hash manifest for the full Forge card database so the Rust {@code forge-data}
 * parser can be validated against it (phase 36.2).
 *
 * <p>For every {@code .txt} under {@code res/cardsfolder} (relative path is the card key) we parse the
 * card with the real {@link CardRules} parser and serialize a canonical record, then store its SHA-256.
 * The canonical record is a sequence of {@code key="value"} lines where every value is a JSON-escaped
 * string (see {@link #esc(String)}), so values can never inject a record separator. Faces are ordered
 * main, other, then the main face's functional variants, then the other face's functional variants
 * (each group sorted by variant key). Editions, formats and combo memberships are attributed by the
 * card's full name. The Rust test recomputes the same canonical record and must obtain the same hash.
 */
public final class CardDbManifestGenerator {

    private static final String LOCALE = "en-US";
    private static final int FORMAT_VERSION = 1;

    private CardDbManifestGenerator() {
    }

    /** The editions index plus the {@link CardEdition.Collection} reused to resolve placeholder faces. */
    private record EditionData(CardEdition.Collection editions, Map<String, List<String>> index) {
    }

    public static void main(String[] args) {
        new HeadlessGuiBase(); // must precede any ForgeConstants access
        String outFileArg = null;
        String cardsDirArg = null;
        Integer limit = null;
        String dump = null;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--out-file" -> outFileArg = value(args, ++i, a);
                case "--cards-dir" -> cardsDirArg = value(args, ++i, a);
                case "--limit" -> limit = Integer.parseInt(value(args, ++i, a));
                case "--dump" -> dump = value(args, ++i, a);
                case "--help", "-h" -> {
                    printUsage();
                    return;
                }
                default -> {
                    System.err.println("unknown option: " + a);
                    printUsage();
                    System.exit(2);
                }
            }
        }

        Path cardsDir = Path.of(cardsDirArg != null ? cardsDirArg : ForgeConstants.CARD_DATA_DIR).toAbsolutePath().normalize();
        if (!Files.isDirectory(cardsDir)) {
            System.err.println("cards dir does not exist: " + cardsDir);
            System.exit(2);
            return;
        }
        Path outFile = (outFileArg != null ? Path.of(outFileArg) : defaultOutFile(cardsDir))
                .toAbsolutePath().normalize();

        try {
            Localizer.getInstance().initialize(LOCALE, ForgeConstants.LANG_DIR);
            Lang.createInstance(LOCALE);

            List<Path> cardFiles = collectCardFiles(cardsDir);
            System.out.println("found " + cardFiles.size() + " card files under " + cardsDir);

            EditionData editionsData = buildEditionsIndex(ForgeConstants.EDITIONS_DIR);
            Map<String, List<String>> editionsIndex = editionsData.index();
            ensureStaticData(); // GameFormat's constructor dereferences StaticData.instance()
            Map<String, List<String>> formatsIndex = buildFormatsIndex(ForgeConstants.FORMATS_DATA_DIR, ForgeConstants.USER_FORMATS_DIR);
            Map<String, List<String>> combosIndex = buildCombosIndex(
                    ForgeConstants.COMMANDER_COMBOS_FILE, ForgeConstants.AI_COMMANDER_COMBOS_FILE);

            int n = limit != null ? Math.min(limit, cardFiles.size()) : cardFiles.size();

            // Parse every card (placeholder-face resolution needs the whole face index) and keep the
            // results in file order.
            List<CardRules> allRules = parseAndResolveAll(cardFiles, cardsDir, editionsData.editions());

            if (dump != null) {
                for (int i = 0; i < cardFiles.size(); i++) {
                    if (relative(cardsDir, cardFiles.get(i)).equals(dump)) {
                        System.out.println(canonical(allRules.get(i), editionsIndex, formatsIndex, combosIndex));
                        return;
                    }
                }
                System.err.println("card not found: " + dump);
                System.exit(2);
                return;
            }

            List<String> lines = new ArrayList<>(n + 8);
            lines.add("# forge carddb manifest");
            lines.add("format=forge-carddb-manifest");
            lines.add("version=" + FORMAT_VERSION);
            lines.add("locale=" + LOCALE);
            lines.add("count=" + n);

            List<String> cardLines = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                String rel = relative(cardsDir, cardFiles.get(i));
                String hash = sha256Hex(canonical(allRules.get(i), editionsIndex, formatsIndex, combosIndex)
                        .getBytes(StandardCharsets.UTF_8));
                cardLines.add(rel + "\t" + hash);
            }

            String digest = sha256Hex(String.join("\n", cardLines).getBytes(StandardCharsets.UTF_8));
            lines.add("digest=" + digest);
            lines.addAll(cardLines);

            Files.createDirectories(outFile.getParent());
            Files.writeString(outFile, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
            System.out.println("wrote " + outFile + " (" + cardLines.size() + " cards)");
        } catch (ParityException | UncheckedIOException e) {
            System.err.println("manifest generation failed: " + e.getMessage());
            System.exit(1);
        } catch (Exception e) {
            System.err.println("manifest generation failed: " + e);
            e.printStackTrace();
            System.exit(1);
        }
    }

    // -------------------------------------------------------------------------------------- data collection

    private static Path defaultOutFile(Path cardsDir) {
        // cardsDir = <forge>/forge-gui/res/cardsfolder  ->  <forge>/../forge-rs
        Path forgeRoot = cardsDir.resolve("..").resolve("..").resolve("..").toAbsolutePath().normalize();
        return forgeRoot.resolve("..").resolve("forge-rs").resolve("fixtures").resolve("carddb").resolve("manifest.txt");
    }

    private static List<Path> collectCardFiles(Path cardsDir) {
        List<Path> files = new ArrayList<>();
        try (var walk = Files.walk(cardsDir)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".txt"))
                    .sorted()
                    .forEach(files::add);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot walk " + cardsDir, e);
        }
        return files;
    }

    private static String relative(Path base, Path file) {
        return base.relativize(file).toString().replace('\\', '/');
    }

    private static String nameWithoutExt(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? fileName : fileName.substring(0, dot);
    }

    private static List<String> readLines(Path p) {
        try {
            return FileUtil.readAllLines(new InputStreamReader(Files.newInputStream(p), StandardCharsets.UTF_8), true);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + p, e);
        }
    }

    /**
     * Parses every card file, then resolves {@code CopyFaceFrom} placeholder faces exactly the way the
     * real {@link CardDb} does: index every face by name, then supply the placeholders <em>in place</em>
     * on the very {@link CardRules} instances that are returned. A standalone single-file parse cannot do
     * this because a placeholder face references a card elsewhere in the database.
     */
    private static List<CardRules> parseAndResolveAll(List<Path> cardFiles, Path cardsDir, CardEdition.Collection editions) {
        CardRules.Reader reader = new CardRules.Reader();
        List<CardRules> all = new ArrayList<>(cardFiles.size());
        Map<String, CardRules> byName = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        int failures = 0;
        for (Path p : cardFiles) {
            String rel = relative(cardsDir, p);
            try {
                CardRules rules = reader.readCard(readLines(p), nameWithoutExt(p.getFileName().toString()));
                rules.setPath(rel);
                all.add(rules);
                byName.put(rules.getPreInitName(), rules);
            } catch (Exception e) {
                failures++;
                System.err.println("failed to parse " + rel + ": " + e);
            }
        }
        if (failures > 0) {
            throw new ParityException(failures + " cards failed to parse");
        }
        new CardDb(byName, editions, new HashSet<>());
        return all;
    }

    // ----------------------------------------------------------------------------- StaticData bootstrap

    /**
     * {@code GameFormat}'s constructor dereferences {@link StaticData#instance()} (to validate set
     * codes). The banned/restricted/additional card-name lists we extract come from the format files
     * themselves, so a minimal, card-free {@code StaticData} is sufficient — the same headless
     * bootstrap the baseline engine uses.
     */
    private static synchronized void ensureStaticData() {
        if (StaticData.instance() != null) {
            return;
        }
        try {
            Path base = Files.createTempDirectory("forge-carddb-manifest-staticdata");
            Files.createDirectories(base.resolve("cards"));
            Files.createDirectories(base.resolve("custom-cards"));
            new StaticData(
                    new CardStorageReader(base.resolve("cards").toString(), null, false),
                    new CardStorageReader(base.resolve("custom-cards").toString(), null, false),
                    base.resolve("editions").toString(),
                    base.resolve("custom-editions").toString(),
                    base.resolve("blockdata").toString(),
                    "auto",
                    false,
                    false);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to bootstrap a minimal StaticData", e);
        }
    }

    // --------------------------------------------------------------------------------------- editions index

    private static EditionData buildEditionsIndex(String editionsDir) {
        Map<String, List<String>> index = new HashMap<>();
        CardEdition.Collection editions = new CardEdition.Collection(new CardEdition.Reader(new File(editionsDir)));
        for (CardEdition edition : editions) {
            String code = edition.getCode();
            for (CardEdition.EditionEntry entry : edition.getAllCardsInSet()) {
                String key = entry.name();
                if (key == null) {
                    continue;
                }
                String value = code + "|" + nullToEmpty(entry.collectorNumber())
                        + "|" + (entry.rarity() == null ? "" : entry.rarity().name())
                        + "|" + nullToEmpty(entry.artistName());
                index.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
            }
        }
        for (List<String> v : index.values()) {
            v = new ArrayList<>(new HashSet<>(v));
            v.sort(Comparator.naturalOrder());
        }
        return new EditionData(editions, index);
    }

    // --------------------------------------------------------------------------------------- formats index

    private static Map<String, List<String>> buildFormatsIndex(String formatsDir, String userFormatsDir) {
        Map<String, List<String>> index = new HashMap<>();
        GameFormat.Reader reader = new GameFormat.Reader(new File(formatsDir), new File(userFormatsDir), false);
        Map<String, GameFormat> formats = reader.readAll();
        for (GameFormat format : formats.values()) {
            String name = format.getName();
            addFormatMembers(index, name, "B", format.getBannedCardNames());
            addFormatMembers(index, name, "R", format.getRestrictedCards());
            addFormatMembers(index, name, "A", format.getAdditionalCards());
        }
        for (List<String> v : index.values()) {
            v = new ArrayList<>(new HashSet<>(v));
            v.sort(Comparator.naturalOrder());
        }
        return index;
    }

    private static void addFormatMembers(Map<String, List<String>> index, String format, String tag, List<String> names) {
        if (names == null) {
            return;
        }
        for (String n : names) {
            if (n == null || n.isBlank()) {
                continue;
            }
            index.computeIfAbsent(n.trim(), k -> new ArrayList<>()).add(format + "|" + tag);
        }
    }

    // ---------------------------------------------------------------------------------------- combos index

    private static Map<String, List<String>> buildCombosIndex(String... comboFiles) {
        Map<String, List<String>> byCard = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (String file : comboFiles) {
            Path p = Path.of(file);
            if (!Files.isRegularFile(p)) {
                continue;
            }
            for (String raw : FileUtil.readFile(p.toFile())) {
                String line = stripComment(raw);
                if (line.isEmpty()) {
                    continue;
                }
                String[] parts = line.split("\\s*\\|\\s*");
                if (parts.length < 3 || parts[1].trim().isEmpty() || parts[2].trim().isEmpty()) {
                    continue;
                }
                String firstKey = AiCardLists.normalize(parts[1].trim());
                String secondKey = AiCardLists.normalize(parts[2].trim());
                if (firstKey.equals(secondKey)) {
                    continue;
                }
                String key = firstKey.compareTo(secondKey) <= 0
                        ? firstKey + "\u0000" + secondKey
                        : secondKey + "\u0000" + firstKey;
                if (!seen.add(key)) {
                    continue;
                }
                byCard.computeIfAbsent(firstKey, k -> new ArrayList<>()).add(key);
                byCard.computeIfAbsent(secondKey, k -> new ArrayList<>()).add(key);
            }
        }
        for (List<String> v : byCard.values()) {
            v = new ArrayList<>(new HashSet<>(v));
            v.sort(Comparator.naturalOrder());
        }
        return byCard;
    }

    private static String stripComment(String line) {
        int i = line.indexOf('#');
        return (i < 0 ? line : line.substring(0, i)).trim();
    }

    // -------------------------------------------------------------------------------------------- canonical form

    static String canonical(CardRules rules,
                            Map<String, List<String>> editionsIndex,
                            Map<String, List<String>> formatsIndex,
                            Map<String, List<String>> combosIndex) {
        String fullName = rules.getName();
        StringBuilder sb = new StringBuilder(2048);
        sb.append("name=").append(esc(fullName)).append('\n');

        ICardFace main = rules.getMainPart();
        ICardFace other = rules.getOtherPart();
        sb.append("faces=[");
        boolean firstFace = true;
        if (main != null) {
            face(sb, "main", main);
            firstFace = false;
        }
        if (other != null) {
            if (!firstFace) {
                sb.append(',');
            }
            face(sb, "other", other);
            firstFace = false;
        }
        if (main != null) {
            for (Map.Entry<String, ? extends ICardFace> e : sortedVariants(main.getFunctionalVariants())) {
                if (!firstFace) {
                    sb.append(',');
                }
                face(sb, "variant:" + e.getKey(), e.getValue());
                firstFace = false;
            }
        }
        if (other != null) {
            for (Map.Entry<String, ? extends ICardFace> e : sortedVariants(other.getFunctionalVariants())) {
                if (!firstFace) {
                    sb.append(',');
                }
                face(sb, "variant:other:" + e.getKey(), e.getValue());
                firstFace = false;
            }
        }
        sb.append("]\n");

        sb.append("editions=").append(list(attribution(editionsIndex, fullName))).append('\n');
        sb.append("formats=").append(list(attribution(formatsIndex, fullName))).append('\n');
        sb.append("combos=").append(list(combosFor(fullName, combosIndex)));
        return sb.toString();
    }

    private static List<Map.Entry<String, ? extends ICardFace>> sortedVariants(Map<String, ? extends ICardFace> variants) {
        if (variants == null || variants.isEmpty()) {
            return List.of();
        }
        Map<String, ? extends ICardFace> copy = new LinkedHashMap<>(variants);
        List<Map.Entry<String, ? extends ICardFace>> out = new ArrayList<>(copy.entrySet());
        out.sort(Comparator.comparing(Map.Entry::getKey));
        return out;
    }

    private static void face(StringBuilder sb, String role, ICardFace f) {
        sb.append("{");
        field(sb, "role", role, true);
        field(sb, "name", f.getName(), true);
        field(sb, "flavorName", f.getFlavorName(), false);
        field(sb, "type", f.getType() == null ? "" : f.getType().toString(), true);
        field(sb, "color", f.getColor() == null ? "" : f.getColor().name(), true);
        field(sb, "mana", f.getManaCost() == null ? "no cost" : f.getManaCost().getSimpleString(), true);
        field(sb, "power", f.getPower(), false);
        field(sb, "toughness", f.getToughness(), false);
        field(sb, "loyalty", f.getInitialLoyalty(), false);
        field(sb, "defense", f.getDefense(), false);
        field(sb, "nonAbilityText", f.getNonAbilityText(), true);
        field(sb, "oracleText", f.getOracleText(), true);
        listField(sb, "keywords", f.getKeywords());
        listField(sb, "abilities", f.getAbilities());
        listField(sb, "staticAbilities", f.getStaticAbilities());
        listField(sb, "triggers", f.getTriggers());
        listField(sb, "replacements", f.getReplacements());
        listField(sb, "deckRules", f.getDeckRules());
        listField(sb, "draftActions", f.getDraftActions());
        listField(sb, "variables", variables(f.getVariables()));
        sb.append('}');
    }

    private static List<String> variables(Iterable<Map.Entry<String, String>> variables) {
        List<String> out = new ArrayList<>();
        if (variables != null) {
            for (Map.Entry<String, String> e : variables) {
                out.add(e.getKey() + "=" + nullToEmpty(e.getValue()));
            }
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    private static List<String> attribution(Map<String, List<String>> index, String fullName) {
        Set<String> keys = new HashSet<>();
        keys.add(fullName);
        return collectSorted(index, keys);
    }

    private static List<String> combosFor(String fullName, Map<String, List<String>> combosIndex) {
        Set<String> keys = new HashSet<>();
        keys.add(AiCardLists.normalize(fullName));
        if (fullName.contains("//")) {
            for (String faceName : fullName.split("//")) {
                keys.add(AiCardLists.normalize(faceName));
            }
        }
        return collectSorted(combosIndex, keys);
    }

    private static List<String> collectSorted(Map<String, List<String>> index, Set<String> keys) {
        Set<String> out = new HashSet<>();
        for (String key : keys) {
            List<String> values = index.get(key);
            if (values != null) {
                out.addAll(values);
            }
        }
        List<String> sorted = new ArrayList<>(out);
        sorted.sort(Comparator.naturalOrder());
        return sorted;
    }

    // ------------------------------------------------------------------------------------- canonical emitter

    private static void field(StringBuilder sb, String key, String value, boolean required) {
        if (sb.charAt(sb.length() - 1) != '{') {
            sb.append(',');
        }
        sb.append(esc(key)).append(':');
        if (value == null) {
            sb.append(required ? "''" : "null");
        } else {
            sb.append('"').append(esc(value)).append('"');
        }
    }

    private static void listField(StringBuilder sb, String key, Iterable<String> items) {
        if (sb.charAt(sb.length() - 1) != '{') {
            sb.append(',');
        }
        sb.append(esc(key)).append(':').append(list(items));
    }

    private static String list(Iterable<String> items) {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (String item : items == null ? List.<String>of() : items) {
            if (!first) {
                sb.append(',');
            }
            sb.append('"').append(esc(item)).append('"');
            first = false;
        }
        sb.append(']');
        return sb.toString();
    }

    static String esc(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> b.append("\\\\");
                case '"' -> b.append("\\\"");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                case '\b' -> b.append("\\b");
                case '\f' -> b.append("\\f");
                default -> {
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
                }
            }
        }
        return b.toString();
    }

    // ---------------------------------------------------------------------------------------------- utilities

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static String sha256Hex(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new ParityException("SHA-256 unavailable: " + e.getMessage());
        }
    }

    private static String value(String[] args, int index, String option) {
        if (index >= args.length) {
            System.err.println(option + " needs a value");
            System.exit(2);
        }
        return args[index];
    }

    private static void printUsage() {
        System.out.println("""
                usage: CardDbManifestGenerator [--out-file <path>] [--cards-dir <dir>]
                                               [--limit <n>] [--dump <relpath>]

                Emits a per-card SHA-256 field-hash manifest for the full Forge card DB.
                --out-file defaults to ../forge-rs/fixtures/carddb/manifest.txt.
                --dump prints the canonical record for one card (relative path) and exits.""");
    }
}
