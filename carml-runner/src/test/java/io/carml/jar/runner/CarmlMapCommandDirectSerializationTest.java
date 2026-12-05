package io.carml.jar.runner;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.carml.jar.runner.input.Rdf4jModelLoader;
import io.carml.jar.runner.option.LoggingOptions;
import io.carml.jar.runner.option.OutputRdfFormats;
import io.carml.jar.runner.output.OutputHandler;
import io.carml.jar.runner.prefix.DefaultNamespacePrefixMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.util.Models;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.RDFWriterRegistry;
import org.eclipse.rdf4j.rio.Rio;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine;
import reactor.core.publisher.Flux;

/**
 * End-to-end cover for {@code --direct-serialization}: that the CLI takes the direct path where it
 * qualifies, that the output is the same RDF either way, and that a run which does not qualify says
 * so rather than failing.
 *
 * <p>
 * The two arms are compared line for line as well as as RDF, because isomorphism compares sets and
 * would not notice a duplicated or missing-but-set-equal line.
 */
class CarmlMapCommandDirectSerializationTest {

  private static final String CSV = """
      id,name,tenant
      1,Alice,acme
      2,Bob,globex
      """;

  /**
   * A flat CSV mapping in the shape the KGCW cells use: template subject, class, reference literals.
   */
  private static final String ELIGIBLE_MAPPING = """
      @prefix rml: <http://w3id.org/rml/> .
      @prefix ex: <http://example.org/> .

      ex:PersonMapping a rml:TriplesMap ;
        rml:logicalSource [
          rml:source [ a rml:RelativePathSource ; rml:root rml:MappingDirectory ; rml:path "people.csv" ] ;
          rml:referenceFormulation rml:CSV ] ;
        rml:subjectMap [ rml:template "http://example.org/person/{id}" ; rml:class ex:Person ] ;
        rml:predicateObjectMap [
          rml:predicate ex:name ;
          rml:objectMap [ rml:reference "name" ] ] .

      ex:TenantMapping a rml:TriplesMap ;
        rml:logicalSource [
          rml:source [ a rml:RelativePathSource ; rml:root rml:MappingDirectory ; rml:path "people.csv" ] ;
          rml:referenceFormulation rml:CSV ] ;
        rml:subjectMap [ rml:template "http://example.org/tenant/{tenant}" ] ;
        rml:predicateObjectMap [
          rml:predicate ex:member ;
          rml:objectMap [ rml:template "http://example.org/person/{id}" ; rml:termType rml:IRI ] ] .
      """;

  /** XML has no in-process-database reader, so this run has no direct path to take. */
  private static final String XML_MAPPING = """
      @prefix rml: <http://w3id.org/rml/> .
      @prefix oldrml: <http://semweb.mmlab.be/ns/rml#> .
      @prefix ql: <http://semweb.mmlab.be/ns/ql#> .
      @prefix ex: <http://example.org/> .

      ex:BusMapping a rml:TriplesMap ;
        oldrml:logicalSource [
          oldrml:source "transport.xml" ;
          oldrml:referenceFormulation ql:XPath ;
          oldrml:iterator "/transport/bus" ] ;
        rml:subjectMap [ rml:template "http://example.org/bus/{@id}" ; rml:class ex:Bus ] .
      """;

  /**
   * Two predicates in one predicate-object map: the source is readable, but the engine deduplicates
   * predicates by value per row where a plain cartesian product would not.
   */
  private static final String INELIGIBLE_SHAPE_MAPPING = """
      @prefix rml: <http://w3id.org/rml/> .
      @prefix ex: <http://example.org/> .

      ex:PersonMapping a rml:TriplesMap ;
        rml:logicalSource [
          rml:source [ a rml:RelativePathSource ; rml:root rml:MappingDirectory ; rml:path "people.csv" ] ;
          rml:referenceFormulation rml:CSV ] ;
        rml:subjectMap [ rml:template "http://example.org/person/{id}" ] ;
        rml:predicateObjectMap [
          rml:predicate ex:name , ex:label ;
          rml:objectMap [ rml:reference "name" ] ] .
      """;

  private static final String XML = """
      <transport><bus id="1"/><bus id="2"/></transport>
      """;

