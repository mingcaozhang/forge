package forge.baseline.parity;

import org.testng.annotations.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies {@link SweepReportGenerator#generateBatch} generates multiple sweep
 * fixtures in a single JVM pass (reusing one {@code cardsfolder} index), writes
 * a manifest, and skips already-generated targets under {@code resume=true}.
 */
public class SweepReportGeneratorShould {

    @Test
    public void generatesBatchedFixturesWritesManifestAndResumes() throws Exception {
        Path resDir = Path.of("..", "forge-gui", "res").toAbsolutePath().normalize();
        Path outDir = Files.createTempDirectory("forge-sweep-batch-test");
        try {
            List<String> targets = List.of("Grizzly Bears", "Lightning Bolt");

            SweepReportGenerator.BatchSummary first = SweepReportGenerator.generateBatch(
                    targets, 49001L, outDir, resDir, 60_000L, 2, false);

            assertThat(first.total()).isEqualTo(2);
            assertThat(first.succeeded()).isEqualTo(2);
            assertThat(first.skipped()).isEqualTo(0);
            assertThat(first.failures()).isEmpty();

            assertThat(outDir.resolve("sweep-grizzly_bears-seed-49001").resolve("report.txt")).isRegularFile();
            assertThat(outDir.resolve("sweep-lightning_bolt-seed-49002").resolve("report.txt")).isRegularFile();
            assertThat(outDir.resolve("failures.txt")).doesNotExist();

            String manifest = Files.readString(outDir.resolve("manifest.txt"));
            assertThat(manifest).contains("count=2");
            assertThat(manifest).contains("entry=sweep-grizzly_bears-seed-49001");
            assertThat(manifest).contains("entry=sweep-lightning_bolt-seed-49002");

            // Re-running with resume=true must skip both existing fixtures.
            SweepReportGenerator.BatchSummary resumed = SweepReportGenerator.generateBatch(
                    targets, 49001L, outDir, resDir, 60_000L, 2, true);
            assertThat(resumed.total()).isEqualTo(2);
            assertThat(resumed.succeeded()).isEqualTo(0);
            assertThat(resumed.skipped()).isEqualTo(2);
            assertThat(resumed.failures()).isEmpty();
        } finally {
            try (var walk = Files.walk(outDir)) {
                for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }
}
