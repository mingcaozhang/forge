package forge.baseline.parity;

import forge.baseline.parity.ParityRunner.ParityOptions;
import forge.baseline.parity.ParityRunner.ParityReport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * The Java side of Phase 40.0: the real-deck full-state parity oracle
 * generator. For each (real-deck pair, seed, policy) combination it runs a
 * headless Commander match through {@link ParityRunner#run} with
 * {@code fullState} enabled and commits a self-contained fixture directory
 * (the two deck specs, an {@code input.txt}, and a full-state {@code
 * report.txt}) plus a {@code manifest.txt} index.
 *
 * <p>Unlike the {@link CorpusGenerator} output (which records only the state
 * hash per step), every step line here also carries the full canonical state
 * string. That is what the Rust {@code forge-live} engine is checked against
 * for Phase 40: same (seed, decks, policy) in, the identical canonical string
 * and outcome out. The deck pairs are real Commander decks (inline card
 * scripts), so this exercises the full card database, not the golden rig.
 *
 * <p>Usage (from anywhere, with an absolute {@code --res-dir}):
 * <pre>{@code
 * java forge.baseline.parity.LiveReportGenerator \
 *     --pair <deck0.deckspec> <deck1.deckspec> \
 *     --seed 40001 --seed 40002 --seed 40003 \
 *     --policy fixed --policy pass \
 *     --out-dir /home/ming/Projects/forge-rs/fixtures/live \
 *     --res-dir /home/ming/Projects/forge/forge-gui/res
 * }</pre>
 *
 * <p>This is a manual tool: it is not a test class, so the GATE does not run
 * it. Exit codes: 0 on success, 1 on a run failure, 2 on usage errors.
 */
public final class LiveReportGenerator {

    private static final List<String> DEFAULT_POLICIES = List.of("fixed", "pass");
    private static final long DEFAULT_TIMEOUT_MILLIS = 300_000;
    private static final int DEFAULT_AI_PROMPT_CAP = 120;

    private LiveReportGenerator() {
    }

    public static void main(String[] args) {
        List<List<Path>> pairs = new ArrayList<>();
        List<Long> seeds = new ArrayList<>();
        List<String> policies = new ArrayList<>();
        Path outDir = null;
        Path resDir = null;
        long timeoutMillis = DEFAULT_TIMEOUT_MILLIS;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            String value;
            switch (arg) {
                case "--pair" -> {
                    Path deck0 = Path.of(value(args, ++i, arg));
                    Path deck1 = Path.of(value(args, ++i, arg));
                    pairs.add(List.of(deck0, deck1));
                }
                case "--seed" -> seeds.add(parseLong(value(args, ++i, arg)));
                case "--policy" -> policies.add(value(args, ++i, arg));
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

        if (policies.isEmpty()) {
            policies.addAll(DEFAULT_POLICIES);
        }

        try {
            if (pairs.isEmpty()) {
                throw new ParityException("at least one --pair is required");
            }
            for (List<Path> pair : pairs) {
                if (pair.size() < 2) {
                    throw new ParityException("every --pair needs exactly two deck specs");
                }
            }
            if (seeds.isEmpty()) {
                throw new ParityException("at least one --seed is required");
            }
            if (outDir == null) {
                throw new ParityException("--out-dir is required");
            }
            if (policies.isEmpty()) {
                throw new ParityException("--policy must name at least one policy");
            }
            if (timeoutMillis <= 0) {
                throw new ParityException("--timeout-seconds must be > 0");
            }
            for (String policy : policies) {
                ParityPolicies.byName(policy);
            }
        } catch (ParityException e) {
            System.err.println("usage error: " + e.getMessage());
            System.exit(2);
            return;
        }

        int count = pairs.size() * seeds.size() * policies.size();
        StringBuilder manifest = new StringBuilder();
        manifest.append("# forge-baseline live oracle manifest\n");
        manifest.append("version=1\n");
        manifest.append("count=").append(count).append('\n');
        manifest.append("policy-mix=").append(String.join(",", policies)).append('\n');

        int index = 0;
        try {
            Files.createDirectories(outDir);
            for (int pairIndex = 0; pairIndex < pairs.size(); pairIndex++) {
                List<Path> pair = pairs.get(pairIndex);
                for (long seed : seeds) {
                    for (String policy : policies) {
                        String entryName = String.format("match-%04d-seed-%d-policy-%s", index, seed, policy);
                        Path entryDir = outDir.resolve(entryName);
                        Files.createDirectories(entryDir);

                        for (int d = 0; d < pair.size(); d++) {
                            Files.copy(pair.get(d), entryDir.resolve(String.format("deck-%d.deckspec", d)),
                                    StandardCopyOption.REPLACE_EXISTING);
                        }

                        StringBuilder input = new StringBuilder();
                        input.append("seed=").append(seed).append('\n');
                        input.append("policy=").append(policy).append('\n');
                        for (int d = 0; d < pair.size(); d++) {
                            input.append(String.format("deck-%d=deck-%d.deckspec\n", d, d));
                        }
                        Files.writeString(entryDir.resolve("input.txt"), input.toString());

                        ParityReport report = ParityRunner.run(new ParityOptions(
                                seed, pair, null, policy, true, resDir, timeoutMillis, false,
                                DEFAULT_AI_PROMPT_CAP, null));
                        Files.writeString(entryDir.resolve("report.txt"), report.serialize());
                        System.out.println("wrote " + entryDir.resolve("report.txt")
                                + " (" + report.steps().size() + " steps) " + report.outcome());
                        manifest.append(String.format("entry=%s seed=%d policy=%s steps=%d%n",
                                entryName, seed, policy, report.steps().size()));
                        index++;
                    }
                }
            }
            Files.writeString(outDir.resolve("manifest.txt"), manifest.toString());
            System.out.println("wrote " + outDir.resolve("manifest.txt"));
        } catch (ParityException | IOException e) {
            System.err.println("live report generation failed: " + e.getMessage());
            if (e.getCause() != null) {
                System.err.println("caused by: " + e.getCause());
            }
            System.exit(1);
        } catch (RuntimeException e) {
            System.err.println("live report generation failed: " + e);
            e.printStackTrace();
            System.exit(1);
        }
    }

    private static String value(String[] args, int index, String option) {
        if (index >= args.length) {
            throw new ParityException(option + " needs a value");
        }
        return args[index];
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new ParityException("not a number: " + value);
        }
    }

    private static void printUsage() {
        System.out.println("""
                usage: LiveReportGenerator
                        --pair <deck0.deckspec> <deck1.deckspec> [...]
                        --seed <long> [...]
                        --out-dir <dir>
                        [--policy <fixed|pass> ...]
                        [--res-dir <dir>] [--timeout-seconds <n>]

                Generates the committed real-deck full-state parity oracle: one
                directory per (pair, seed, policy) under <dir>, each holding the
                two deck specs, input.txt, and a full-state report.txt (every step
                line carries the canonical state string, not just its hash), plus
                a manifest.txt index. This is what the Rust forge-live engine is
                checked against for Phase 40.""");
    }
}
