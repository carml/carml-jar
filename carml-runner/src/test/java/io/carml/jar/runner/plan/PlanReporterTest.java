package io.carml.jar.runner.plan;

import static org.assertj.core.api.Assertions.assertThat;

import io.carml.jar.runner.plan.MappingAnalyzer.AnnotationInfo;
import io.carml.jar.runner.plan.MappingAnalyzer.DecompositionInfo;
import io.carml.jar.runner.plan.MappingAnalyzer.JoinInfo;
import io.carml.jar.runner.plan.MappingAnalyzer.MappingAnalysis;
import io.carml.jar.runner.plan.MappingAnalyzer.SourceAnalysis;
import io.carml.jar.runner.plan.MappingAnalyzer.ViewAnalysis;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class PlanReporterTest {

  private static final JoinInfo NO_JOINS = new JoinInfo(0, 0, false);

  private static final AnnotationInfo NO_ANNOTATIONS = new AnnotationInfo(0, 0, 0, 0, List.of());

  private static final DecompositionInfo NO_DECOMPOSITION = new DecompositionInfo(false, 1);

  @Nested
  class RecommendedCommand {

    @Test
    void viewWithoutSource_reportsNoSource() {
      var analysis = analysisWithViews(
          new ViewAnalysis("TM1", MappingAnalyzer.NO_SOURCE, 0, 1, NO_JOINS, NO_ANNOTATIONS, NO_DECOMPOSITION, "none",
              false, "reactive", List.of(), "no — the triples map has no logical source", List.of()));

      var output = report(analysis);

      assertThat(output).contains("Source: none")
          .doesNotContain("Source: [")
          .contains("Direct serialization (nt): not taken — TM1 ineligible");
    }

    @Test
    void allReactive_recommendsExplicitReactiveFlag() {
      var analysis = analysisWithViews(view("TM1", "1", "reactive"), view("TM2", "2", "reactive"));

      var output = report(analysis);

      assertThat(output).contains("-E reactive")
          .doesNotContain("-E in-process-db")
          .contains("All TriplesMaps recommended for reactive evaluator.");
    }

    @Test
    void allInProcessDb_recommendsExplicitInProcessDbFlag() {
      var analysis = analysisWithViews(view("TM1", "1", "in-process-db"), view("TM2", "2", "in-process-db"));

      var output = report(analysis);

      assertThat(output).contains("-E in-process-db")
          .doesNotContain("-E reactive")
          .contains("All TriplesMaps recommended for in-process DB evaluator.");
    }

    @Test
    void mixed_omitsEvaluatorFlag() {
      var analysis = analysisWithViews(view("TM1", "1", "reactive"), view("TM2", "2", "in-process-db"));

      var output = report(analysis);

      assertThat(output).doesNotContain("-E reactive")
          .doesNotContain("-E in-process-db")
          .contains("Mixed evaluators recommended: 1 reactive, 1 in-process-db.")
          .contains("Use auto mode (default) to select the best evaluator per TriplesMap.");
    }

    @Test
    void mixed_multipleOfEach_showsCounts() {
      var analysis = analysisWithViews(view("TM1", "1", "reactive"), view("TM2", "2", "reactive"),
          view("TM3", "3", "reactive"), view("TM4", "4", "in-process-db"));

      var output = report(analysis);

      assertThat(output).contains("Mixed evaluators recommended: 3 reactive, 1 in-process-db.");
    }

    @Test
    void singleReactiveView_recommendsReactive() {
      var analysis = analysisWithViews(view("TM1", "1", "reactive"));

      var output = report(analysis);

      assertThat(output).contains("-E reactive");
    }

    @Test
    void singleInProcessDbView_recommendsInProcessDb() {
      var analysis = analysisWithViews(view("TM1", "1", "in-process-db"));

      var output = report(analysis);

      assertThat(output).contains("-E in-process-db");
    }
  }

  @Nested
  class DirectSerialization {

    @Test
    void report_statesDirectSerializationEligibilityPerView() {
      var analysis = analysisWithViews(view("TM1", "1", "in-process-db"));

      var output = report(analysis);

      assertThat(output).contains("Direct serialization: " + DIRECT_SERIALIZATION);
      assertThat(output.lines()
          .filter(line -> line.contains("Direct serialization:"))
          .count()).isEqualTo(1);
    }

    @Test
    void report_namesTheIneligibleView_regardlessOfHowTheDescriptionIsWorded() {
      var analysis = analysisWithViews(view("TM1", "1", "in-process-db"), ineligibleView("TM2", "1", "in-process-db"));

      var output = report(analysis);

      assertThat(output).as("the all-or-nothing summary must follow the verdict, not the wording")
          .contains("Direct serialization (nt): not taken — TM2 ineligible (all-or-nothing)")
          .contains("Direct serialization (nq): not taken — TM2 ineligible (all-or-nothing)");
    }

    /**
     * A named graph map is eligible for {@code nq} and not for {@code nt}. Reported as one verdict
     * across both formats, this view read "eligible" while every {@code -F nt} run fell back.
     */
    @Test
    void report_namesTheView_forTheFormatItIsIneligibleFor() {
      var analysis = analysisWithViews(view("TM1", "1", "in-process-db"), nquadsOnlyView("TM2", "1"));

      var output = report(analysis);

      assertThat(output).contains("Direct serialization (nt): not taken — TM2 ineligible (all-or-nothing)")
          .doesNotContain("Direct serialization (nq): not taken");
    }
  }

  @Nested
  class SpillToDisk {

    @Test
    void largeSource_recommendsSpill() {
      var sources = List.of(source("1", "data.csv", 200_000L));
      var views = List.of(view("TM1", "1", "in-process-db"));
      var analysis = new MappingAnalysis(sources, views);

      var output = report(analysis);

      assertThat(output).contains("--spill-to-disk");
    }

    @Test
    void smallSource_noSpill() {
      var sources = List.of(source("1", "data.csv", 100L));
      var views = List.of(view("TM1", "1", "reactive"));
      var analysis = new MappingAnalysis(sources, views);

      var output = report(analysis);

      assertThat(output).doesNotContain("--spill-to-disk");
    }

    @Test
    void joinsWithUnknownRows_recommendsSpill() {
      var sources = List.of(source("1", "data.csv", null));
      var views = List.of(viewWithJoins("TM1", "1", "in-process-db", 1, 0));
      var analysis = new MappingAnalysis(sources, views);

      var output = report(analysis);

      assertThat(output).contains("--spill-to-disk");
    }

    @Test
    void joinsWithSmallKnownRows_noSpill() {
      var sources = List.of(source("1", "data.csv", 100L));
      var views = List.of(viewWithJoins("TM1", "1", "reactive", 1, 0));
      var analysis = new MappingAnalysis(sources, views);

      var output = report(analysis);

      assertThat(output).doesNotContain("--spill-to-disk");
    }

    @Test
    void joinsWithMediumRows_recommendsSpill() {
      var sources = List.of(source("1", "data.csv", 50_000L));
      var views = List.of(viewWithJoins("TM1", "1", "in-process-db", 1, 0));
      var analysis = new MappingAnalysis(sources, views);

      var output = report(analysis);

      assertThat(output).contains("--spill-to-disk");
    }
  }

  @Nested
  class MappingFiles {

    @Test
    void includesMappingFile() {
      var analysis = analysisWithViews(view("TM1", "1", "reactive"));

      var output = reportWithFiles(analysis, List.of("mapping.ttl"), null);

      assertThat(output).contains("-m mapping.ttl");
    }

    @Test
    void includesMultipleMappingFiles() {
      var analysis = analysisWithViews(view("TM1", "1", "reactive"));

      var output = reportWithFiles(analysis, List.of("a.ttl", "b.ttl"), null);

      assertThat(output).contains("-m a.ttl -m b.ttl");
    }

    @Test
    void includesRelativeSourceLocation() {
      var analysis = analysisWithViews(view("TM1", "1", "reactive"));

      var output = reportWithFiles(analysis, List.of("mapping.ttl"), "/data");

      assertThat(output).contains("-rsl /data");
    }

    @Test
    void omitsRelativeSourceLocationWhenNull() {
      var analysis = analysisWithViews(view("TM1", "1", "reactive"));

      var output = reportWithFiles(analysis, List.of("mapping.ttl"), null);

      assertThat(output).doesNotContain("-rsl");
    }
  }

  // --- Helpers ---

  private static MappingAnalysis analysisWithViews(ViewAnalysis... views) {
    var sources = List.of(source("1", "data.csv", 100L));
    return new MappingAnalysis(sources, List.of(views));
  }

  private static final String DIRECT_SERIALIZATION = "eligible for nt, nq (assuming plain string source columns)";

  private static SourceAnalysis source(String id, String name, Long rows) {
    return new SourceAnalysis(id, name, "CSV", "CSV", name, rows);
  }

  private static ViewAnalysis view(String name, String sourceId, String evaluator) {
    return new ViewAnalysis(name, sourceId, 5, 3, NO_JOINS, NO_ANNOTATIONS, NO_DECOMPOSITION, "none", true, evaluator,
        List.of(), DIRECT_SERIALIZATION, List.of("nt", "nq"));
  }

  /**
   * The description deliberately does not start with "no": the verdict is the format set, not the
   * prose.
   */
  private static ViewAnalysis ineligibleView(String name, String sourceId, String evaluator) {
    return new ViewAnalysis(name, sourceId, 5, 3, NO_JOINS, NO_ANNOTATIONS, NO_DECOMPOSITION, "none", true, evaluator,
        List.of(), "ineligible — function valued term map", List.of());
  }

  /** Eligible for N-Quads only, the shape a named graph map produces. */
  private static ViewAnalysis nquadsOnlyView(String name, String sourceId) {
    return new ViewAnalysis(name, sourceId, 5, 3, NO_JOINS, NO_ANNOTATIONS, NO_DECOMPOSITION, "none", true,
        "in-process-db", List.of(), "eligible for nq (assuming plain string source columns)", List.of("nq"));
  }

  private static ViewAnalysis viewWithJoins(String name, String sourceId, String evaluator, int leftJoins,
      int innerJoins) {
    var joins = new JoinInfo(leftJoins, innerJoins, false);
    return new ViewAnalysis(name, sourceId, 5, 3, joins, NO_ANNOTATIONS, NO_DECOMPOSITION, "none", true, evaluator,
        List.of(), DIRECT_SERIALIZATION, List.of("nt", "nq"));
  }

  private static String report(MappingAnalysis analysis) {
    return reportWithFiles(analysis, List.of("mapping.ttl"), null);
  }

  private static String reportWithFiles(MappingAnalysis analysis, List<String> mappingFiles,
      String relativeSourceLocation) {
    var baos = new ByteArrayOutputStream();
    var out = new PrintStream(baos, true, StandardCharsets.UTF_8);
    new PlanReporter(out).report(analysis, mappingFiles, relativeSourceLocation);
    return baos.toString(StandardCharsets.UTF_8);
  }
}
