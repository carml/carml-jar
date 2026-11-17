package io.carml.jar.runner;

import static io.carml.jar.runner.TestApplication.getStringForPath;
import static io.carml.jar.runner.TestApplication.getTestSourcePath;
import static org.assertj.core.api.Assertions.assertThat;

import io.carml.jar.runner.input.Rdf4jModelLoader;
import io.carml.jar.runner.option.LoggingOptions;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

class CarmlPlanCommandTest {

  private static final Path TEST_PATH = getTestSourcePath(Paths.get("carml-plan-command"));

  private CommandLine commandLine;

  private ByteArrayOutputStream outContent;

  private ByteArrayOutputStream errContent;

  private final PrintStream originalOut = System.out;

  private final PrintStream originalErr = System.err;

  @BeforeEach
  void setUp() {
    outContent = new ByteArrayOutputStream();
    errContent = new ByteArrayOutputStream();
    System.setOut(new PrintStream(outContent, true, StandardCharsets.UTF_8));
    System.setErr(new PrintStream(errContent, true, StandardCharsets.UTF_8));

    var planCommand = new CarmlPlanCommand(new Rdf4jModelLoader());
    commandLine = new CommandLine(new CarmlCommand()).setExecutionStrategy(LoggingOptions::executionStrategy)
        .addSubcommand("plan", planCommand);
  }

  @AfterEach
  void tearDown() {
    System.setOut(originalOut);
    System.setErr(originalErr);
  }

  @Test
  void givenMappingWithoutTriplesMaps_whenPlanRun_thenDiagnosticGoesToStderrNotStdout() {
    // Given a valid RDF document that declares no TriplesMaps, the plan command reports the
    // condition to the user. That message is a diagnostic, not report data, so it must land on
    // stderr and never contaminate stdout — which carries the plan report for downstream capture.
    var mapping = getStringForPath(TEST_PATH, "no-triples-maps.rml.ttl");
    var args = new String[] {"plan", "-m", mapping};

    // When
    var exitCode = commandLine.execute(args);

    // Then
    assertThat(exitCode).isZero();
    assertThat(outContent.toString(StandardCharsets.UTF_8))
        .as("the no-TriplesMaps diagnostic must not leak onto stdout (the plan report channel)")
        .doesNotContain("No TriplesMaps found");
    assertThat(errContent.toString(StandardCharsets.UTF_8))
        .as("the no-TriplesMaps diagnostic must be reported on stderr")
        .contains("No TriplesMaps found in the mapping file(s).");
  }

  @Test
  void givenJsonSource_whenPlanRun_thenDirectSerializationIsReportedAsNotTaken() {
    // The same mapping shape over CSV is eligible. A JSON value can carry a datatype of its own,
    // which only shows per value, so a run over JSON never takes the direct path.
    var jsonExit = commandLine.execute("plan", "-m", getStringForPath(TEST_PATH, "json-source.rml.ttl"));
    var jsonReport = outContent.toString(StandardCharsets.UTF_8);
    outContent.reset();
    var csvExit = commandLine.execute("plan", "-m", getStringForPath(TEST_PATH, "csv-source.rml.ttl"));
    var csvReport = outContent.toString(StandardCharsets.UTF_8);

    assertThat(jsonExit).isZero();
    assertThat(jsonReport).contains("Direct serialization: no")
        .doesNotContain("Direct serialization: eligible");
    assertThat(csvExit).isZero();
    assertThat(csvReport).contains("Direct serialization: eligible for nt, nq");
  }
}
