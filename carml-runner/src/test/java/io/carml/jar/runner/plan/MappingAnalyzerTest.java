package io.carml.jar.runner.plan;

import static org.assertj.core.api.Assertions.assertThat;

import io.carml.engine.MappingResolver;
import io.carml.util.RmlMappingLoader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class MappingAnalyzerTest {

  private static final String REACTIVE = "reactive";

  private static final String IN_PROCESS_DB = "in-process-db";

  @Nested
  class RecommendEvaluator {

    // --- Not DuckDB compatible ---

    @Test
    void notCompatible_noJoins_noRows() {
      assertThat(recommend(false, false, null, null)).isEqualTo(REACTIVE);
    }

    @Test
    void notCompatible_noJoins_smallRows() {
      assertThat(recommend(false, false, 100L, null)).isEqualTo(REACTIVE);
    }

    @Test
    void notCompatible_noJoins_largeRows() {
      assertThat(recommend(false, false, 1_000_000L, null)).isEqualTo(REACTIVE);
    }

    @Test
    void notCompatible_withJoins_largeRows() {
      assertThat(recommend(false, true, 1_000_000L, 1_000_000L)).isEqualTo(REACTIVE);
    }

    // --- Compatible, no joins ---

    @Test
    void compatible_noJoins_noRows() {
      assertThat(recommend(true, false, null, null)).isEqualTo(REACTIVE);
    }

    @Test
    void compatible_noJoins_smallRows() {
      assertThat(recommend(true, false, 50L, null)).isEqualTo(REACTIVE);
    }

    @Test
    void compatible_noJoins_atThreshold() {
      assertThat(recommend(true, false, 100_000L, null)).isEqualTo(REACTIVE);
    }

    @Test
    void compatible_noJoins_aboveThreshold() {
      assertThat(recommend(true, false, 100_001L, null)).isEqualTo(IN_PROCESS_DB);
    }

    @Test
    void compatible_noJoins_largeRows() {
      assertThat(recommend(true, false, 10_000_000L, null)).isEqualTo(IN_PROCESS_DB);
    }

    // --- Compatible, with joins, own source size ---

    @Test
    void compatible_withJoins_unknownRows_unknownParent() {
      assertThat(recommend(true, true, null, null)).isEqualTo(IN_PROCESS_DB);
    }

    @Test
    void compatible_withJoins_smallRows_noParentInfo() {
      assertThat(recommend(true, true, 50L, null)).isEqualTo(IN_PROCESS_DB);
    }

    @Test
    void compatible_withJoins_smallRows_smallParent() {
      assertThat(recommend(true, true, 50L, 50L)).isEqualTo(REACTIVE);
    }

    @Test
    void compatible_withJoins_atThreshold_smallParent() {
      assertThat(recommend(true, true, 100_000L, 50L)).isEqualTo(REACTIVE);
    }

    @Test
    void compatible_withJoins_aboveThreshold_smallParent() {
      assertThat(recommend(true, true, 100_001L, 50L)).isEqualTo(IN_PROCESS_DB);
    }

    @Test
    void compatible_withJoins_largeRows_smallParent() {
      assertThat(recommend(true, true, 1_000_000L, 50L)).isEqualTo(IN_PROCESS_DB);
    }

    // --- Compatible, with joins, parent source size ---

    @Test
    void compatible_withJoins_smallRows_largeParent() {
      assertThat(recommend(true, true, 9L, 1_000_000L)).isEqualTo(IN_PROCESS_DB);
    }

    @Test
    void compatible_withJoins_smallRows_parentAtThreshold() {
      assertThat(recommend(true, true, 9L, 100_000L)).isEqualTo(REACTIVE);
    }

    @Test
    void compatible_withJoins_smallRows_parentAboveThreshold() {
      assertThat(recommend(true, true, 9L, 100_001L)).isEqualTo(IN_PROCESS_DB);
    }

    @Test
    void compatible_withJoins_smallRows_unknownParent() {
      // Unknown parent size with small own source — prefer DuckDB for safety
      assertThat(recommend(true, true, 9L, null)).isEqualTo(IN_PROCESS_DB);
    }

    @Test
    void compatible_withJoins_unknownRows_largeParent() {
      assertThat(recommend(true, true, null, 1_000_000L)).isEqualTo(IN_PROCESS_DB);
    }

    @Test
    void compatible_withJoins_unknownRows_smallParent() {
      // Own source unknown — prefer DuckDB for safety even if parent is small
      assertThat(recommend(true, true, null, 50L)).isEqualTo(IN_PROCESS_DB);
    }

    // --- Compatible, with joins, both large ---

    @Test
    void compatible_withJoins_largeRows_largeParent() {
      assertThat(recommend(true, true, 500_000L, 1_000_000L)).isEqualTo(IN_PROCESS_DB);
    }

    @Test
    void compatible_withJoins_largeRows_evenLargerParent() {
      assertThat(recommend(true, true, 100_001L, 999_999_999L)).isEqualTo(IN_PROCESS_DB);
    }

    // --- Edge cases ---

    @Test
    void compatible_noJoins_zeroRows() {
      assertThat(recommend(true, false, 0L, null)).isEqualTo(REACTIVE);
    }

    @Test
    void compatible_withJoins_zeroRows_zeroParent() {
      assertThat(recommend(true, true, 0L, 0L)).isEqualTo(REACTIVE);
    }

    @Test
    void compatible_withJoins_oneRow_oneParentRow() {
      assertThat(recommend(true, true, 1L, 1L)).isEqualTo(REACTIVE);
    }

    private static String recommend(boolean compatible, boolean hasJoins, Long estimatedRows, Long maxJoinRows) {
      return MappingAnalyzer.recommendEvaluator(compatible, hasJoins, estimatedRows, maxJoinRows);
    }
  }

  @Nested
  class TriplesMapWithoutLogicalSource {

    @Test
    void analyze_reportsNoSourceAndNoDirectSerialization() throws IOException {
      var turtle = """
          @prefix rml: <http://w3id.org/rml/> .
          @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
          @prefix ex: <http://example.com/> .

          ex:TriplesMap a rml:TriplesMap ;
            rml:subjectMap [ rml:constant ex:Gaston ] ;
            rml:predicateObjectMap [ rml:predicate rdfs:label ; rml:object "Gaston Lagaffe" ] .
          """;

      MappingAnalyzer.MappingAnalysis analysis;
      try (var mappingStream = new ByteArrayInputStream(turtle.getBytes(StandardCharsets.UTF_8))) {
        var triplesMaps = RmlMappingLoader.build()
            .load(RDFFormat.TURTLE, mappingStream);
        analysis = MappingAnalyzer.analyze(triplesMaps, MappingResolver.resolve(triplesMaps));
      }

      assertThat(analysis.sources()).isEmpty();
      assertThat(analysis.views()).singleElement()
          .satisfies(view -> {
            assertThat(view.sourceId()).isEqualTo(MappingAnalyzer.NO_SOURCE);
            assertThat(view.directSerializationEligibleFormats()).isEmpty();
            assertThat(view.directSerialization()).isEqualTo("no — the triples map has no logical source");
            assertThat(view.recommendedEvaluator()).isEqualTo("reactive");
          });
    }
  }
}