  /**
   * The eligible shape again, over a source whose one id the IRI-safe encoder would have to rewrite.
   * Only the data differs, so only the data can be what refuses the run.
   */
  private static final String GUARD_VIOLATING_CSV = """
      id,name,tenant
      1,Alice,acme
      has space,Bob,globex
      """;

  /**
   * A field whose column carries its own type. Nothing about the mapping's shape says so — the run
   * can only find out by describing the compiled view against the database.
   */
  private static final String TYPED_SOURCE_MAPPING = """
      @prefix rml: <http://w3id.org/rml/> .
      @prefix ql: <http://semweb.mmlab.be/ns/ql#> .
      @prefix ex: <http://example.org/> .

      ex:PersonSource a rml:LogicalSource ;
        rml:source [ a rml:RelativePathSource ; rml:root rml:MappingDirectory ; rml:path "typed.json" ] ;
        rml:referenceFormulation ql:JSONPath ;
        rml:iterator "$.people[*]" .

      ex:PersonView a rml:LogicalView ;
        rml:viewOn ex:PersonSource ;
        rml:field [ rml:fieldName "id" ; rml:reference "$.id" ] .

      ex:PersonMapping a rml:TriplesMap ;
        rml:logicalSource ex:PersonView ;
        rml:subjectMap [ rml:template "http://example.org/person/{id}" ] ;
        rml:predicateObjectMap [
          rml:predicate ex:kind ;
          rml:objectMap [ rml:constant "a person" ] ] .
      """;

  private static final String TYPED_JSON = "{\"people\":[{\"id\":1.5},{\"id\":2.5}]}";

  private static final String STDIN_MAPPING = """
      @prefix rml: <http://w3id.org/rml/> .
      @prefix carml: <http://carml.taxonic.com/carml/> .
      @prefix ex: <http://example.org/> .

      ex:PersonMapping a rml:TriplesMap ;
        rml:logicalSource [
          rml:source [ a carml:Stream ] ;
          rml:referenceFormulation rml:JSONPath ;
          rml:iterator "$.people[*]" ] ;
        rml:subjectMap [ rml:template "http://example.org/person/{$.id}" ] ;
        rml:predicateObjectMap [
          rml:predicate ex:kind ;
          rml:objectMap [ rml:constant "a person" ] ] .
      """;

  private static final String STDIN_JSON = "{\"people\":[{\"id\":\"7\"}]}";

  @TempDir
  Path tempDir;

  private CommandLine commandLine;

  private CapturingAppender appender;

  private Level originalLevel;

  @BeforeEach
  void setUp() throws IOException {
    Files.writeString(tempDir.resolve("people.csv"), CSV, StandardCharsets.UTF_8);
    Files.writeString(tempDir.resolve("transport.xml"), XML, StandardCharsets.UTF_8);

    var rdfFormats = RDFWriterRegistry.getInstance()
        .getKeys()
        .stream()
        .map(RDFFormat::getDefaultFileExtension)
        .collect(Collectors.toCollection(LinkedHashSet::new));

    var mapCommand = new CarmlMapCommand(new Rdf4jModelLoader(), new BytesOutputHandler(),
        new DefaultNamespacePrefixMapper(new ObjectMapper(), new YAMLMapper()), List.of());

    commandLine = new CommandLine(new CarmlCommand(), new CommandLine.IFactory() {
      @Override
      public <K> K create(Class<K> cls) throws Exception {
        if (cls.isAssignableFrom(OutputRdfFormats.class)) {
          return cls.cast(new OutputRdfFormats(rdfFormats));
        }
        return CommandLine.defaultFactory()
            .create(cls);
      }
    }).setExecutionStrategy(LoggingOptions::executionStrategy)
        .addSubcommand("map", mapCommand);

    appender = CapturingAppender.attach();
    originalLevel = loggerConfig().getLevel();
    loggerConfig().setLevel(Level.DEBUG);
    context().updateLoggers();
  }

  @AfterEach
  void tearDown() {
    loggerConfig().setLevel(originalLevel);
    context().updateLoggers();
    appender.detach();
  }

