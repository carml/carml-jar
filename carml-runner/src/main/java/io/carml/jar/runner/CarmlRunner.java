package io.carml.jar.runner;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.carml.engine.RmlMapperException;
import io.carml.jar.runner.input.Rdf4jModelLoader;
import io.carml.jar.runner.option.LoggingOptions;
import io.carml.jar.runner.option.OutputRdfFormats;
import io.carml.jar.runner.output.OutputHandler;
import io.carml.jar.runner.prefix.DefaultNamespacePrefixMapper;
import java.io.PrintWriter;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.ServiceLoader;
import java.util.Set;
import picocli.CommandLine;

/**
 * Entry point that wires the CARML CLI command tree and runs it.
 *
 * <p>
 * Exit-code policy. The split is <em>stage-based</em>: failures detected at the argument or
 * pre-flight stage are reported as {@code USAGE}, while failures that occur once command logic is
 * running are reported as {@code SOFTWARE}. This keeps the meaning of each code stable and
 * predictable for scripting.
 *
 * <table border="1">
 * <caption>Exit codes</caption>
 * <tr>
 * <th>Code</th>
 * <th>Name</th>
 * <th>Meaning</th>
 * </tr>
 * <tr>
 * <td>0</td>
 * <td>{@code OK}</td>
 * <td>Success.</td>
 * </tr>
 * <tr>
 * <td>2</td>
 * <td>{@code USAGE}</td>
 * <td>CLI argument parsing or pre-flight validation errors detected before command logic runs:
 * picocli {@code ParameterException} (unknown option, missing, invalid or unparseable argument) and
 * the explicit pre-flight {@code return USAGE} checks in {@code map}.</td>
 * </tr>
 * <tr>
 * <td>1</td>
 * <td>{@code SOFTWARE}</td>
 * <td>Any failure thrown during command execution: bad or nonexistent paths, unresolvable formats,
 * I/O errors, mapping and engine errors ({@link CarmlJarException}, {@link RmlMapperException}) and
 * unexpected exceptions (bugs).</td>
 * </tr>
 * </table>
 *
 * <p>
 * Execution failures are routed through {@link #handleExecutionException} so that, at default
 * verbosity, a known failure prints a single {@code Error: <message>} line (plus one level of cause
 * for context) with no stack trace. Passing {@code -vv} or higher additionally prints the full
 * trace for known failures. Unexpected exception types are treated as bugs and always print their
 * full trace.
 */
public final class CarmlRunner {

  private CarmlRunner() {}

  public static int execute(String[] args, OutputHandler outputHandler, Set<String> rdfFormats) {
    LoggingOptions.applyVerbosityFromArgs(args);

    var modelLoader = new Rdf4jModelLoader();
    var prefixMapper = new DefaultNamespacePrefixMapper(new ObjectMapper(), new YAMLMapper());
    var configurers = loadConfigurers();
    var outputRdfFormats = new OutputRdfFormats(rdfFormats);
    var mapCommand = new CarmlMapCommand(modelLoader, outputHandler, prefixMapper, configurers);
    var planCommand = new CarmlPlanCommand(modelLoader);

    var commandLine = new CommandLine(new CarmlCommand(), createFactory(outputRdfFormats))
        .setExecutionStrategy(LoggingOptions::executionStrategy)
        .setExecutionExceptionHandler(CarmlRunner::handleExecutionException)
        .addSubcommand("map", mapCommand)
        .addSubcommand("plan", planCommand);

    return commandLine.execute(args);
  }

  /**
   * Picocli execution-exception handler. Known CARML failures ({@link CarmlJarException},
   * {@link RmlMapperException}) — including those wrapped by Reactor — are reported as a single
   * {@code Error:} line, with one level of cause appended for context, and mapped to
   * {@code SOFTWARE}. Unknown exception types are treated as bugs and printed with their full stack
   * trace. At {@code -vv} verbosity or higher the full trace is printed for known failures too.
   */
  static int handleExecutionException(Exception ex, CommandLine commandLine, CommandLine.ParseResult parseResult) {
    PrintWriter err = commandLine.getErr();
    Throwable known = findKnownException(ex);
    if (known == null) {
      // Unexpected exception type — a bug. Always surface the full trace.
      ex.printStackTrace(err);
      err.flush();
      return CommandLine.ExitCode.SOFTWARE;
    }
    err.println("Error: %s".formatted(known.getMessage()));
    Throwable cause = known.getCause();
    if (cause != null && cause.getMessage() != null && !cause.getMessage()
        .equals(known.getMessage())) {
      // One level of cause, for context.
      err.println("Cause: %s".formatted(cause.getMessage()));
    }
    if (isFullTraceRequested(commandLine)) {
      // -vv or more: include the trace even for known exceptions.
      ex.printStackTrace(err);
    }
    err.flush();
    return CommandLine.ExitCode.SOFTWARE;
  }

  /**
   * Walks the cause chain of {@code throwable} and returns the first {@link CarmlJarException} or
   * {@link RmlMapperException} encountered, or {@code null} if none is present. Engine failures may
   * be wrapped by Reactor, so the whole chain is inspected. The walk is bounded against cyclic cause
   * chains by an identity-based visited set: iteration stops as soon as a node has already been seen.
   */
  private static Throwable findKnownException(Throwable throwable) {
    Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    Throwable current = throwable;
    while (current != null && seen.add(current)) {
      if (current instanceof CarmlJarException || current instanceof RmlMapperException) {
        return current;
      }
      current = current.getCause();
    }
    return null;
  }

  /**
   * Returns {@code true} when the user requested verbose output at {@code -vv} level or higher, in
   * which case the full stack trace is printed even for known failures. The verbosity state is read
   * from the root command's {@link LoggingOptions}; the method defaults to {@code false} when the
   * options are unavailable.
   */
  private static boolean isFullTraceRequested(CommandLine commandLine) {
    Object userObject = commandLine.getCommandSpec()
        .root()
        .userObject();
    if (userObject instanceof CarmlCommand carmlCommand) {
      var loggingOptions = carmlCommand.getLoggingOptions();
      if (loggingOptions == null) {
        return false;
      }
      boolean[] verbosity = loggingOptions.getVerbosity();
      return verbosity != null && verbosity.length >= 2;
    }
    return false;
  }

  private static List<RmlMapperConfigurer> loadConfigurers() {
    return ServiceLoader.load(RmlMapperConfigurer.class)
        .stream()
        .map(ServiceLoader.Provider::get)
        .toList();
  }

  private static CommandLine.IFactory createFactory(OutputRdfFormats outputRdfFormats) {
    return new CommandLine.IFactory() {
      @Override
      public <K> K create(Class<K> cls) throws Exception {
        if (cls.isAssignableFrom(OutputRdfFormats.class)) {
          return cls.cast(outputRdfFormats);
        }
        return CommandLine.defaultFactory()
            .create(cls);
      }
    };
  }
}
