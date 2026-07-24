package io.carml.jar.runner;

import static org.assertj.core.api.Assertions.assertThat;

import io.carml.jar.runner.option.LoggingOptions;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.ConsoleAppender;
import org.apache.logging.log4j.core.config.ConfigurationSource;
import org.apache.logging.log4j.core.config.xml.XmlConfiguration;
import org.junit.jupiter.api.Test;

/**
 * Configuration-invariant guard over the packaged {@code log4j2.xml}. The CLI writes RDF data to
 * {@code System.out}, so any log appender that also targets {@code System.out} would silently
 * interleave log lines into the piped RDF. These tests inspect the packaged configuration directly
 * — rather than runtime streams — so they remain immune to the file-descriptor capture behavior
 * that makes in-process stream-capture assertions pass against a broken configuration.
 */
class Log4j2StdoutSafetyTest {

  /**
   * Parses the packaged {@code log4j2.xml} into a detached
   * {@link org.apache.logging.log4j.core.LoggerContext} so assertions run against the configuration
   * on the classpath, never against the mutable running logging context that other tests adjust
   * levels on.
   */
  private XmlConfiguration loadPackagedConfiguration() throws IOException {
    try (InputStream configStream = getClass().getClassLoader()
        .getResourceAsStream("log4j2.xml")) {
      assertThat(configStream).as("packaged log4j2.xml must be present on the classpath")
          .isNotNull();
      var configuration =
          new XmlConfiguration(new LoggerContext("stdout-safety-test"), new ConfigurationSource(configStream));
      configuration.initialize();
      return configuration;
    }
  }

  @Test
  void packagedConfig_declaresNoConsoleAppenderTargetingStdout() throws IOException {
    var configuration = loadPackagedConfiguration();

    var consoleAppenders = configuration.getAppenders()
        .values()
        .stream()
        .filter(ConsoleAppender.class::isInstance)
        .map(ConsoleAppender.class::cast)
        .toList();

    assertThat(consoleAppenders).as("packaged log4j2.xml must declare at least one Console appender")
        .isNotEmpty();
    assertThat(consoleAppenders).as("no Console appender may target SYSTEM_OUT: the CLI writes RDF data to stdout")
        .allSatisfy(appender -> assertThat(appender.getTarget()).isEqualTo(ConsoleAppender.Target.SYSTEM_ERR));
  }

  @Test
  void packagedConfig_carmlAndRootLoggersReferenceOnlyStderrAppenders() throws IOException {
    var configuration = loadPackagedConfiguration();

    var carmlLoggerConfig = configuration.getLoggerConfig(LoggingOptions.CARML_LOGGER);
    assertThat(carmlLoggerConfig.getName())
        .as("io.carml must resolve to its own LoggerConfig, not a silent parent-fallback to root")
        .isEqualTo(LoggingOptions.CARML_LOGGER);

    var loggerConfigs = List.of(carmlLoggerConfig, configuration.getRootLogger());

    for (var loggerConfig : loggerConfigs) {
      var appenderRefs = loggerConfig.getAppenderRefs();
      assertThat(appenderRefs).as("logger '%s' must reference at least one appender", loggerConfig.getName())
          .isNotEmpty();

      for (var appenderRef : appenderRefs) {
        var appender = configuration.getAppender(appenderRef.getRef());
        assertThat(appender)
            .as("appender '%s' referenced by logger '%s' must be a Console appender", appenderRef.getRef(),
                loggerConfig.getName())
            .isInstanceOf(ConsoleAppender.class);
        assertThat(((ConsoleAppender) appender).getTarget())
            .as("appender '%s' referenced by logger '%s' must target SYSTEM_ERR", appenderRef.getRef(),
                loggerConfig.getName())
            .isEqualTo(ConsoleAppender.Target.SYSTEM_ERR);
      }
    }
  }
}
