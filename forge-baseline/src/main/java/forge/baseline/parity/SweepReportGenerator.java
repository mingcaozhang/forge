package forge.baseline.parity;

import forge.baseline.parity.ParityRunner.ParityOptions;
import forge.baseline.parity.ParityRunner.ParityReport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The Java side of Phase 40.2.2: the uniform single-card sweep harness
 * generator. For a target card name and seed it synthesizes a deterministic
 * two-player Commander matchup, runs it headlessly through
 * {@link ParityRunner#run} with the {@code sweep} policy (and the hand rig)
 * and {@code fullState} enabled, and commits a self-contained fixture
 * directory (the two inline-script deck specs, an {@code input.txt}, and a
 * full-state {@code report.txt}).
 *
 * <p>The target player (player 0) carries the card under test: a 20-card main
 * of the fixed 19 basic-land ramp (4 Mountain / 4 Island / 4 Swamp / 4 Forest /
 * 3 Plains) plus the target, with {@code Serra Angel} as commander. The neutral
 * opponent (player 1) is the 19 basic lands with the same commander. The sweep
 * hand rig moves the target from player 0's library into its hand at the
 * start-game hook, so the {@code sweep} policy casts (or drops) it on the first
 * turn it is legal, and the report shows exactly that one card interacting.
 *
 * <p>The Rust {@code forge-live} engine replays the same fixture
 * (seed, decks, policy, target) and must reproduce the identical canonical
 * state string and outcome for every step.
 *
 * <p>Usage (from anywhere, with an absolute {@code --res-dir}):
 * <pre>{@code
 * java forge.baseline.parity.SweepReportGenerator \
 *     --target "Lightning Bolt" --seed 40101 \
 *     --out-dir /home/ming/Projects/forge-rs/fixtures/sweep \
 *     --res-dir /home/ming/Projects/forge/forge-gui/res
 * }</pre>
 *
 * <p>This is a manual tool: it is not a test class, so the GATE does not run
 * it. Exit codes: 0 on success, 1 on a run failure, 2 on usage errors.
 */
public final class SweepReportGenerator {

    /** The neutral commander shared by both sweep players. */
    private static final String COMMANDER = "Serra Angel";
    private static final long DEFAULT_TIMEOUT_MILLIS = 300_000;
    private static final int DEFAULT_AI_PROMPT_CAP = 120;

    private SweepReportGenerator() {
    }

    public static void main(String[] args) {
        String target = null;
        long seed = -1;
        Path outDir = null;
        Path resDir = null;
        long timeoutMillis = DEFAULT_TIMEOUT_MILLIS;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            String value;
            switch (arg) {
                case "--target" -> target = value(args, ++i, arg);
                case "--seed" -> seed = parseLong(value(args, ++i, arg));
                case "--out-dir" -> outDir = Path.of(value(args, ++i, arg));
                case "--res-dir" -> resDir = Path.of(value(args, ++i, arg));
                case "--timeout-seconds" -> timeoutMillis = parseLong(value(args, ++i, arg)) * 1000;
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
            if (target == null || target.isBlank()) {
                throw new ParityException("--target is required");
            }
            if (seed < 0) {
                throw new ParityException("--seed is required");
            }
            if (outDir == null) {
                throw new ParityException("--out-dir is required");
            }
            if (resDir == null) {
                throw new ParityException("--res-dir is required");
            }
            if (timeoutMillis <= 0) {
                throw new ParityException("--timeout-seconds must be > 0");
            }
        } catch (ParityException e) {
            System.err.println("usage error: " + e.getMessage());
            System.exit(2);
            return;
        }

        try {
            ParityReport report = generate(target, seed, outDir, resDir, timeoutMillis);
            System.out.println("wrote " + outDir
                    .resolve(String.format("sweep-%s-seed-%d", slug(target), seed)).resolve("report.txt")
                    + " (" + report.steps().size() + " steps) " + report.outcome());
        } catch (ParityException | IOException e) {
            System.err.println("sweep report generation failed: " + e.getMessage());
            if (e.getCause() != null) {
                System.err.println("caused by: " + e.getCause());
            }
            System.exit(1);
        } catch (RuntimeException e) {
            System.err.println("sweep report generation failed: " + e);
            e.printStackTrace();
            System.exit(1);
        }
    }

    /**
     * Generates the sweep fixture for one (target, seed) into {@code outDir}
     * and returns the produced report. Throws on any failure; the CLI
     * {@link #main} maps that to a non-zero exit code.
     */
    public static ParityReport generate(String target, long seed, Path outDir, Path resDir,
                                        long timeoutMillis) throws ParityException, IOException {
        Path cardsDir = resDir.resolve("cardsfolder");
        Map<String, Integer> commander = Map.of(COMMANDER, 1);

        // Player 0 (the target player): the 19 basic-land ramp + the target.
        Map<String, Integer> targetMain = basicLands();
        targetMain.merge(target, 1, Integer::sum);
        String targetDeckSpec = DckToDeckSpec.buildDeckspec(cardsDir, "Sweep Player", commander, targetMain);

        // Player 1 (the neutral opponent): the 19 basic-land ramp only.
        String opponentDeckSpec = DckToDeckSpec.buildDeckspec(cardsDir, "Neutral Opponent",
                commander, basicLands());

        String entryName = String.format("sweep-%s-seed-%d", slug(target), seed);
        Path entryDir = outDir.resolve(entryName);
        Files.createDirectories(entryDir);

        Files.writeString(entryDir.resolve("deck-0.deckspec"), targetDeckSpec);
        Files.writeString(entryDir.resolve("deck-1.deckspec"), opponentDeckSpec);

        StringBuilder input = new StringBuilder();
        input.append("seed=").append(seed).append('\n');
        input.append("policy=sweep\n");
        input.append("target=").append(target).append('\n');
        input.append("deck-0=deck-0.deckspec\n");
        input.append("deck-1=deck-1.deckspec\n");
        Files.writeString(entryDir.resolve("input.txt"), input.toString());

        ParityReport report = ParityRunner.run(new ParityOptions(
                seed, List.of(entryDir.resolve("deck-0.deckspec"), entryDir.resolve("deck-1.deckspec")),
                null, "sweep", true, resDir, timeoutMillis, false, DEFAULT_AI_PROMPT_CAP, target));
        Files.writeString(entryDir.resolve("report.txt"), report.serialize());
        return report;
    }

    /** The fixed 19 basic-land ramp shared by both sweep players. */
    private static Map<String, Integer> basicLands() {
        Map<String, Integer> lands = new HashMap<>();
        lands.put("Mountain", 4);
        lands.put("Island", 4);
        lands.put("Swamp", 4);
        lands.put("Forest", 4);
        lands.put("Plains", 3);
        return lands;
    }

    /** A file-safe slug for the fixture directory name. */
    private static String slug(String target) {
        return target.toLowerCase().replaceAll("\\s+", "_").replaceAll("[^a-z0-9_]", "");
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new ParityException("expected an integer, got: " + value);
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
                usage: SweepReportGenerator --target <card name> --seed <n>
                                            --out-dir <dir> --res-dir <res>
                """);
    }
}
