package io.carml.jar.runner;

import static io.carml.jar.runner.TestApplication.getTestSourcePath;
import static org.assertj.core.api.Assertions.assertThat;

import io.carml.engine.RmlMapperException;
import io.carml.jar.runner.option.LoggingOptions;
import io.carml.jar.runner.output.OutputHandler;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.RDFWriterRegistry;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import picocli.CommandLine;
import reactor.core.publisher.Flux;

/**
 * Verifies the CLI exit-code policy and the clean, one-line error reporting wired through
 * {@link CarmlRunner#handleExecutionException}. The end-to-end cases drive
 * {@link CarmlRunner#execute} with a stub {@link OutputHandler}; the direct cases exercise the
 * handler's branches in isolation.
 *
 * <p>
 * Capturing {@code System.err} before {@link CarmlRunner#execute} is faithful here: the
 * {@link CommandLine} is built inside {@code execute} and binds its error writer to the captured
 * stream, so the handler's output lands in the capture. The {@code io.carml} log4j2 appender still
 * writes to the original file descriptor, so these assertions target only the handler's output.
 */
class CarmlRunnerExceptionHandlingTest {

  private static final Path MAP_COMMAND_PATH = getTestSourcePath(Paths.get("carml-map-command"));

  private ByteArrayOutputStream errCapture;

  private final PrintStream originalErr = System.err;

  private OutputHandler outputHandler;

  private Set<String> rdfFormats;