  @Test
  @DisplayName("an eligible CSV mapping is written by the in-process database, and says so")
  void mapCommand_takesTheDirectPath_forAnEligibleCsvMapping() throws Exception {
    var mapping = writeMapping("eligible.rml.ttl", ELIGIBLE_MAPPING);
    var direct = tempDir.resolve("direct.nt");

    var exitCode =
        commandLine.execute("map", "-m", mapping.toString(), "-rsl", tempDir.toString(), "-o", direct.toString());

    assertThat(exitCode).isZero();
    assertThat(appender.messages()).contains(CarmlMapCommand.DIRECT_SERIALIZATION_USED);
    assertThat(direct).exists();
    assertThat(Files.readString(direct, StandardCharsets.UTF_8)).isNotBlank();
  }

  @Test
  @DisplayName("the direct path writes the RDF the mapping engine writes, line for line")
  void mapCommand_directAndEngineOutput_agree() throws Exception {
    var mapping = writeMapping("eligible.rml.ttl", ELIGIBLE_MAPPING);
    var direct = tempDir.resolve("direct.nt");
    var engine = tempDir.resolve("engine.nt");

    assertThat(
        commandLine.execute("map", "-m", mapping.toString(), "-rsl", tempDir.toString(), "-o", direct.toString()))
        .isZero();
    assertThat(commandLine.execute("map", "-m", mapping.toString(), "-rsl", tempDir.toString(), "-o", engine.toString(),
        "--direct-serialization", "off")).isZero();

    var directOutput = Files.readString(direct, StandardCharsets.UTF_8);
    var engineOutput = Files.readString(engine, StandardCharsets.UTF_8);

    assertThat(Models.isomorphic(parse(directOutput), parse(engineOutput)))
        .withFailMessage("The paths disagree.%nDirect: %s%nEngine: %s", directOutput, engineOutput)
        .isTrue();
    assertThat(parse(directOutput)).isNotEmpty();
    assertThat(directOutput.lines()
        .count()).isEqualTo(engineOutput.lines()
            .count());
  }

  @Test
  @DisplayName("--direct-serialization=off keeps an eligible mapping on the mapping engine")
  void mapCommand_usesTheEngine_whenDirectSerializationIsOff() throws Exception {
    var mapping = writeMapping("eligible.rml.ttl", ELIGIBLE_MAPPING);

    var exitCode =
        commandLine.execute("map", "-m", mapping.toString(), "-rsl", tempDir.toString(), "-o", tempDir.resolve("off.nt")
            .toString(), "--direct-serialization", "off");

    assertThat(exitCode).isZero();
    assertThat(appender.messages()).as("=off says nothing about a path the user turned off")
        .doesNotContain(CarmlMapCommand.DIRECT_SERIALIZATION_USED)
        .doesNotContain(CarmlMapCommand.DIRECT_SERIALIZATION_NOT_TAKEN);
  }

  @Test
  @DisplayName("a source the in-process database cannot read falls back quietly, with the reason at DEBUG")
  void mapCommand_fallsBack_forAnXmlSource() throws Exception {
    var mapping = writeMapping("xml.rml.ttl", XML_MAPPING);
    var output = tempDir.resolve("xml.nt");

    var exitCode =
        commandLine.execute("map", "-m", mapping.toString(), "-rsl", tempDir.toString(), "-o", output.toString());

    assertThat(exitCode).isZero();
    assertThat(appender.messages()).contains(CarmlMapCommand.DIRECT_SERIALIZATION_NOT_TAKEN);
    assertThat(appender.messages())
        .anySatisfy(message -> assertThat(message).startsWith("Direct serialization not taken (source schema)"));
    assertThat(appender.messages())
        .as("a source the database cannot read is an ordinary decline, not a failure to warn about")
        .noneSatisfy(message -> assertThat(message).startsWith("Direct serialization failed"));
    assertThat(Files.readString(output, StandardCharsets.UTF_8)).contains("http://example.org/bus/1");
  }

  @Test
  @DisplayName("a shape SQL cannot reproduce falls back with the mapping shape as the reason")
  void mapCommand_fallsBack_forAnIneligibleShape() throws Exception {
    var mapping = writeMapping("ineligible.rml.ttl", INELIGIBLE_SHAPE_MAPPING);
    var output = tempDir.resolve("ineligible.nt");

    var exitCode =
        commandLine.execute("map", "-m", mapping.toString(), "-rsl", tempDir.toString(), "-o", output.toString());

    assertThat(exitCode).isZero();
    assertThat(appender.messages()).contains(CarmlMapCommand.DIRECT_SERIALIZATION_NOT_TAKEN);
    assertThat(appender.messages()).anySatisfy(message -> assertThat(message)
        .as("the reason a user is sent to -vv for must not read as an internal identifier")
        .startsWith("Direct serialization not taken (mapping shape)")
        .contains("multiple predicate maps")
        .doesNotContain("MULTIPLE_PREDICATE_MAPS"));
    assertThat(Files.readString(output, StandardCharsets.UTF_8)).contains("http://example.org/label");
  }

