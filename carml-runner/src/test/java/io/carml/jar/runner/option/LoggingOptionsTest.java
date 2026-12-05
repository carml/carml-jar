package io.carml.jar.runner.option;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Guards the verbosity-to-log-level plumbing.
 *
 * <p>
 * The reason it reads verbosity off the raw arguments rather than the parsed ones: {@code
 * log4j2.xml} substitutes {@link LoggingOptions#LOG_LEVEL_PROPERTY} into the {@code io.carml}
 * level, and a {@code LoggerContext} fixes its levels when it parses that file. The shaded jar runs
 * with more than one context, so a level applied after parsing only ever reaches some of them —
 * which is why {@code -v} used to print {@code io.carml.engine} messages while every {@code
 * io.carml.jar.runner} message, including the statement count, was dropped at any verbosity.
 * Setting the property before anything logs is what covers every context.
 */
class LoggingOptionsTest {

  private String saved;

  @BeforeEach
  void captureProperty() {
    saved = System.getProperty(LoggingOptions.LOG_LEVEL_PROPERTY);
  }

  @AfterEach
  void restoreProperty() {
    if (saved == null) {
      System.clearProperty(LoggingOptions.LOG_LEVEL_PROPERTY);
    } else {
      System.setProperty(LoggingOptions.LOG_LEVEL_PROPERTY, saved);
    }
  }

  private static String levelFor(String... args) {
    LoggingOptions.applyVerbosityFromArgs(args);
    return System.getProperty(LoggingOptions.LOG_LEVEL_PROPERTY);
  }

  @Test
  @DisplayName("no verbosity flag leaves logging at ERROR")
  void noFlags_yieldError() {
    assertThat(levelFor("map", "-m", "mapping.ttl", "-o", "out.nt")).isEqualTo("ERROR");
  }

  @Test
  @DisplayName("each additional v raises the level one step")
  void repeatedFlags_raiseTheLevel() {
    assertThat(levelFor("map", "-v")).isEqualTo("INFO");
    assertThat(levelFor("map", "-vv")).isEqualTo("DEBUG");
    assertThat(levelFor("map", "-vvv")).isEqualTo("TRACE");
    assertThat(levelFor("map", "-vvvv")).isEqualTo("TRACE");
  }

  @Test
  @DisplayName("clustered, repeated and long forms all count the same")
  void formsAreEquivalent() {
    assertThat(levelFor("map", "-v", "-v")).isEqualTo("DEBUG");
    assertThat(levelFor("map", "--verbose", "--verbose")).isEqualTo("DEBUG");
    assertThat(levelFor("map", "-v", "--verbose")).isEqualTo("DEBUG");
    assertThat(levelFor("map", "-vv")).isEqualTo("DEBUG");
  }

  @Test
  @DisplayName("other options are not mistaken for verbosity")
  void otherOptionsDoNotCount() {
    // The parser looks at raw tokens, so anything that merely contains a v must not register —
    // otherwise a routine invocation would silently turn on debug logging.
    assertThat(levelFor("map", "-o", "out.nt", "--dedup", "full", "-E", "reactive")).isEqualTo("ERROR");
    assertThat(levelFor("map", "-m", "verbose.ttl")).isEqualTo("ERROR");
    assertThat(levelFor("map", "--evaluator", "reactive")).isEqualTo("ERROR");

    // Only an all-v cluster counts. This CLI already has multi-character short options (-rsl), so a
    // future one containing a v would otherwise switch debug logging on for every user of it.
    assertThat(levelFor("map", "-rsl", "src")).isEqualTo("ERROR");
    assertThat(levelFor("map", "-vx")).isEqualTo("ERROR");
    assertThat(levelFor("map", "-xv")).isEqualTo("ERROR");
  }

  @Test
  @DisplayName("the property is set even when no arguments are given at all")
  void emptyArgs_stillSetsTheProperty() {
    assertThat(levelFor()).isEqualTo("ERROR");
  }
}
