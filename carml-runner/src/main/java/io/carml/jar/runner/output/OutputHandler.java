package io.carml.jar.runner.output;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import lombok.NonNull;
import org.eclipse.rdf4j.model.Statement;
import reactor.core.publisher.Flux;

public interface OutputHandler {

  /**
   * RDF format names that support byte-level streaming (one encoded triple/quad per byte array).
   * These formats have line-based syntax (N-Triples, N-Quads) and can be serialized without buffering
   * the full model.
   */
  Set<String> BYTE_STREAMING_FORMATS = Set.of("nt", "nq");

  /**
   * Write a {@link Flux} of {@link Statement}s to the provided {@link OutputStream} as RDF in the
   * referenced RDF format in a pretty fashion.
   *
   * @param statementFlux The {@link Flux} of {@link Statement}s.
   * @param rdfFormat The RDF format reference.
   * @param namespaces The namespaces toe apply.
   * @param outputStream The {@link OutputStream}.
   * @return the number of statements written.
   */
  long outputPretty(@NonNull Flux<Statement> statementFlux, @NonNull String rdfFormat,
      @NonNull Map<String, String> namespaces, @NonNull OutputStream outputStream);


  /**
   * Write a {@link Flux} of {@link Statement}s to the provided {@link OutputStream} as RDF in the
   * referenced RDF format in a streaming fashion.
   *
   * @param statementFlux The {@link Flux} of {@link Statement}s.
   * @param rdfFormat The RDF format reference.
   * @param namespaces The namespaces toe apply.
   * @param outputStream The {@link OutputStream}.
   * @return the number of statements written.
   */
  long outputStreaming(@NonNull Flux<Statement> statementFlux, @NonNull String rdfFormat,
      @NonNull Map<String, String> namespaces, @NonNull OutputStream outputStream);

  /**
   * Determines whether the given RDF format reference is streamable taking into account the value of
   * {@code pretty}.
   *
   * <p>
   * Returns {@code true} if and only if a registered {@link io.carml.output.RdfSerializerProvider}
   * supports the combination {@code (rdfFormat, STREAMING)}. Returns {@code false} in the following
   * cases:
   * <ul>
   * <li>{@code pretty} is {@code true}: pretty output always buffers via a model serializer and is
   * therefore never streaming.</li>
   * <li>{@code rdfFormat} is not recognized by any registered provider.</li>
   * <li>No registered provider supports the format in {@link io.carml.output.SerializerMode#STREAMING
   * STREAMING} mode (for example, block-structured Jena-only formats such as RDF/XML, JSON-LD and N3,
   * or formats like TriX / BinaryRDF for which Rio exposes only pretty/full-model writers).</li>
   * </ul>
   *
   * <p>
   * Callers should treat a {@code false} result as a signal to fall through to pretty-mode output.
   * The actual write will fail fast with {@link IllegalArgumentException} (thrown by
   * {@link io.carml.output.RdfSerializerFactory#selectProvider(String, io.carml.output.SerializerMode)})
   * if no registered provider supports the requested format in any mode.
   *
   * @param rdfFormat The RDF format reference.
   * @param pretty The {@code boolean} value.
   * @return {@code boolean} value indicating streamability.
   */
  boolean isFormatStreamable(@NonNull String rdfFormat, boolean pretty);

  /**
   * Write a {@link Flux} of pre-encoded byte arrays to the provided {@link OutputStream}. Each
   * emitted array is either a single encoded triple/quad line or a multi-line chunk (N-Triples or
   * N-Quads); both are written verbatim. This bypasses {@link Statement} object creation entirely for
   * maximum throughput.
   *
   * @param byteFlux The {@link Flux} of encoded byte arrays.
   * @param outputStream The {@link OutputStream}.
   * @return the number of triples/quads written (counted by line terminators, so correct whether the
   *         flux emits per-line or per-chunk).
   *
   * @implNote <b>Override the three-argument overload, not this one.</b> Production code calls only
   *           that one, so an implementation that overrides this method is silently bypassed rather
   *           than failing to compile — which has already happened once, to a test stub.
   */
  default long outputStreamingBytes(@NonNull Flux<byte[]> byteFlux, @NonNull OutputStream outputStream) {
    return outputStreamingBytes(byteFlux, outputStream, null);
  }

  /**
   * Writes every emitted array to {@code outputStream} and returns the number of triples/quads
   * written.
   *
   * <p>
   * When {@code reportedLineCount} is given, that value is returned and the output is not scanned —
   * the encoder already counted the lines it wrote, and re-deriving the same number by walking every
   * byte looking for {@code 0x0A} costs a second pass over the whole output (measured: 55 ms for 436
   * MB, ~172 ms for 1.36 GB). Pass {@code null} to fall back to counting terminators, which is what a
   * truncated flux needs: the engine reports counts at production, so a {@code take(n)} or a
   * cancelling subscriber can leave the reported total ahead of what was actually written.
   *
   * @param byteFlux the encoded output.
   * @param outputStream The {@link OutputStream}.
   * @param reportedLineCount supplies the producer's line count, or {@code null} to count terminators
   *        in the written bytes.
   * @return the number of triples/quads written.
   */
  default long outputStreamingBytes(@NonNull Flux<byte[]> byteFlux, @NonNull OutputStream outputStream,
      LongSupplier reportedLineCount) {
    var written = byteFlux.doOnNext(encodedChunk -> {
      try {
        outputStream.write(encodedChunk);
      } catch (IOException e) {
        throw new UncheckedIOException("Error writing byte output", e);
      }
    });

    // Two terminal operators rather than one reduce with a dead accumulator: when the producer
    // supplies the count there is nothing to fold, and then() says so.
    Long scanned = reportedLineCount == null
        ? written.reduce(0L, (lines, encodedChunk) -> lines + countLineTerminators(encodedChunk))
            .block()
        : written.then()
            .thenReturn(0L)
            .block();

    try {
      outputStream.flush();
    } catch (IOException e) {
      throw new UncheckedIOException("Error flushing byte output", e);
    }
    if (reportedLineCount != null) {
      return reportedLineCount.getAsLong();
    }
    return scanned != null ? scanned : 0;
  }

  /**
   * Counts N-Triples/N-Quads line terminators ({@code 0x0A} bytes) in an emitted array. Correct
   * whether the array is one line or a multi-line chunk: the serializer escapes every literal newline
   * as {@code \n} (two ASCII bytes) and every UTF-8 continuation/lead byte is {@code >=
   * 0x80}, so each raw {@code 0x0A} byte is exactly one statement terminator.
   *
   * @param bytes an emitted line or chunk.
   * @return the number of line terminators in {@code bytes}.
   */
  private static long countLineTerminators(byte[] bytes) {
    long count = 0;
    for (byte b : bytes) {
      if (b == '\n') {
        count++;
      }
    }
    return count;
  }
}