  @Test
  @DisplayName("-E reactive leaves no engine to ask, so the direct path is not attempted")
  void mapCommand_reportsNoInProcessDatabase_underTheReactiveEvaluator() throws Exception {
    var mapping = writeMapping("eligible.rml.ttl", ELIGIBLE_MAPPING);

    var exitCode = commandLine.execute("map", "-m", mapping.toString(), "-rsl", tempDir.toString(), "-o",
        tempDir.resolve("reactive.nt")
            .toString(),
        "-E", "reactive");

    assertThat(exitCode).isZero();
    assertThat(appender.messages()).doesNotContain(CarmlMapCommand.DIRECT_SERIALIZATION_USED)
        .contains(CarmlMapCommand.DIRECT_SERIALIZATION_NOT_TAKEN)
        .contains("Direct serialization not taken (run options): the reactive evaluator is selected");
  }

  @Test
  @DisplayName("--limit is applied to a statement stream the direct path does not produce")
  void mapCommand_usesTheEngine_whenALimitIsSet() throws Exception {
    var mapping = writeMapping("eligible.rml.ttl", ELIGIBLE_MAPPING);

    var exitCode = commandLine.execute("map", "-m", mapping.toString(), "-rsl", tempDir.toString(), "-o",
        tempDir.resolve("limited.nt")
            .toString(),
        "-l", "1");

    assertThat(exitCode).isZero();
    assertThat(appender.messages()).doesNotContain(CarmlMapCommand.DIRECT_SERIALIZATION_USED)
        .contains(CarmlMapCommand.DIRECT_SERIALIZATION_NOT_TAKEN)
        .contains("Direct serialization not taken (run options): --limit is set");
    assertThat(Files.readString(tempDir.resolve("limited.nt"), StandardCharsets.UTF_8)
        .lines()).hasSize(1);
  }

  @Test
  @DisplayName("data that fails a guard falls back, naming the guard, the field and the row count")
  void mapCommand_fallsBack_whenTheDataFailsAGuard() throws Exception {
    Files.writeString(tempDir.resolve("people.csv"), GUARD_VIOLATING_CSV, StandardCharsets.UTF_8);
    var mapping = writeMapping("eligible.rml.ttl", ELIGIBLE_MAPPING);
    var output = tempDir.resolve("guarded.nt");

    var exitCode =
        commandLine.execute("map", "-m", mapping.toString(), "-rsl", tempDir.toString(), "-o", output.toString());

    assertThat(exitCode).isZero();
    assertThat(appender.messages()).doesNotContain(CarmlMapCommand.DIRECT_SERIALIZATION_USED)
        .contains(CarmlMapCommand.DIRECT_SERIALIZATION_NOT_TAKEN)
        .contains("Direct serialization not taken (data fails a guard): IRI_SAFE_ASCII on field 'id', "
            + "violated by 1 row(s)");
    assertThat(Files.readString(output, StandardCharsets.UTF_8))
        .as("the engine encodes what the guard refused to concatenate")
        .contains("http://example.org/person/has%20space");
  }

  @Test
  @DisplayName("a source column that is not a plain string falls back with the mapping-shape reason")
  void mapCommand_fallsBack_forATypedSourceColumn() throws Exception {
    Files.writeString(tempDir.resolve("typed.json"), TYPED_JSON, StandardCharsets.UTF_8);
    var mapping = writeMapping("typed.rml.ttl", TYPED_SOURCE_MAPPING);
    var output = tempDir.resolve("typed.nt");

    var exitCode =
        commandLine.execute("map", "-m", mapping.toString(), "-rsl", tempDir.toString(), "-o", output.toString());

    assertThat(exitCode).isZero();
    assertThat(appender.messages()).doesNotContain(CarmlMapCommand.DIRECT_SERIALIZATION_USED)
        .contains(CarmlMapCommand.DIRECT_SERIALIZATION_NOT_TAKEN);
    assertThat(appender.messages())
        .anySatisfy(message -> assertThat(message).startsWith("Direct serialization not taken (mapping shape)")
            .contains("unknown field type"));
    assertThat(Files.readString(output, StandardCharsets.UTF_8))
        .as("the engine canonicalizes the typed value into the subject the direct path declined to build")
        .contains("http://example.org/person/1.5E0");
  }

