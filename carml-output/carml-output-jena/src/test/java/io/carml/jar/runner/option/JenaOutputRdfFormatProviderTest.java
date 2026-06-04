package io.carml.jar.runner.option;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class JenaOutputRdfFormatProviderTest {

  @Test
  void givenProvider_whenRdfFormats_thenReturnRdfFormats() {
    // When
    var rdfFormats = JenaOutputRdfFormatProvider.rdfFormats();

    // Then
    assertThat(rdfFormats).contains("nq");
  }
}
