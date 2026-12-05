package io.carml.jar.runner;

import io.carml.jar.runner.output.OutputHandler;
import java.io.OutputStream;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.stream.Collectors;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.RDFWriterRegistry;
import org.jspecify.annotations.NonNull;
import reactor.core.publisher.Flux;

/**
 * Test-only entry point mirroring {@link CarmlRunner} production wiring, but injecting an
 * {@link OutputHandler} that inherits the default byte-streaming behavior so real pre-encoded
 * N-Quads are written to {@code System.out}. The CLI logging safety test forks this class as a
 * separate JVM so that {@code System.out} and {@code System.err} are genuine OS pipes, which is the
 * only faithful way to observe how the packaged log4j2 configuration routes log events relative to
 * emitted RDF data.
 */
public final class TestCliMain {

  private TestCliMain() {}

  public static void main(String[] args) {
    var rdfFormats = RDFWriterRegistry.getInstance()
        .getKeys()
        .stream()
        .map(RDFFormat::getDefaultFileExtension)
        .collect(Collectors.toCollection(LinkedHashSet::new));

    var outputHandler = new OutputHandler() {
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
    };

    System.exit(CarmlRunner.execute(args, outputHandler, rdfFormats));
  }
}
