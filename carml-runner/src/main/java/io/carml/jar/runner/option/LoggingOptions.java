package io.carml.jar.runner.option;

import static picocli.CommandLine.Spec.Target.MIXEE;

import io.carml.jar.runner.CarmlCommand;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.impl.Log4jContextFactory;
import picocli.CommandLine;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParseResult;
import picocli.CommandLine.Spec;

public class LoggingOptions {

  public static final String CARML_LOGGER = "io.carml";

  /**
   * Substituted into the {@code io.carml} level in {@code log4j2.xml}.
   */
  public static final String LOG_LEVEL_PROPERTY = "carml.log.level";

  @Spec(MIXEE)
  CommandSpec targetCommand;

  boolean[] verbosity = new boolean[0];

  @Option(names = {"-v", "--verbose"}, order = OptionOrder.VERBOSITY_ORDER,
      description = {"Specify multiple -v or --verbose options to increase verbosity.",
          "For example `-v -v`, or `-vv` or `--verbose --verbose`"})
  public void setVerbosity(boolean[] verbosity) {
    getTopLevelCommandLoggingOptions(targetCommand).verbosity = verbosity;
  }

  public boolean[] getVerbosity() {
    return getTopLevelCommandLoggingOptions(targetCommand).verbosity;
  }

  private static LoggingOptions getTopLevelCommandLoggingOptions(CommandSpec commandSpec) {
    return ((CarmlCommand) commandSpec.root()
        .userObject()).getLoggingOptions();
  }

  /**
   * Publishes the verbosity implied by {@code args} as {@link #LOG_LEVEL_PROPERTY}, which
   * {@code log4j2.xml} substitutes into the {@code io.carml} level.
   *
   * <p>
   * Must be called before anything logs. A {@link LoggerContext} fixes its levels when it parses the
   * configuration, so a property set later is simply not seen by contexts that already exist — and
   * this application has more than one of them.
   *
   * @param args the raw command-line arguments
   */
  public static void applyVerbosityFromArgs(String[] args) {
    var verbosity = 0;
    for (var arg : args) {
      if ("--verbose".equals(arg)) {
        verbosity++;
      } else if (arg.length() > 1 && arg.charAt(0) == '-' && arg.charAt(1) != '-' && arg.chars()
          .skip(1)
          .allMatch(c -> c == 'v')) {
        // A short cluster: -v, -vv, -vvv each count once per v, matching picocli's boolean[] arity.
        verbosity += arg.length() - 1;
      }
    }
    System.setProperty(LOG_LEVEL_PROPERTY, levelFor(verbosity).name());
  }

  public static int executionStrategy(ParseResult parseResult) {
    getTopLevelCommandLoggingOptions(parseResult.commandSpec()).configureLoggers();
    return new CommandLine.RunLast().execute(parseResult);
  }

  /**
   * Raises the {@code io.carml} log level to match {@code -v} verbosity, in <em>every</em> live
   * logger context.
   *
   * <p>
   * Applying it to one context is not enough, and that was a real defect: the shaded jar runs with
   * <b>two</b> {@code LoggerContext}s — log4j2 initializes one before the application class loader is
   * established ({@code name=Default}) and one keyed on that loader afterwards. {@code
   * LoggerContext.getContext(false)} returns only one of them, so {@code -v} was lowering the
   * threshold in a context the CLI's own classes do not belong to. The symptom was that {@code
   * io.carml.engine.*} messages appeared at {@code -v} while every {@code io.carml.jar.runner.*}
   * message — including {@code "Generated N statements."} — was dropped at any verbosity, since the
   * runner's classes had been loaded into the other context. It reads as dead code and is not:
   * forcing a permissive config externally shows the statements executing and their values correct.
   *
   * <p>
   * Fixing the split itself is a packaging change; setting the level everywhere sidesteps it, and is
   * correct regardless of how many contexts a future packaging produces.
   */
  public void configureLoggers() {
    Level level = getTopLevelCommandLoggingOptions(targetCommand).calculateLogLevel();

    // Two halves, and both are needed. The property is what log4j2.xml substitutes into the io.carml
    // level, so any context created from here on parses the requested verbosity directly — that
    // covers the context the mapping engine's classes end up in, which does not exist yet.
    System.setProperty(LOG_LEVEL_PROPERTY, level.name());

    // Contexts that already exist parsed the file before the property was set, so they are told
    // directly. Doing only this was the original defect in a subtler form: it reaches whichever
    // contexts happen to exist now, which is not all of them.
    for (LoggerContext loggerContext : liveLoggerContexts()) {
      LoggerConfig carmlLoggerConfig = loggerContext.getConfiguration()
          .getLoggerConfig(CARML_LOGGER);
      // Only ever raise verbosity: an explicit configuration that is already more permissive than
      // the requested level is left alone, which is the behaviour this method has always had.
      if (carmlLoggerConfig.getLevel()
          .isMoreSpecificThan(level)) {
        carmlLoggerConfig.setLevel(level);
      }
      loggerContext.updateLoggers();
    }
  }

  /**
   * Every {@link LoggerContext} this process has, as a union of two sources that do not contain each
   * other.
   *
   * <p>
   * {@code LoggerContext.getContext(false)} returns the ambient context for the caller, and the
   * context selector enumerates the ones log4j2 is tracking — and in the shaded jar those differ.
   * Using only the selector silently stopped configuring the context the mapping engine's loggers
   * live in; using only the ambient one was the original defect, which left the CLI's own loggers
   * unconfigured. Both, de-duplicated by identity, is what covers the process.
   *
   * @return the contexts to apply the level to
   */
  private static Collection<LoggerContext> liveLoggerContexts() {
    Collection<LoggerContext> contexts = Collections.newSetFromMap(new IdentityHashMap<>());
    contexts.add(LoggerContext.getContext(false));
    if (LogManager.getFactory() instanceof Log4jContextFactory factory) {
      contexts.addAll(factory.getSelector()
          .getLoggerContexts());
    }
    return contexts;
  }

  private Level calculateLogLevel() {
    return levelFor(getVerbosity().length);
  }

  private static Level levelFor(int verbosity) {
    return switch (verbosity) {
      case 0 -> Level.ERROR;
      case 1 -> Level.INFO;
      case 2 -> Level.DEBUG;
      default -> Level.TRACE;
    };
  }
}