  @Test
  @DisplayName("output on stdout leaves no file for the database to write, so the path is not attempted")
  void mapCommand_usesTheEngine_whenOutputGoesToStdout() throws Exception {
    var mapping = writeMapping("eligible.rml.ttl", ELIGIBLE_MAPPING);
    var captured = new ByteArrayOutputStream();
    var originalOut = System.out;

    int exitCode;
    try (var replacement = new PrintStream(captured, true, StandardCharsets.UTF_8)) {
      System.setOut(replacement);
      exitCode = commandLine.execute("map", "-m", mapping.toString(), "-rsl", tempDir.toString());
    } finally {
      System.setOut(originalOut);
    }

    assertThat(exitCode).isZero();
    assertThat(appender.messages()).doesNotContain(CarmlMapCommand.DIRECT_SERIALIZATION_USED)
        .contains(CarmlMapCommand.DIRECT_SERIALIZATION_NOT_TAKEN)
        .contains("Direct serialization not taken (run options): output goes to stdout");
    assertThat(captured.toString(StandardCharsets.UTF_8))
        .as("the engine must still have produced the output the direct path declined to write")
        .contains("http://example.org/person/1");
  }

  @Test
  @DisplayName("--dedup full deduplicates a statement stream the direct path does not produce")
  void mapCommand_usesTheEngine_whenDedupIsFull() throws Exception {
    var mapping = writeMapping("eligible.rml.ttl", ELIGIBLE_MAPPING);
    var output = tempDir.resolve("dedup.nt");

    var exitCode = commandLine.execute("map", "-m", mapping.toString(), "-rsl", tempDir.toString(), "-o",
        output.toString(), "--dedup", "full");

    assertThat(exitCode).isZero();
    assertThat(appender.messages()).doesNotContain(CarmlMapCommand.DIRECT_SERIALIZATION_USED)
        .contains(CarmlMapCommand.DIRECT_SERIALIZATION_NOT_TAKEN)
        .contains("Direct serialization not taken (run options): --dedup full is set");
    assertThat(Files.readString(output, StandardCharsets.UTF_8)).contains("http://example.org/person/1");
  }

  @Test
  @DisplayName("--strict needs the mapping engine to check references, so the path is not attempted")
  void mapCommand_usesTheEngine_whenStrictIsSet() throws Exception {
    var mapping = writeMapping("eligible.rml.ttl", ELIGIBLE_MAPPING);
    var output = tempDir.resolve("strict.nt");

    var exitCode = commandLine.execute("map", "-m", mapping.toString(), "-rsl", tempDir.toString(), "-o",
        output.toString(), "--strict");

    assertThat(exitCode).isZero();
    assertThat(appender.messages()).doesNotContain(CarmlMapCommand.DIRECT_SERIALIZATION_USED)
        .contains("Direct serialization not taken (run options): "
            + "--strict is set, and only the mapping engine checks references");
    assertThat(Files.readString(output, StandardCharsets.UTF_8)).contains("http://example.org/person/1");
  }

