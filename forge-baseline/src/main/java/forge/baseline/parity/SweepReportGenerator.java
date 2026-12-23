package forge.baseline.parity;

import forge.baseline.parity.ParityRunner.ParityOptions;
import forge.baseline.parity.ParityRunner.ParityReport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The Java side of Phase 40.2.2 / 40.5.2: the uniform single-card sweep harness
 * generator. Supports both single-card generation ({@code --target}) and
 * batched multi-threaded sweeps ({@code --targets-file} or {@code --all-cards})
 * inside a single JVM, indexing {@code cardsfolder} once and reusing the
 * neutral opponent deck spec across all targets.
 *
 * <p>For each target card name and seed it synthesizes a deterministic
 * two-player Commander matchup, runs it headlessly through
 * {@link ParityRunner#run} with the {@code sweep} policy (and the hand rig)
 * and {@code fullState} enabled, and writes a self-contained fixture directory
 * ({@code deck-0.deckspec}, {@code deck-1.deckspec}, {@code input.txt}, and
 * {@code report.txt}).
 *
 * <p>Single-card usage:
 * <pre>{@code
 * java forge.baseline.parity.SweepReportGenerator \
 *     --target "Lightning Bolt" --seed 40101 \
 *     --out-dir /home/ming/Projects/forge-rs/fixtures/sweep \
 *     --res-dir /home/ming/Projects/forge/forge-gui/res
 * }</pre>
 *
 * <p>Batched usage:
 * <pre>{@code
 * java forge.baseline.parity.SweepReportGenerator \
 *     --all-cards --offset 0 --limit 500 --seed 50000 --threads 4 --resume \
 *     --out-dir /home/ming/Projects/forge-rs/fixtures/sweep-batch \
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

    /** Summary of one batched sweep run. */
    public record BatchSummary(int total, int succeeded, int skipped, List<String> failures) {
    }

    public static void main(String[] args) {
        String target = null;
        Path targetsFile = null;
        boolean allCards = false;
        long seed = -1;
        int offset = 0;
        int limit = Integer.MAX_VALUE;
        int threads = 1;
        boolean resume = false;
        Path outDir = null;
        Path resDir = null;
        long timeoutMillis = DEFAULT_TIMEOUT_MILLIS;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--target" -> target = value(args, ++i, arg);
                case "--targets-file" -> targetsFile = Path.of(value(args, ++i, arg));
                case "--all-cards" -> allCards = true;
                case "--seed" -> seed = parseLong(value(args, ++i, arg));
                case "--offset" -> offset = (int) parseLong(value(args, ++i, arg));
                case "--limit" -> limit = (int) parseLong(value(args, ++i, arg));
                case "--threads" -> threads = (int) parseLong(value(args, ++i, arg));
                case "--resume" -> resume = true;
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

        int modes = (target != null ? 1 : 0) + (targetsFile != null ? 1 : 0) + (allCards ? 1 : 0);
        try {
            if (modes != 1) {
                throw new ParityException("specify exactly one of --target, --targets-file, or --all-cards");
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
            if (threads <= 0) {
                throw new ParityException("--threads must be >= 1");
            }
            if (offset < 0 || limit <= 0) {
                throw new ParityException("--offset must be >= 0 and --limit must be >= 1");
            }
        } catch (ParityException e) {
            System.err.println("usage error: " + e.getMessage());
            System.exit(2);
            return;
        }

        try {
            if (target != null) {
                ParityReport report = generate(target, seed, outDir, resDir, timeoutMillis);
                System.out.println("wrote " + outDir
                        .resolve(entryDirName(target, seed)).resolve("report.txt")
                        + " (" + report.steps().size() + " steps) " + report.outcome());
            } else {
                List<String> targets = allCards
                        ? listAllCardNames(resDir.resolve("cardsfolder"))
                        : readTargetsFile(targetsFile);
                List<String> slice = sliceTargets(targets, offset, limit);
                BatchSummary summary = generateBatch(slice, seed + offset, outDir, resDir,
                        timeoutMillis, threads, resume);
                System.out.printf("sweep batch finished: total=%d succeeded=%d skipped=%d failed=%d%n",
                        summary.total(), summary.succeeded(), summary.skipped(), summary.failures().size());
                if (!summary.failures().isEmpty()) {
                    System.exit(1);
                }
            }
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
        Map<String, Path> cardScripts = DckToDeckSpec.indexCardScripts(cardsDir);
        Map<String, Integer> commander = Map.of(COMMANDER, 1);
        String opponentDeckSpec = DckToDeckSpec.buildDeckspec(cardScripts, "Neutral Opponent",
                commander, basicLands());
        return generateWithIndex(target, seed, outDir, resDir, timeoutMillis,
                cardScripts, commander, opponentDeckSpec);
    }

    /**
     * Runs a batched sweep for {@code targets} inside one JVM, indexing
     * {@code cardsfolder} once and running up to {@code threads} matches in
     * parallel. Target {@code i} receives seed {@code baseSeed + i}. Writes
     * {@code manifest.txt} (and {@code failures.txt} when non-empty) in
     * {@code outDir}.
     */
    public static BatchSummary generateBatch(List<String> targets, long baseSeed, Path outDir,
                                             Path resDir, long timeoutMillis, int threads,
                                             boolean resume) throws IOException {
        Files.createDirectories(outDir);
        Path cardsDir = resDir.resolve("cardsfolder");
        Map<String, Path> cardScripts = DckToDeckSpec.indexCardScripts(cardsDir);
        Map<String, Integer> commander = Map.of(COMMANDER, 1);
        String opponentDeckSpec = DckToDeckSpec.buildDeckspec(cardScripts, "Neutral Opponent",
                commander, basicLands());

        if (targets.isEmpty()) {
            writeManifest(outDir, List.of());
            return new BatchSummary(0, 0, 0, List.of());
        }

        // Warm StaticData once on the calling thread before fanning out workers.
        // Run the first non-skipped target serially when threads > 1 to guarantee
        // one-time static initialization finishes cleanly without contention.
        record WorkItem(int index, String target, long seed) {
        }
        record WorkOutcome(int index, String manifestLine, boolean skipped, String failure) {
        }

        List<WorkItem> items = new ArrayList<>(targets.size());
        for (int i = 0; i < targets.size(); i++) {
            items.add(new WorkItem(i, targets.get(i), baseSeed + i));
        }

        AtomicInteger done = new AtomicInteger(0);
        int total = items.size();

        List<Callable<WorkOutcome>> tasks = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            final WorkItem item = items.get(i);
            tasks.add(() -> {
                String entryName = entryDirName(item.target(), item.seed());
                Path reportPath = outDir.resolve(entryName).resolve("report.txt");
                if (resume && Files.isRegularFile(reportPath)) {
                    int n = done.incrementAndGet();
                    if (n % 100 == 0 || n == total) {
                        System.out.printf("[%d/%d] skipped (resume) %s%n", n, total, entryName);
                    }
                    return new WorkOutcome(item.index(),
                            String.format("entry=%s seed=%d target=%s", entryName, item.seed(), item.target()),
                            true, null);
                }
                try {
                    ParityReport report = generateWithIndex(item.target(), item.seed(), outDir, resDir,
                            timeoutMillis, cardScripts, commander, opponentDeckSpec);
                    int n = done.incrementAndGet();
                    if (n % 25 == 0 || n == total) {
                        System.out.printf("[%d/%d] wrote %s (%d steps)%n",
                                n, total, entryName, report.steps().size());
                    }
                    return new WorkOutcome(item.index(),
                            String.format("entry=%s seed=%d steps=%d target=%s",
                                    entryName, item.seed(), report.steps().size(), item.target()),
                            false, null);
                } catch (Throwable t) {
                    done.incrementAndGet();
                    String msg = item.target() + " (seed=" + item.seed() + "): " + t.getMessage();
                    return new WorkOutcome(item.index(), null, false, msg);
                }
            });
        }

        List<WorkOutcome> outcomes = new ArrayList<>(total);
        if (threads == 1) {
            for (Callable<WorkOutcome> task : tasks) {
                try {
                    outcomes.add(task.call());
                } catch (Exception e) {
                    throw new ParityException("unexpected sweep worker failure: " + e.getMessage(), e);
                }
            }
        } else {
            // Execute item 0 serially first to bootstrap StaticData cleanly.
            try {
                outcomes.add(tasks.get(0).call());
            } catch (Exception e) {
                throw new ParityException("unexpected sweep bootstrap failure: " + e.getMessage(), e);
            }
            if (total > 1) {
                ExecutorService pool = Executors.newFixedThreadPool(threads);
                try {
                    List<Future<WorkOutcome>> futures = new ArrayList<>(total - 1);
                    for (int i = 1; i < total; i++) {
                        futures.add(pool.submit(tasks.get(i)));
                    }
                    for (Future<WorkOutcome> future : futures) {
                        try {
                            outcomes.add(future.get());
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new ParityException("sweep batch interrupted", e);
                        } catch (ExecutionException e) {
                            throw new ParityException("unexpected sweep worker failure: " + e.getCause(), e.getCause());
                        }
                    }
                } finally {
                    pool.shutdownNow();
                }
            }
        }

        outcomes.sort(Comparator.comparingInt(WorkOutcome::index));
        List<String> manifestEntries = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        int succeeded = 0;
        int skipped = 0;
        for (WorkOutcome o : outcomes) {
            if (o.failure() != null) {
                failures.add(o.failure());
            } else {
                manifestEntries.add(o.manifestLine());
                if (o.skipped()) {
                    skipped++;
                } else {
                    succeeded++;
                }
            }
        }
        writeManifest(outDir, manifestEntries);
        Path failuresPath = outDir.resolve("failures.txt");
        if (!failures.isEmpty()) {
            Files.writeString(failuresPath, String.join("\n", failures) + "\n");
        } else {
            Files.deleteIfExists(failuresPath);
        }
        return new BatchSummary(total, succeeded, skipped, Collections.unmodifiableList(failures));
    }

    private static ParityReport generateWithIndex(String target, long seed, Path outDir, Path resDir,
                                                  long timeoutMillis, Map<String, Path> cardScripts,
                                                  Map<String, Integer> commander,
                                                  String opponentDeckSpec) throws ParityException, IOException {
        Map<String, Integer> targetMain = basicLands();
        targetMain.merge(target, 1, Integer::sum);
        String targetDeckSpec = DckToDeckSpec.buildDeckspec(cardScripts, "Sweep Player", commander, targetMain);

        String entryName = entryDirName(target, seed);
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

    static List<String> listAllCardNames(Path cardsDir) throws IOException {
        List<String> names = new ArrayList<>(DckToDeckSpec.indexCardScripts(cardsDir).keySet());
        names.sort(String.CASE_INSENSITIVE_ORDER);
        return names;
    }

    static List<String> readTargetsFile(Path targetsFile) throws IOException {
        List<String> names = new ArrayList<>();
        for (String raw : Files.readAllLines(targetsFile)) {
            String line = raw.trim();
            if (!line.isEmpty() && !line.startsWith("#")) {
                names.add(line);
            }
        }
        return names;
    }

    static List<String> sliceTargets(List<String> all, int offset, int limit) {
        if (offset >= all.size()) {
            return List.of();
        }
        int end = (int) Math.min((long) all.size(), (long) offset + limit);
        return all.subList(offset, end);
    }

    private static void writeManifest(Path outDir, List<String> entries) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("# forge-baseline sweep manifest\n");
        sb.append("version=1\n");
        sb.append("count=").append(entries.size()).append('\n');
        for (String line : entries) {
            sb.append(line).append('\n');
        }
        Files.writeString(outDir.resolve("manifest.txt"), sb.toString());
    }

    static String entryDirName(String target, long seed) {
        return String.format("sweep-%s-seed-%d", slug(target), seed);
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
                usage:
                  Single card:
                    SweepReportGenerator --target <card name> --seed <n>
                                         --out-dir <dir> --res-dir <res>
                  Batched sweep:
                    SweepReportGenerator (--targets-file <file> | --all-cards)
                                         --seed <base-seed> --out-dir <dir> --res-dir <res>
                                         [--offset <n>] [--limit <n>] [--threads <n>] [--resume]
                """);
    }
}
