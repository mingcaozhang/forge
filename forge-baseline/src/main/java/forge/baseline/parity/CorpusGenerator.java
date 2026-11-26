package forge.baseline.parity;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import forge.LobbyPlayer;
import forge.ai.LobbyPlayerAi;
import forge.baseline.engine.ScriptedLobbyPlayer;
import forge.baseline.golden.GoldenTrace;
import forge.baseline.trajectory.ActionPolicy;
import forge.baseline.trajectory.BaselineBatchRunner;
import forge.deck.Deck;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class CorpusGenerator {

    private static final List<String> DEFAULT_POLICY_MIX = List.of("fixed", "pass");
    private static final long DEFAULT_TIMEOUT_MILLIS = 300_000;

    private CorpusGenerator() {
    }

    public static void main(String[] args) {
        Integer count = null;
        Long seedStart = null;
        List<Path> deckSpecs = new ArrayList<>();
        Path outDir = null;
        List<String> policyMix = new ArrayList<>(DEFAULT_POLICY_MIX);
        int parallelism = 1;
        long timeoutMillis = DEFAULT_TIMEOUT_MILLIS;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            String value;
            switch (arg) {
                case "--count" -> count = parseInt(value(args, ++i, arg));
                case "--seed-start" -> seedStart = parseLong(value(args, ++i, arg));
                case "--deck" -> deckSpecs.add(Path.of(value(args, ++i, arg)));
                case "--out-dir" -> outDir = Path.of(value(args, ++i, arg));
                case "--policy-mix" -> {
                    policyMix.clear();
                    for (String policy : value(args, ++i, arg).split(",")) {
                        policyMix.add(policy.strip());
                    }
                }
                case "--parallelism" -> parallelism = parseInt(value(args, ++i, arg));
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
            if (count == null || count < 1) {
                throw new ParityException("--count must be >= 1");
            }
            if (seedStart == null) {
                throw new ParityException("--seed-start is required");
            }
            if (deckSpecs.size() < 2) {
                throw new ParityException("at least two --deck specs are required (one per player)");
            }
            if (outDir == null) {
                throw new ParityException("--out-dir is required");
            }
            if (parallelism < 1) {
                throw new ParityException("--parallelism must be >= 1");
            }
            if (timeoutMillis <= 0) {
                throw new ParityException("--timeout-seconds must be > 0");
            }
            if (policyMix.isEmpty()) {
                throw new ParityException("--policy-mix must name at least one policy");
            }
            for (String policy : policyMix) {
                ParityPolicies.byName(policy);
            }
        } catch (ParityException e) {
            System.err.println("usage error: " + e.getMessage());
            System.exit(2);
            return;
        }

        Path shardRoot;
        try {
            shardRoot = Files.createTempDirectory(Path.of("/tmp/opencode"), "forge-corpus-");
        } catch (IOException e) {
            System.err.println("cannot create the corpus scratch dir: " + e.getMessage());
            System.exit(1);
            return;
        }

        try {
            Files.createDirectories(outDir);
            Map<Integer, ParityRunner.ParityReport> reports = generateReports(
                    count, seedStart, deckSpecs, policyMix, parallelism, timeoutMillis, shardRoot);
            writeEntries(outDir, count, seedStart, deckSpecs, policyMix, reports);
            writeManifest(outDir, count, seedStart, policyMix, reports);
        } catch (ParityException | IOException e) {
            System.err.println("corpus generation failed: " + e.getMessage());
            if (e.getCause() != null) {
                System.err.println("caused by: " + e.getCause());
            }
            System.exit(1);
        } catch (RuntimeException e) {
            System.err.println("corpus generation failed: " + e);
            e.printStackTrace();
            System.exit(1);
        } finally {
            deleteRecursively(shardRoot);
        }
    }

    private static Map<Integer, ParityRunner.ParityReport> generateReports(
            int count,
            long seedStart,
            List<Path> deckSpecs,
            List<String> policyMix,
            int parallelism,
            long timeoutMillis,
            Path shardRoot) throws IOException {
        Map<String, List<Integer>> groups = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            String policy = policyMix.get(i % policyMix.size());
            groups.computeIfAbsent(policy, k -> new ArrayList<>()).add(i);
        }

        Map<Integer, ParityRunner.ParityReport> reports = new HashMap<>();
        for (Map.Entry<String, List<Integer>> group : groups.entrySet()) {
            String policy = group.getKey();
            List<Integer> indexes = group.getValue();
            Path shardDir = shardRoot.resolve(policy);
            ActionPolicy actionPolicy = ParityPolicies.byName(policy);
            BaselineBatchRunner.BatchResult result = BaselineBatchRunner.run(
                    i -> specFor(indexes.get(i), seedStart, deckSpecs),
                    indexes.size(),
                    parallelism,
                    actionPolicy,
                    shardDir,
                    timeoutMillis);

            for (int local = 0; local < indexes.size(); local++) {
                int matchIndex = indexes.get(local);
                long seed = seedStart + matchIndex;
                BaselineBatchRunner.MatchResult match = result.matches().get(local);
                if (!match.completed() || match.failure() != null) {
                    throw new ParityException("match " + matchIndex + " (seed " + seed + ") did not complete: "
                            + match.failure());
                }
                Path shard = shardDir.resolve(String.format("match-%04d-seed-%d.jsonl", local, seed));
                reports.put(matchIndex, reportFromShard(shard, seed));
            }
        }
        return reports;
    }

    private static BaselineBatchRunner.MatchSpec specFor(int matchIndex, long seedStart, List<Path> deckSpecs) {
        long seed = seedStart + matchIndex;
        List<Deck> decks = new ArrayList<>();
        List<LobbyPlayer> players = new ArrayList<>();
        for (int i = 0; i < deckSpecs.size(); i++) {
            ParityDeckSpec.Parsed parsed = ParityDeckSpec.load(deckSpecs.get(i), "Player" + (i + 1));
            decks.add(parsed.deck());
            players.add(i == 0
                    ? new ScriptedLobbyPlayer(parsed.name())
                    : new LobbyPlayerAi(parsed.name(), null));
        }
        return new BaselineBatchRunner.MatchSpec(seed, decks, players);
    }

    private static ParityRunner.ParityReport reportFromShard(Path shard, long expectedSeed) throws IOException {
        List<JsonObject> lines = new ArrayList<>();
        for (String line : Files.readAllLines(shard, StandardCharsets.UTF_8)) {
            if (!line.isBlank()) {
                lines.add(JsonParser.parseString(line).getAsJsonObject());
            }
        }
        if (lines.size() < 3) {
            throw new ParityException("shard " + shard + " contains no decisions");
        }

        JsonObject header = lines.get(0);
        requireType(header, "header", shard);
        long seed = header.get("seed").getAsLong();
        if (seed != expectedSeed) {
            throw new ParityException("shard " + shard + " has seed " + seed + ", expected " + expectedSeed);
        }

        List<ParityRunner.ParityStep> steps = new ArrayList<>();
        for (int i = 1; i < lines.size() - 1; i++) {
            JsonObject line = lines.get(i);
            requireType(line, "decision", shard);
            JsonObject state = line.getAsJsonObject("state");
            JsonElement hash = state == null ? null : state.get("hash");
            if (hash == null || hash.isJsonNull()) {
                throw new ParityException("decision " + (i - 1) + " in " + shard + " has no state hash");
            }
            steps.add(new ParityRunner.ParityStep(actionToken(line.getAsJsonObject("action")), hash.getAsString(), null));
        }

        JsonObject outcome = lines.get(lines.size() - 1);
        requireType(outcome, "outcome", shard);
        return new ParityRunner.ParityReport(GoldenTrace.VERSION, seed, steps, outcomeLine(outcome));
    }

    private static String actionToken(JsonObject action) {
        if (action == null) {
            throw new ParityException("shard decision has no action");
        }
        JsonElement type = action.get("type");
        if (type == null || type.isJsonNull()) {
            throw new ParityException("shard action has no type");
        }
        switch (type.getAsString()) {
            case "SelectCard": {
                JsonElement card = action.get("card");
                if (card == null || card.isJsonNull()) {
                    throw new ParityException("SelectCard shard action has no card id");
                }
                return "CARD:" + card.getAsInt();
            }
            case "Ok":
                return "OK";
            case "Cancel":
                return "CANCEL";
            case "Concede":
                return "CONCEDE";
            default:
                throw new ParityException("cannot map shard action type " + type.getAsString()
                        + " to a golden-trace token yet");
        }
    }

    private static String outcomeLine(JsonObject outcome) {
        JsonElement completed = outcome.get("completed");
        if (completed == null || !completed.getAsBoolean()) {
            throw new ParityException("the shard outcome was not completed");
        }
        JsonElement failure = outcome.get("failure");
        if (failure != null && !failure.isJsonNull()) {
            throw new ParityException("the shard outcome records a game-thread failure: " + failure.getAsString());
        }
        int turns = outcome.get("turns").getAsInt();
        String reason = "None";
        JsonElement winCondition = outcome.get("winCondition");
        if (winCondition != null && !winCondition.isJsonNull()) {
            reason = winCondition.getAsString();
        }

        JsonArray playerElements = outcome.getAsJsonArray("players");
        if (playerElements == null) {
            throw new ParityException("the shard outcome has no players");
        }
        List<JsonObject> players = new ArrayList<>();
        for (JsonElement element : playerElements) {
            players.add(element.getAsJsonObject());
        }
        players.sort(Comparator.comparing(p -> p.get("name").getAsString()));

        StringBuilder sb = new StringBuilder("turns=").append(turns).append(";reason=").append(reason);
        for (JsonObject player : players) {
            String name = player.get("name").getAsString();
            boolean won = player.get("won").getAsBoolean();
            JsonElement loss = player.get("loss");
            if (won) {
                sb.append(';').append(name).append("=Win");
            } else {
                if (loss == null || loss.isJsonNull()) {
                    throw new ParityException("outcome player " + name + " has no loss reason");
                }
                sb.append(';').append(name).append("=Loss(").append(loss.getAsString()).append(')');
            }
        }
        return sb.toString();
    }

    private static void writeEntries(
            Path outDir,
            int count,
            long seedStart,
            List<Path> deckSpecs,
            List<String> policyMix,
            Map<Integer, ParityRunner.ParityReport> reports) throws IOException {
        for (int i = 0; i < count; i++) {
            String policy = policyMix.get(i % policyMix.size());
            long seed = seedStart + i;
            String entryName = String.format("match-%04d-seed-%d-policy-%s", i, seed, policy);
            Path entryDir = outDir.resolve(entryName);
            Files.createDirectories(entryDir);

            for (int d = 0; d < deckSpecs.size(); d++) {
                Files.copy(deckSpecs.get(d), entryDir.resolve(String.format("deck-%d.deckspec", d)),
                        StandardCopyOption.REPLACE_EXISTING);
            }

            StringBuilder input = new StringBuilder();
            input.append("seed=").append(seed).append('\n');
            input.append("policy=").append(policy).append('\n');
            for (int d = 0; d < deckSpecs.size(); d++) {
                input.append(String.format("deck-%d=deck-%d.deckspec\n", d, d));
            }
            Files.writeString(entryDir.resolve("input.txt"), input.toString());

            ParityRunner.ParityReport report = reports.get(i);
            Files.writeString(entryDir.resolve("report.txt"), report.serialize());
            System.out.println("wrote " + entryDir.resolve("report.txt") + " (" + report.steps().size() + " steps)");
        }
    }

    private static void writeManifest(
            Path outDir,
            int count,
            long seedStart,
            List<String> policyMix,
            Map<Integer, ParityRunner.ParityReport> reports) throws IOException {
        StringBuilder manifest = new StringBuilder();
        manifest.append("# forge-baseline corpus manifest\n");
        manifest.append("version=1\n");
        manifest.append("count=").append(count).append('\n');
        manifest.append("seed-start=").append(seedStart).append('\n');
        manifest.append("policy-mix=").append(String.join(",", policyMix)).append('\n');
        for (int i = 0; i < count; i++) {
            String policy = policyMix.get(i % policyMix.size());
            long seed = seedStart + i;
            String entryName = String.format("match-%04d-seed-%d-policy-%s", i, seed, policy);
            manifest.append(String.format("entry=%s seed=%d policy=%s steps=%d%n",
                    entryName, seed, policy, reports.get(i).steps().size()));
        }
        Files.writeString(outDir.resolve("manifest.txt"), manifest.toString());
        System.out.println("wrote " + outDir.resolve("manifest.txt"));
    }

    private static void requireType(JsonObject line, String expected, Path shard) {
        JsonElement type = line.get("type");
        if (type == null || !expected.equals(type.getAsString())) {
            throw new ParityException("unexpected shard line type in " + shard
                    + ": expected " + expected + ", got " + (type == null ? null : type.getAsString()));
        }
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (var paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.delete(path);
                } catch (IOException e) {
                    throw new UncheckedIOException("cannot delete " + path, e);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("cannot walk " + dir, e);
        }
    }

    private static String value(String[] args, int index, String option) {
        if (index >= args.length) {
            throw new ParityException(option + " needs a value");
        }
        return args[index];
    }

    private static int parseInt(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new ParityException("not an integer: " + value);
        }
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
                usage: CorpusGenerator --count <n> --seed-start <long>
                                       --deck <file> --deck <file> ...
                                       --out-dir <dir>
                                       [--policy-mix fixed,pass]
                                       [--parallelism <n>] [--timeout-seconds <n>]

                Generates a committed parity corpus: one directory per seeded AI-vs-AI match
                under <dir>, containing the deck specs, input.txt, and the Java parity report.""");
    }
}