  @Test
  @DisplayName("--strict fails a run in which a reference never produces a value")
  void mapCommand_failsInStrictMode_whenAReferenceNeverHasAValue() throws Exception {
    var mapping = writeMapping("missing.rml.ttl", ELIGIBLE_MAPPING.replace("\"name\"", "\"nmae\""));
    var output = tempDir.resolve("missing.nt");

    var lenientExit = commandLine.execute("map", "-m", mapping.toString(), "-rsl", tempDir.toString(), "-o",
        output.toString(), "-E", "reactive");
    var strictExit = commandLine.execute("map", "-m", mapping.toString(), "-rsl", tempDir.toString(), "-o",
        output.toString(), "-E", "reactive", "--strict");

    assertThat(lenientExit).isZero();
    assertThat(strictExit).isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"nq", "nt"})
  @DisplayName("standard input is the unnamed stream on the byte pipeline too")
  void mapCommand_readsStandardInput(String outputFormat) throws Exception {
    var mapping = writeMapping("stdin.rml.ttl", STDIN_MAPPING);
    var captured = new ByteArrayOutputStream();
    var originalIn = System.in;
    var originalOut = System.out;

    int exitCode;
    try (var input = new ByteArrayInputStream(STDIN_JSON.getBytes(StandardCharsets.UTF_8));
        var replacement = new PrintStream(captured, true, StandardCharsets.UTF_8)) {
      System.setIn(input);
      System.setOut(replacement);
      exitCode = commandLine.execute("map", "-m", mapping.toString(), "-of", outputFormat);
    } finally {
      System.setIn(originalIn);
      System.setOut(originalOut);
    }

    assertThat(exitCode).isZero();
    assertThat(captured.toString(StandardCharsets.UTF_8)).contains("http://example.org/person/7");
  }

  // --- Helpers ---

  private Path writeMapping(String fileName, String turtle) throws IOException {
    var path = tempDir.resolve(fileName);
    Files.writeString(path, turtle, StandardCharsets.UTF_8);
    return path;
  }

  private static Model parse(String triples) throws IOException {
    try (var in = new ByteArrayInputStream(triples.getBytes(StandardCharsets.UTF_8))) {
      return Rio.parse(in, RDFFormat.NTRIPLES);
    }
  }

  private static LoggerContext context() {
    return (LoggerContext) org.apache.logging.log4j.LogManager.getContext(false);
  }

  private static LoggerConfig loggerConfig() {
    return context().getConfiguration()
        .getLoggerConfig("io.carml");
  }

  /** Writes the byte pipeline's output through, so the two arms can be compared as files. */
  private static class BytesOutputHandler implements OutputHandler {

    @Override
    public long outputPretty(@NonNull Flux<Statement> statementFlux, @NonNull String format,
        @NonNull Map<String, String> namespaces, @NonNull OutputStream outputStream) {
      throw new UnsupportedOperationException("these fixtures all use the byte pipeline");
    }

    @Override
    public long outputStreaming(@NonNull Flux<Statement> statementFlux, @NonNull String format,
        @NonNull Map<String, String> namespaces, @NonNull OutputStream outputStream) {
      throw new UnsupportedOperationException("these fixtures all use the byte pipeline");
    }

    @Override
    public long outputStreamingBytes(@NonNull Flux<byte[]> byteFlux, @NonNull OutputStream outputStream,
        LongSupplier reportedLineCount) {
      var lines = new java.util.concurrent.atomic.LongAdder();
      byteFlux.toStream()
          .forEach(bytes -> {
            try {
              outputStream.write(bytes);
            } catch (IOException e) {
              throw new java.io.UncheckedIOException(e);
            }
            for (var b : bytes) {
              if (b == '\n') {
                lines.increment();
              }
            }
          });
      return reportedLineCount != null ? reportedLineCount.getAsLong() : lines.sum();
    }

    @Override
    public boolean isFormatStreamable(@NonNull String rdfFormat, boolean pretty) {
      return !pretty;
    }
  }

  /** Collects what the CLI logged, so the path it took can be asserted rather than inferred. */
  private static final class CapturingAppender extends AbstractAppender {

    private static final long serialVersionUID = 1L;

    private final transient List<String> messages = new ArrayList<>();

    private CapturingAppender() {
      super("carml-direct-serialization-test", null, null, true, Property.EMPTY_ARRAY);
    }

    static CapturingAppender attach() {
      var appender = new CapturingAppender();
      appender.start();
      Configuration configuration = context().getConfiguration();
      configuration.addAppender(appender);
      loggerConfig().addAppender(appender, Level.DEBUG, null);
      context().updateLoggers();
      return appender;
    }

    void detach() {
      loggerConfig().removeAppender(getName());
      stop();
      context().updateLoggers();
    }

    @Override
    public void append(LogEvent event) {
      synchronized (messages) {
        messages.add(event.getMessage()
            .getFormattedMessage());
      }
    }

    List<String> messages() {
      synchronized (messages) {
        return List.copyOf(messages);
      }
    }
  }
}