  @BeforeEach
  void setUp() {
    // The -vv case raises the io.carml log level; reset before and after every test so it cannot
    // contaminate sibling tests.
    resetLogLevel();

    errCapture = new ByteArrayOutputStream();
    System.setErr(new PrintStream(errCapture, true, StandardCharsets.UTF_8));

    outputHandler = new StubOutputHandler();
    rdfFormats = RDFWriterRegistry.getInstance()
        .getKeys()
        .stream()
        .map(RDFFormat::getDefaultFileExtension)
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  @AfterEach
  void tearDown() {
    System.setErr(originalErr);
    resetLogLevel();
  }

  private static void resetLogLevel() {
    LoggerContext loggerContext = LoggerContext.getContext(false);
    LoggerConfig carmlLoggerConfig = loggerContext.getConfiguration()
        .getLoggerConfig(LoggingOptions.CARML_LOGGER);
    carmlLoggerConfig.setLevel(Level.ERROR);
    loggerContext.updateLoggers();
  }

  private static String absolute(Path relativeToMapCommand) {
    return MAP_COMMAND_PATH.resolve(relativeToMapCommand)
        .toAbsolutePath()
        .toString();
  }

  static Stream<Arguments> cleanRuntimeFailureCases() {
    var validMapping = absolute(Paths.get("mapping", "mapping.rml.ttl"));
    var validSource = absolute(Paths.get("source"));
    return Stream.of(Arguments.of("nonexistent mapping (map)", List.of("map", "-m", "/no/such/mapping.ttl")),
        // -f trix names an RDF format with no writer, so mapping-format resolution fails at
        // Rdf4JFormats#determineRdfFormat with a bare CarmlJarException (no wrapped cause) — a
        // runtime SOFTWARE(1) failure routed through the handler.
        Arguments.of("unresolvable RDF format (-f trix)",
            List.of("map", "-m", validMapping, "-rsl", validSource, "-f", "trix")),
        Arguments.of("nonexistent mapping (plan)", List.of("plan", "-m", "/no/such/mapping.ttl")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cleanRuntimeFailureCases")
  void execute_runtimeFailure_returnsSoftwareWithCleanErrorNoTrace(String description, List<String> argList) {
    int exit = CarmlRunner.execute(argList.toArray(String[]::new), outputHandler, rdfFormats);

    var err = errCapture.toString(StandardCharsets.UTF_8);
    assertThat(exit).isEqualTo(1);
    assertThat(err).contains("Error:");
    assertThat(err).doesNotContain("at io.carml.");
  }

  @Test
  void execute_malformedMapping_returnsSoftwareWithErrorAndCause() {
    var malformed = getTestSourcePath(Paths.get("carml-exception-handling")).resolve("malformed.rml.ttl")
        .toAbsolutePath()
        .toString();

    int exit = CarmlRunner.execute(new String[] {"map", "-m", malformed}, outputHandler, rdfFormats);

    var err = errCapture.toString(StandardCharsets.UTF_8);
    assertThat(exit).isEqualTo(1);
    assertThat(err).contains("Error:");
    // The parse failure is wrapped by CarmlJarException; the handler surfaces one level of cause.
    assertThat(err).contains("Cause");
    assertThat(err).doesNotContain("at io.carml.");
  }

  @Test
  void execute_unwritableOutputPath_returnsSoftwareWithCleanErrorNoTrace(@TempDir Path tempDir) throws IOException {
    // Make the output's parent a regular file so directory creation for the output path fails
    // cross-platform.
    var regularFile = tempDir.resolve("not-a-directory");
    Files.writeString(regularFile, "x");
    var outputUnderFile = regularFile.resolve("out.nq")
        .toString();

    var validMapping = absolute(Paths.get("mapping", "mapping.rml.ttl"));
    var validSource = absolute(Paths.get("source"));

    int exit = CarmlRunner.execute(new String[] {"map", "-m", validMapping, "-rsl", validSource, "-o", outputUnderFile},
        outputHandler, rdfFormats);

    var err = errCapture.toString(StandardCharsets.UTF_8);
    assertThat(exit).isEqualTo(1);
    assertThat(err).contains("Error:");
    assertThat(err).doesNotContain("at io.carml.");
  }

  @Test
  void execute_nonexistentMappingAtDoubleVerbose_printsFullTrace() {
    int exit =
        CarmlRunner.execute(new String[] {"map", "-vv", "-m", "/no/such/mapping.ttl"}, outputHandler, rdfFormats);

    var err = errCapture.toString(StandardCharsets.UTF_8);
    assertThat(exit).isEqualTo(1);
    // At -vv the handler appends the full stack trace even for a known exception.
    assertThat(err).contains("at io.carml.");
  }

  @Test
  void execute_serializerRejectsOutputFormat_returnsSoftwareWithCleanErrorNoTrace() {
    var validMapping = absolute(Paths.get("mapping", "mapping.rml.ttl"));
    var validSource = absolute(Paths.get("source"));

    var throwingHandler = new SerializerRejectingOutputHandler();
    int exit =
        CarmlRunner.execute(new String[] {"map", "-m", validMapping, "-rsl", validSource, "-of", "totally-bogus"},
            throwingHandler, rdfFormats);

    var err = errCapture.toString(StandardCharsets.UTF_8);
    // The serializer's IllegalArgumentException is wrapped into a clean CarmlJarException, so the
    // handler prints a single Error line at SOFTWARE(1) — no stack trace and no chained cause.
    assertThat(exit).isEqualTo(1);
    assertThat(err).contains("Error: Unsupported output format 'totally-bogus'");
    assertThat(err).doesNotContain("at io.carml.");
    assertThat(err).doesNotContain("Cause:");
  }

  @Test
  void execute_mappingFailsWithIllegalArgument_isNotReportedAsUnsupportedFormat(@TempDir Path emptySourceDir) {
    var validMapping = getTestSourcePath(Paths.get("carml-plan-command")).resolve("csv-source.rml.ttl")
        .toString();

    // The source directory holds no data, so the mapping itself fails. The in-process database,
    // which takes a CSV source, reports a missing file as an IllegalArgumentException: the type the
    // serializer uses for an unknown format.
    int exit =
        CarmlRunner.execute(new String[] {"map", "-m", validMapping, "-rsl", emptySourceDir.toString(), "-of", "ttl"},
            new SubscribingOutputHandler(), rdfFormats);

    var err = errCapture.toString(StandardCharsets.UTF_8);
    assertThat(exit).isEqualTo(1);
    assertThat(err).contains("Source file not found")
        .doesNotContain("Unsupported output format");
  }

  @Test
  void execute_missingRequiredMappingOption_returnsUsageWithoutTrace() {
    int exit = CarmlRunner.execute(new String[] {"map"}, outputHandler, rdfFormats);

    var err = errCapture.toString(StandardCharsets.UTF_8);
    // A missing required option is a picocli ParameterException: a clean usage error (exit 2) with
    // no stack trace.
    assertThat(exit).isEqualTo(2);
    assertThat(err).doesNotContain("at io.carml.");
    assertThat(err).doesNotContain("\tat ");
  }

  @Test
  void execute_invalidInProcessDbMemory_returnsUsageWithoutTrace() {
    var validMapping = absolute(Paths.get("mapping", "mapping.rml.ttl"));
    var validSource = absolute(Paths.get("source"));

    int exit = CarmlRunner.execute(new String[] {"map", "-m", validMapping, "-rsl", validSource,
        "--in-process-db-memory", "not-a-size", "--spill-to-disk"}, outputHandler, rdfFormats);

    var err = errCapture.toString(StandardCharsets.UTF_8);
    // A malformed --in-process-db-memory value is rejected in pre-flight as a usage error (exit 2),
    // consistent with the other option-value checks — no stack trace.
    assertThat(exit).isEqualTo(2);
    assertThat(err).doesNotContain("at io.carml.");
  }

  /**
   * Direct unit tests for {@link CarmlRunner#handleExecutionException}, covering branches that no
   * simple CLI invocation reaches (a bare {@link RmlMapperException}, an unknown exception type, and
   * the verbosity toggle). Each builds a real {@link CommandLine} and redirects its error writer to a
   * {@link StringWriter}.
   */
  @Nested
  class DirectHandlerBranches {

    @Test
    void handleExecutionException_knownExceptionDefaultVerbosity_printsErrorWithoutTrace() {
      var stringWriter = new StringWriter();
      try (var err = new PrintWriter(stringWriter)) {
        var commandLine = new CommandLine(new CarmlCommand());
        commandLine.setErr(err);
        commandLine.parseArgs();

        int exit = CarmlRunner.handleExecutionException(new RmlMapperException("boom"), commandLine,
            commandLine.getParseResult());

        assertThat(exit).isEqualTo(1);
        var output = stringWriter.toString();
        assertThat(output).contains("Error: boom");
        assertThat(output).doesNotContain("at io.carml");
        assertThat(output).doesNotContain("\tat ");
      }
    }

    @Test
    void handleExecutionException_wrappedKnownCause_printsErrorAndCause() {
      var stringWriter = new StringWriter();
      try (var err = new PrintWriter(stringWriter)) {
        var commandLine = new CommandLine(new CarmlCommand());
        commandLine.setErr(err);
        commandLine.parseArgs();

        // The known exception is nested inside a plain RuntimeException; the cause-walk must find it,
        // and its own cause (the IOException) is reported as one level of context.
        var wrapped = new RuntimeException("outer", new CarmlJarException("inner", new IOException("io fail")));
        int exit = CarmlRunner.handleExecutionException(wrapped, commandLine, commandLine.getParseResult());

        assertThat(exit).isEqualTo(1);
        var output = stringWriter.toString();
        assertThat(output).contains("Error: inner");
        assertThat(output).contains("Cause: io fail");
        assertThat(output).doesNotContain("\tat ");
      }
    }

    @Test
    void handleExecutionException_unknownExceptionType_printsFullTrace() {
      var stringWriter = new StringWriter();
      try (var err = new PrintWriter(stringWriter)) {
        var commandLine = new CommandLine(new CarmlCommand());
        commandLine.setErr(err);
        commandLine.parseArgs();

        int exit = CarmlRunner.handleExecutionException(new IllegalStateException("weird"), commandLine,
            commandLine.getParseResult());

        assertThat(exit).isEqualTo(1);
        var output = stringWriter.toString();
        assertThat(output).contains("\tat ");
      }
    }

    @Test
    void handleExecutionException_knownExceptionAtDoubleVerbose_printsErrorAndTrace() {
      var stringWriter = new StringWriter();
      try (var err = new PrintWriter(stringWriter)) {
        var commandLine = new CommandLine(new CarmlCommand());
        commandLine.setErr(err);
        commandLine.parseArgs("-vv");

        int exit = CarmlRunner.handleExecutionException(new RmlMapperException("boom"), commandLine,
            commandLine.getParseResult());

        assertThat(exit).isEqualTo(1);
        var output = stringWriter.toString();
        assertThat(output).contains("Error: boom");
        assertThat(output).contains("at ");
      }
    }

    @Test
    void handleExecutionException_knownCauseWithNullMessage_printsErrorWithoutCause() {
      var stringWriter = new StringWriter();
      try (var err = new PrintWriter(stringWriter)) {
        var commandLine = new CommandLine(new CarmlCommand());
        commandLine.setErr(err);
        commandLine.parseArgs();

        // The cause carries no message, so the handler appends no Cause line.
        var known = new CarmlJarException("known message", new RuntimeException());
        int exit = CarmlRunner.handleExecutionException(known, commandLine, commandLine.getParseResult());

        assertThat(exit).isEqualTo(1);
        var output = stringWriter.toString();
        assertThat(output).contains("Error: known message");
        assertThat(output).doesNotContain("Cause:");
      }
    }

    @Test
    void handleExecutionException_knownCauseMessageEqualsKnownMessage_printsErrorWithoutCause() {
      var stringWriter = new StringWriter();
      try (var err = new PrintWriter(stringWriter)) {
        var commandLine = new CommandLine(new CarmlCommand());
        commandLine.setErr(err);
        commandLine.parseArgs();

        // The cause message duplicates the known message, so the redundant Cause line is suppressed.
        var known = new CarmlJarException("same", new RuntimeException("same"));
        int exit = CarmlRunner.handleExecutionException(known, commandLine, commandLine.getParseResult());

        assertThat(exit).isEqualTo(1);
        var output = stringWriter.toString();
        assertThat(output).contains("Error: same");
        assertThat(output).doesNotContain("Cause:");
      }
    }
  }

  /**
   * Stub OutputHandler that returns constant values and inherits the default byte-streaming
   * implementation. The failing scenarios throw before output is produced, so these values are never
   * observed.
   */
  private static final class StubOutputHandler implements OutputHandler {

    @Override
    public long outputPretty(@NonNull Flux<Statement> statementFlux, @NonNull String rdfFormat,
        @NonNull Map<String, String> namespaces, @NonNull OutputStream outputStream) {
      return 0;
    }

    @Override
    public long outputStreaming(@NonNull Flux<Statement> statementFlux, @NonNull String rdfFormat,
        @NonNull Map<String, String> namespaces, @NonNull OutputStream outputStream) {
      return 0;
    }

    @Override
    public boolean isFormatStreamable(@NonNull String rdfFormat, boolean pretty) {
      return !pretty;
    }
  }

  /**
   * OutputHandler that simulates the RDF serializer SPI rejecting an unknown output format. The
   * serializer signals an unsupported (format, mode) pair with {@link IllegalArgumentException}. Both
   * write methods throw so the failure fires regardless of which branch {@code outputRdf} selects
   * (streaming for the default non-pretty path, pretty otherwise).
   */
  private static final class SubscribingOutputHandler implements OutputHandler {

    @Override
    public long outputPretty(@NonNull Flux<Statement> statementFlux, @NonNull String rdfFormat,
        @NonNull Map<String, String> namespaces, @NonNull OutputStream outputStream) {
      return count(statementFlux);
    }

    @Override
    public long outputStreaming(@NonNull Flux<Statement> statementFlux, @NonNull String rdfFormat,
        @NonNull Map<String, String> namespaces, @NonNull OutputStream outputStream) {
      return count(statementFlux);
    }

    @Override
    public boolean isFormatStreamable(@NonNull String rdfFormat, boolean pretty) {
      return true;
    }

    private static long count(Flux<Statement> statementFlux) {
      var count = statementFlux.count()
          .block();
      return count == null ? 0 : count;
    }
  }

  private static final class SerializerRejectingOutputHandler implements OutputHandler {

    @Override
    public long outputPretty(@NonNull Flux<Statement> statementFlux, @NonNull String rdfFormat,
        @NonNull Map<String, String> namespaces, @NonNull OutputStream outputStream) {
      throw new IllegalArgumentException("No RdfSerializerProvider supports %s/PRETTY".formatted(rdfFormat));
    }

    @Override
    public long outputStreaming(@NonNull Flux<Statement> statementFlux, @NonNull String rdfFormat,
        @NonNull Map<String, String> namespaces, @NonNull OutputStream outputStream) {
      throw new IllegalArgumentException("No RdfSerializerProvider supports %s/STREAMING".formatted(rdfFormat));
    }

    @Override
    public boolean isFormatStreamable(@NonNull String rdfFormat, boolean pretty) {
      return !pretty;
    }
  }
}
