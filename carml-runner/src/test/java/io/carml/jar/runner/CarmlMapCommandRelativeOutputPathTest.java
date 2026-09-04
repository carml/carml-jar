package io.carml.jar.runner;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Covers the {@code -o output.nt} form the README documents: an output path with no directory
 * component, whose parent is {@code null}. A forked JVM is required because a bare name resolves
 * against the working directory, and only a subprocess can be given one.
 */
class CarmlMapCommandRelativeOutputPathTest {

  @TempDir
  private Path tempDir;

  @Test
  @DisplayName("-o with a bare filename writes into the working directory")
  void mapCommand_writesTheOutput_whenTheOutputPathHasNoDirectoryComponent() throws Exception {
    var testRootPath = Paths.get("carml-map-command");
    var mapping = TestApplication.getTestSourcePath(testRootPath)
        .resolve("mapping/mapping.rml.ttl")
        .toAbsolutePath()
        .toString();
    var sourceDir = TestApplication.getTestSourcePath(testRootPath)
        .resolve("source")
        .toAbsolutePath()
        .toString();

    // The flag is what the README tells a -cp launcher to pass; the shaded jar carries it in its
    // manifest instead.
    var command = List.of(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java",
        "--add-opens=java.base/java.nio=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"),
        TestCliMain.class.getName(), "map", "-m", mapping, "-rsl", sourceDir, "-F", "nt", "-o", "output.nt");

    var errFile = tempDir.resolve("stderr.txt");
    var process = new ProcessBuilder(command).directory(tempDir.toFile())
        .redirectOutput(tempDir.resolve("stdout.txt")
            .toFile())
        .redirectError(errFile.toFile())
        .start();

    assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("forked map command must finish within the timeout")
        .isTrue();

    var stderr = Files.readString(errFile, StandardCharsets.UTF_8);
    assertThat(process.exitValue()).as("a bare output filename must not fail the run.%nstderr: %s", stderr)
        .isZero();

    var output = tempDir.resolve("output.nt");
    assertThat(output).as("the output must land in the working directory")
        .exists();
    assertThat(Files.readString(output, StandardCharsets.UTF_8)).contains("http://example.org/Bus");
  }
}
