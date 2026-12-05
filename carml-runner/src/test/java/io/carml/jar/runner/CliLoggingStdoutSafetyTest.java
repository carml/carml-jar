package io.carml.jar.runner;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.Rio;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end guard that runs the {@code map} command in a forked JVM at {@code -v} verbosity and
 * verifies that log lines never contaminate the RDF written to {@code System.out}. A real
 * subprocess is required because a log4j2 Console appender binds to the {@code System.out} /
 * {@code System.err} file descriptor captured when the logging context initializes; an in-process
 * {@code System.setOut} capture would observe the RDF but not the log lines, passing even against a
 * broken stdout-routing configuration.
 */
class CliLoggingStdoutSafetyTest {

  @TempDir
  private Path tempDir;

  @Test
  void mapCommandAtVerbose_keepsStdoutRdfCleanAndRoutesLogsToStderr() throws Exception {
    // A log4j2-test.xml on the classpath takes precedence over log4j2.xml at auto-configuration
    // time, so the forked JVM would silently validate a different logging configuration than the
    // one production ships. Fail loudly if one is ever introduced.
    assertThat(getClass().getClassLoader()
        .getResource("log4j2-test.xml"))
        .as("no log4j2-test.xml may shadow the packaged log4j2.xml the forked JVM loads")
        .isNull();

    var testRootPath = Paths.get("carml-map-command");

    var mapping = TestApplication.getTestSourcePath(testRootPath)
        .resolve("mapping/mapping.rml.ttl")
        .toAbsolutePath()
        .toString();
    var sourceDir = TestApplication.getTestSourcePath(testRootPath)
        .resolve("source")
        .toAbsolutePath()
        .toString();
    var command = List.of(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java", "-cp",
        System.getProperty("java.class.path"), TestCliMain.class.getName(), "map", "-v", "-m", mapping, "-rsl",
        sourceDir);

    var outFile = tempDir.resolve("stdout.txt");
    var errFile = tempDir.resolve("stderr.txt");
    var process = new ProcessBuilder(command).redirectOutput(outFile.toFile())
        .redirectError(errFile.toFile())
        .start();

    assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("forked map command must finish within the timeout")
        .isTrue();
    assertThat(process.exitValue()).as("forked map command must exit successfully")
        .isZero();

    var stdout = Files.readString(outFile, StandardCharsets.UTF_8);
    var stderr = Files.readString(errFile, StandardCharsets.UTF_8);

    // N-Quads lines start with '<' or '_:', never an ISO8601 date: a log prefix on stdout is
    // corruption.
    assertThat(stdout.lines()).as("stdout must carry no log lines")
        .noneMatch(line -> line.matches("^\\d{4}-\\d{2}-\\d{2}.*"));

    // stdout must be pure, parseable RDF: exactly the two rdf:type triples the mapping yields.
    try (var reader = new StringReader(stdout)) {
      var model = Rio.parse(reader, "", RDFFormat.NQUADS);
      assertThat(model).as("stdout must be valid N-Quads with exactly two statements")
          .hasSize(2);
    }

    // At -v the io.carml logger emits INFO events; they must land on stderr, away from the RDF.
    assertThat(stderr).as("stderr must carry the -v INFO log lines")
        .contains("INFO");
  }
}
