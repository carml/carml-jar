package io.carml.jar.runner;

import static java.util.stream.Collectors.toUnmodifiableMap;
import static java.util.stream.Collectors.toUnmodifiableSet;
import static picocli.CommandLine.ExitCode.OK;
import static picocli.CommandLine.ExitCode.USAGE;

import io.carml.engine.LoggingObserver;
import io.carml.engine.RmlMapper;
import io.carml.engine.rdf.RdfRmlMapper;
import io.carml.engine.target.FileTargetWriter;
import io.carml.engine.target.StreamTargetWriter;
import io.carml.engine.target.TargetRouter;
import io.carml.engine.target.TargetWriter;
import io.carml.engine.target.TargetWriterFactory;
import io.carml.jar.runner.input.ModelLoader;
import io.carml.jar.runner.option.DedupOption;
import io.carml.jar.runner.option.DirectSerializationOption;
import io.carml.jar.runner.option.EvaluatorMode;
import io.carml.jar.runner.option.LoggingOptions;
import io.carml.jar.runner.option.MappingFileOptions;
import io.carml.jar.runner.option.OptionOrder;
import io.carml.jar.runner.option.OutputOptions;
import io.carml.jar.runner.output.OutputHandler;
import io.carml.jar.runner.plan.MappingAnalyzer;
import io.carml.jar.runner.prefix.NamespacePrefixMapper;
import io.carml.jar.runner.prefix.PrefixMappingException;
import io.carml.logicalview.InMemoryJoinExecutorFactory;
import io.carml.logicalview.JoinExecutorFactory;
import io.carml.logicalview.directserialization.DirectSerializationOutcome;
import io.carml.logicalview.directserialization.OutputFormat;
import io.carml.logicalview.duckdb.DuckDbLogicalViewEvaluatorFactory;
import io.carml.logicalview.join.duckdb.DuckDbJoinExecutorFactory;
import io.carml.model.FilePath;
import io.carml.model.LogicalTarget;
import io.carml.model.Mapping;
import io.carml.model.Resource;
import io.carml.model.Target;
import io.carml.model.TriplesMap;
import io.carml.observability.MetricsObserver;
import io.carml.observability.PrometheusMetricsServer;
import io.carml.observability.PrometheusPushgateway;
import io.carml.output.SerializerMode;
import io.carml.util.ModelSerializer;
import io.carml.util.RmlMappingLoader;
import io.carml.util.RmlNamespaces;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import org.apache.commons.io.output.CloseShieldOutputStream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.util.ModelCollector;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.Rio;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

@Command(name = "map", sortOptions = false, sortSynopsis = false, mixinStandardHelpOptions = true,
    description = "Execute an RML mapping.")
public class CarmlMapCommand implements Callable<Integer> {

  private static final Logger LOG = LogManager.getLogger(CarmlMapCommand.class);

  private final ModelLoader modelLoader;

  private final OutputHandler outputHandler;

  private final NamespacePrefixMapper namespacePrefixMapper;

  private final List<RmlMapperConfigurer> rmlMapperConfigurers;

  private Map<String, String> namespaces;

  /**
   * Picocli mixin that adds the {@code -v}/{@code --verbose} CLI options. The field appears unused in
   * Java code because picocli binds it reflectively at parse time and
   * {@link LoggingOptions#executionStrategy} reads the verbosity state — suppressing the "unused
   * field" warning accordingly.
   */
  @SuppressWarnings("unused")
  @Mixin
  private LoggingOptions loggingOptions;

  @SuppressWarnings("unused")
  @Mixin
  private MappingFileOptions mappingFileOptions;

  @SuppressWarnings("unused")
  @Mixin
  private OutputOptions outputOptions;

  @Option(names = {"-M", "-pm", "--prefix-mapping"}, order = OptionOrder.PREFIX_MAPPING_ORDER,
      description = {"File or directory path(s) containing prefix mappings.",
          "Files must be JSON or YAML files containing a map of prefix declarations.",
          "File names must have either .json or .yaml/.yml file extensions."})
  private final List<Path> prefixMappings = new ArrayList<>();

  @Option(names = {"-p", "--prefixes"}, split = ",", order = OptionOrder.PREFIX_ORDER, description = {
      "Declares which prefixes to apply to the output.", "Can be a prefix reference or an inline prefix declaration.",
      "A prefix reference will be resolved against the provided prefix mapping (`-pm`), or the default prefix mapping.",
      "An inline prefix declaration can be provided as 'prefix=iri. For example: ex=http://example.com/'",
      "Multiple declarations can be separated by ','. For example: ex=http://example.com/,foo,bar"})
  private final List<String> prefixDeclarations = new ArrayList<>();

  @SuppressWarnings("unused")
  @Option(names = {"-S", "--strict"}, order = OptionOrder.STRICT_ORDER, description = {"Enable strict mode.",
      "Raises an error if a reference expression never produces a value across all records of a logical source."})
  private boolean strict;

  @SuppressWarnings("unused")
  @Option(names = {"-fd", "--function-descriptions"}, split = ",", paramLabel = "<functionDescriptions>",
      order = OptionOrder.FUNCTION_DESCRIPTIONS_ORDER,
      description = {"FnO function description file(s) to register, in addition to the bundled ones.",
          "The GREL (grel-functions-java) and IDLab (idlab-functions-java) implementations are",
          "bundled; a file declares the functions (fno:Function, fno:Parameter) that mappings call."})
  private List<Path> functionDescriptions = List.of();

  @SuppressWarnings("unused")
  @Option(names = {"-E", "--evaluator"}, defaultValue = "auto", order = OptionOrder.EVALUATOR_ORDER,
      converter = EvaluatorMode.Converter.class,
      description = {"Logical view evaluator mode.",
          "auto: Use the in-process database for every view it can evaluate, and the",
          "  reactive evaluator for the rest (default).", "reactive: Force reactive evaluator for all views.",
          "in-process-db: Force in-process database evaluator for all views."})
  private EvaluatorMode evaluatorMode;

  @SuppressWarnings("unused")
  @Option(names = {"--spill-to-disk"}, order = OptionOrder.SPILL_TO_DISK_ORDER,
      description = {"Enable spill-to-disk for larger-than-memory workloads.",
          "For the in-process-db evaluator: uses an on-disk database instead of in-memory;",
          "memory and threads are auto-tuned. Minimum 512 MB system/container memory recommended.",
          "For the reactive evaluator: routes joins through an in-process-DB join executor that",
          "switches from in-memory probe to SQL HASH JOIN once parent rows exceed",
          "--reactive-spill-threshold, with intermediates spilled to the system temp directory.",
          "In Docker, mount a volume to /carml-spill for the in-process database's temporary files:",
          "  docker run -v /tmp/carml-spill:/carml-spill carml map --spill-to-disk -m mapping.ttl"})
  private boolean spillToDisk;

  private static final java.util.regex.Pattern MEMORY_LIMIT_PATTERN = java.util.regex.Pattern
      .compile("^\\d+(\\.\\d+)?\\s*(B|KB|KiB|MB|MiB|GB|GiB|TB|TiB)$", java.util.regex.Pattern.CASE_INSENSITIVE);

  @SuppressWarnings("unused")
  @Option(names = {"--in-process-db-memory"}, order = OptionOrder.DUCKDB_MEMORY_ORDER,
      description = {"Memory limit for the in-process database (e.g. '4GB', '512MB').",
          "Overrides the auto-tuned value. Only effective with --spill-to-disk.",
          "Default: system memory minus JVM heap minus 512 MB overhead."})
  private String inProcessDbMemory;

  @SuppressWarnings("unused")
  @Option(names = {"--reactive-spill-threshold"}, order = OptionOrder.REACTIVE_SPILL_THRESHOLD_ORDER,
      description = {"Parent-row count threshold for spilling reactive joins to disk.",
          "Below the threshold, joins use an in-memory probe (fast).",
          "Above, joins are routed through the in-process DB with a spillable SQL hash join.",
          "Default: 50000. Only effective with --spill-to-disk."})
  private int reactiveSpillThreshold = 50_000;

  @SuppressWarnings("unused")
  @Option(names = {"--dedup"}, defaultValue = "auto", order = OptionOrder.DEDUP_ORDER,
      converter = DedupOption.Converter.class,
      description = {"Output deduplication mode.",
          "auto: Annotation-driven (default). PrimaryKey / Unique+NotNull → no dedup;",
          "  NotNull on all projected fields → simple-equality dedup; otherwise → exact dedup.",
          "  Bare LogicalSource (no annotations) → no dedup.",
          "none: Never deduplicate. Produces duplicate triples when source rows repeat or",
          "  when multiple TriplesMaps emit the same triple. Skips dedup overhead but every",
          "  duplicate still flows through serialization — for duplicate-heavy mappings,",
          "  view/full can be net faster because serialization is often the bottleneck.",
          "view: Force at least view-level dedup. PrimaryKey / Unique+NotNull keep the no-op,",
          "  but unannotated views escalate from no-op to exact dedup.",
          "full: view-level dedup plus statement-level distinct on the assembled output.",
          "  Catches cross-TriplesMap duplicate triples; memory grows with distinct output size."})
  private DedupOption dedup;

  @SuppressWarnings("unused")
  @Option(names = {"--direct-serialization"}, defaultValue = "auto", order = OptionOrder.DIRECT_SERIALIZATION_ORDER,
      converter = DirectSerializationOption.Converter.class,
      description = {"Whether the in-process database may write the output itself.",
          "auto: Do so when the whole mapping qualifies (default). All seven must hold:",
          "  (1) an output file (-o), (2) nt/nq output, not pretty, (3) no --limit,",
          "  (4) no logical targets, (5) no view that needs deduplication, which rules out",
          "  --dedup full and, for views without a key, --dedup view, (6) an evaluator mode",
          "  that permits the in-process DB, (7) no --strict. The mapping itself must also",
          "  be expressible in SQL, and even then the run can still fall back once the data",
          "  is seen: on a value a guard rejects, or a source column that is not a plain string.",
          "  Every fallback is silent; run with -vv to see which one it was.",
          "off: Always produce output through the mapping engine. Logs nothing about the",
          "  path not taken, since it was not on offer."})
  private DirectSerializationOption directSerialization;

  @SuppressWarnings("unused")
  @Option(names = {"--metrics"}, order = OptionOrder.METRICS_ORDER, arity = "0..1", fallbackValue = "localhost:9091",
      description = {"Push execution metrics to a Prometheus Pushgateway after mapping completes.",
          "Optionally specify host:port (default: localhost:9091).",
          "Also starts a Prometheus scrape endpoint on port 9092 for real-time monitoring.",
          "Metrics include statement counts, durations, iteration counts per TriplesMap.",
          "Start the monitoring stack with: docker compose -f docker/docker-compose.yml up -d"})
  private String metricsEndpoint;

  public CarmlMapCommand(ModelLoader modelLoader, OutputHandler outputHandler,
      NamespacePrefixMapper namespacePrefixMapper, List<RmlMapperConfigurer> rmlMapperConfigurers) {
    this.modelLoader = modelLoader;
    this.outputHandler = outputHandler;
    this.namespacePrefixMapper = namespacePrefixMapper;
    this.rmlMapperConfigurers = rmlMapperConfigurers;
  }

  @Override
  public Integer call() {
    final long startNanos = System.nanoTime();

    try {
      namespaces = namespacePrefixMapper.getNamespacePrefixes(prefixDeclarations, prefixMappings);
    } catch (PrefixMappingException prefixMappingException) {
      LOG.error("{}", prefixMappingException.getMessage(), prefixMappingException);
      return USAGE;
    }

    if (inProcessDbMemory != null && !spillToDisk) {
      LOG.warn("--in-process-db-memory is ignored when --spill-to-disk is not set");
    }
    if (reactiveSpillThreshold != 50_000 && !spillToDisk) {
      LOG.warn("--reactive-spill-threshold is ignored when --spill-to-disk is not set");
    }
    if (reactiveSpillThreshold < 0) {
      LOG.error("Invalid --reactive-spill-threshold value: {}. Must be >= 0.", reactiveSpillThreshold);
      return USAGE;
    }
    if (inProcessDbMemory != null && !MEMORY_LIMIT_PATTERN.matcher(inProcessDbMemory)
        .matches()) {
      LOG.error("Invalid --in-process-db-memory value: '{}'. Expected format: <number><unit> (e.g. '4GB', '512MB')",
          inProcessDbMemory);
      return USAGE;
    }
    PrometheusMeterRegistry metricsRegistry = null;
    MetricsObserver metricsObserver = null;
    PrometheusMetricsServer metricsServer = null;
    if (metricsEndpoint != null) {
      metricsRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
      metricsObserver = MetricsObserver.create(metricsRegistry);
      try {
        metricsServer = PrometheusMetricsServer.start(metricsRegistry, 9092);
      } catch (IOException e) {
        LOG.warn("Could not start metrics server on port 9092: {}", e.getMessage());
      }
    }

    var duckDbFactory = createDuckDbFactory();

    try (duckDbFactory) {
      var mapping = loadMapping();
      var logicalTargets = collectLogicalTargets(mapping.getTriplesMaps());

      if (logicalTargets.isEmpty()) {
        var rmlMapper = prepareMapper(mapping, duckDbFactory, metricsObserver, null);
        long nrOfStatements =
            useBytesPipeline() ? handleByteOutput(rmlMapper, duckDbFactory != null) : handleOutput(map(rmlMapper));
        // A negative count means the database wrote the file without saying how many rows.
        LOG.info("Generated {} statements.", nrOfStatements < 0 ? "an unreported number of" : nrOfStatements);
      } else {
        // Observed- and written- counts are logged inside runRoutedMapping where the router state
        // is in scope — the distinction matters because mergeable statements (rdf:List /
        // rdf:Container) are counted as observed but bypass the observer chain and therefore do
        // not reach target writers.
        runRoutedMapping(mapping, logicalTargets, duckDbFactory, metricsObserver);
      }

      LOG.info("Finished processing.");
      long elapsedNanos = System.nanoTime() - startNanos;
      double elapsedSeconds = TimeUnit.NANOSECONDS.toMillis(elapsedNanos) / 1000.0;
      LOG.info("Processing took: {} seconds", elapsedSeconds);

      if (metricsRegistry != null) {
        var labels = new LinkedHashMap<String, String>();
        labels.put("evaluator", evaluatorMode.name());
        mappingFileOptions.getGroup()
            .getMappingFiles()
            .stream()
            .findFirst()
            .ifPresent(p -> labels.put("mapping", p.getFileName()
                .toString()));
        PrometheusPushgateway.push(metricsRegistry, metricsEndpoint, "carml", labels);
      }

      return OK;
    } finally {
      if (metricsServer != null) {
        metricsServer.stop();
      }
    }
  }

  private DuckDbLogicalViewEvaluatorFactory createDuckDbFactory() {
    if (evaluatorMode == EvaluatorMode.reactive) {
      return null;
    }
    var virtualThreadScheduler =
        Schedulers.fromExecutorService(Executors.newVirtualThreadPerTaskExecutor(), "duckdb-vt");
    return spillToDisk ? DuckDbLogicalViewEvaluatorFactory.createOnDisk(virtualThreadScheduler, inProcessDbMemory)
        : new DuckDbLogicalViewEvaluatorFactory(virtualThreadScheduler);
  }

  /**
   * Wires the {@link JoinExecutorFactory} that the reactive default logical-view evaluator will use.
   * Without {@code --spill-to-disk} the in-memory factory is returned (no perf impact). With it,
   * joins above {@code --reactive-spill-threshold} parent rows route through a file-backed in-process
   * DB temp table under the system temp directory.
   */
  private JoinExecutorFactory createJoinExecutorFactory() {
    if (!spillToDisk) {
      return new InMemoryJoinExecutorFactory();
    }
    var spillDir = Path.of(System.getProperty("java.io.tmpdir"));
    return new DuckDbJoinExecutorFactory(reactiveSpillThreshold, true, spillDir);
  }

  private RdfRmlMapper prepareMapper(Mapping mapping, DuckDbLogicalViewEvaluatorFactory duckDbFactory,
      MetricsObserver metricsObserver, TargetRouter targetRouter) {

    if (LOG.isDebugEnabled()) {
      var mappingModel = mapping.getTriplesMaps()
          .stream()
          .map(Resource::asRdf)
          .flatMap(Model::stream)
          .collect(ModelCollector.toModel());

      RmlNamespaces.applyRmlNameSpaces(mappingModel);
      namespaces.forEach(mappingModel::setNamespace);

      LOG.debug("The following mapping constructs were detected:");
      LOG.debug("{}{}", System.lineSeparator(),
          ModelSerializer.serializeAsRdf(mappingModel, RDFFormat.TURTLE, ModelSerializer.SIMPLE_WRITER_CONFIG, n -> n));
    }

    // Pass the full Mapping (including mappingFilePaths) so that downstream resolvers — notably
    // the file resolver wired by .mapping(...) below — can resolve sources declared with
    // rml:RelativePathSource + rml:root rml:MappingDirectory. .triplesMaps(...) alone only sets
    // the TriplesMap set and leaves the file resolver's mapping reference null, which NPEs on
    // the first MAPPING_DIRECTORY-relative source lookup.
    var mapperBuilder = RdfRmlMapper.builder()
        .mapping(mapping)
        .strictMode(strict)
        .dedupMode(dedup.toDedupMode());

    var relativeSourceLocation = mappingFileOptions.getGroup()
        .getRelativeSourceLocation();

    relativeSourceLocation.ifPresent(location -> {
      LOG.debug("Setting relative source location {} ...", () -> location);
      mapperBuilder.fileResolver(location);
    });

    outputOptions.getBaseIri()
        .ifPresent(mapperBuilder::baseIri);

    // The byte pipeline chunks nt/nq output by default. --limit is applied downstream as
    // Flux.take(n) over the emitted arrays, so it must see one array per line, not per chunk.
    // Force line mode for a correct statement-level limit (FULL dedup is forced to line mode
    // inside the mapper independently).
    if (outputOptions.getLimit()
        .isPresent()) {
      mapperBuilder.byteChunkSize(0);
    }

    if (evaluatorMode == EvaluatorMode.reactive) {
      mapperBuilder.joinExecutorFactory(createJoinExecutorFactory());
    } else if (duckDbFactory != null) {
      mapperBuilder.logicalViewEvaluatorFactory(duckDbFactory);
      if (evaluatorMode == EvaluatorMode.auto) {
        mapperBuilder.joinExecutorFactory(createJoinExecutorFactory());
      }
    }

    mapperBuilder.observer(LoggingObserver.create());
    if (metricsObserver != null) {
      mapperBuilder.observer(metricsObserver);
    }

    if (targetRouter != null) {
      mapperBuilder.targetRouter(targetRouter);
    }

    addFunctionDescriptions(mapperBuilder);

    rmlMapperConfigurers.forEach(rmlMapperConfigurer -> rmlMapperConfigurer.configureMapper(mapperBuilder));

    return mapperBuilder.build();
  }

  /**
   * The Java mappings (FnO implementation descriptions) of the bundled function libraries, read from
   * their jars on the classpath: GREL (grel-functions-java) and the IDLab functions
   * (idlab-functions-java). The functions themselves (fno:Function, fno:Parameter) are declared in
   * the files given with --function-descriptions.
   */
  static final List<String> BUNDLED_FUNCTION_DESCRIPTIONS =
      List.of("/grel_java_mapping.ttl", "/fno/functions_idlab.ttl", "/fno/functions_idlab_classes_java_mapping.ttl");

  private void addFunctionDescriptions(RdfRmlMapper.Builder mapperBuilder) {
    for (var resource : BUNDLED_FUNCTION_DESCRIPTIONS) {
      try (InputStream input = CarmlMapCommand.class.getResourceAsStream(resource)) {
        if (input != null) {
          LOG.debug("Registering bundled function descriptions {} ...", resource);
          mapperBuilder.addFunctionDescriptions(input, RDFFormat.TURTLE);
        }
      } catch (IOException exception) {
        throw new CarmlJarException(String.format("Could not read function descriptions %s", resource), exception);
      }
    }
    for (var path : functionDescriptions) {
      var format = Rio.getParserFormatForFileName(path.toString())
          .orElse(RDFFormat.TURTLE);
      LOG.info("Registering function descriptions {} ...", path);
      try (InputStream input = Files.newInputStream(path)) {
        mapperBuilder.addFunctionDescriptions(input, format);
      } catch (IOException exception) {
        throw new CarmlJarException(String.format("Could not read function descriptions %s", path), exception);
      }
    }
  }

  private Mapping loadMapping() {
    List<Path> paths = mappingFileOptions.getGroup()
        .getMappingFiles();

    LOG.info("Loading mapping from paths {} ...", () -> paths);

    var mappingFormat = mappingFileOptions.getGroup()
        .getMappingFileRdfFormat();

    var mappingModel = modelLoader.loadModel(paths, mappingFormat);

    var triplesMaps = RmlMappingLoader.build()
        .load(mappingModel);

    // Build a Mapping with both the TriplesMap set and the source file paths so the engine's
    // FileResolver can resolve mapping-directory-relative sources (rml:RelativePathSource
    // with rml:root rml:MappingDirectory).
    var mappingBuilder = Mapping.builder()
        .triplesMaps(triplesMaps);
    paths.forEach(mappingBuilder::mappingFilePath);
    return mappingBuilder.build();
  }

  private boolean useBytesPipeline() {
    var format = outputOptions.getOutputRdfFormat();
    return OutputHandler.BYTE_STREAMING_FORMATS.contains(format) && !outputOptions.isPretty();
  }

  /** Marker for the run having been produced by the in-process database rather than the engine. */
  static final String DIRECT_SERIALIZATION_USED =
      "Direct serialization used: the in-process database produced the output on its own.";

  /** Marker for a direct-serialization attempt that was not taken; the reason is at DEBUG. */
  static final String DIRECT_SERIALIZATION_NOT_TAKEN =
      "Direct serialization not taken; producing output through the mapping engine.";

  /**
   * The output format each byte-streaming format name asks the direct path for. Deliberately a lookup
   * rather than a default: a name added to {@link OutputHandler#BYTE_STREAMING_FORMATS} without an
   * entry here declines the direct path, where a default would silently write N-Triples for an
   * N-Quads run and drop every graph term.
   */
  private static final Map<String, OutputFormat> DIRECT_OUTPUT_FORMATS =
      Map.of("nt", OutputFormat.NTRIPLES, "nq", OutputFormat.NQUADS);

  private long handleByteOutput(RdfRmlMapper rmlMapper, boolean inProcessDbAvailable) {
    var format = outputOptions.getOutputRdfFormat();
    var limit = outputOptions.getLimit();

    var directCount = tryDirectSerialization(rmlMapper, format, inProcessDbAvailable);
    if (directCount.isPresent()) {
      return directCount.getAsLong();
    }

    // The encoder counts the lines it writes, so take the count from it rather than walking the
    // whole output again looking for terminators. The rule is: use the reported count only when
    // nothing between the encoder and here can drop an array, because the count is made at
    // production. Two things can:
    // --limit truncates the flux with take(n), and upstream prefetch can produce past n.
    // --dedup full puts distinct(ByteBuffer::wrap) on the byte flux in RdfRmlMapper.assembleBytes.
    // The dedup case could not be made to reproduce — duplicate rows, two TriplesMaps, and duplicate
    // predicate-object maps are all collapsed upstream of the encoder, so distinct() had nothing to
    // drop in any of them — but it is downstream of the counter by construction and this number is
    // printed, so it falls back rather than relying on that. Both fallbacks are cheap: --limit
    // output is bounded by the limit, and dedup output is the smaller, deduplicated stream.
    var countIsTrustworthy = limit.isEmpty() && dedup != DedupOption.full;
    var lineCount = countIsTrustworthy ? new LongAdder() : null;
    LongConsumer lineCountSink = lineCount == null ? lines -> {
    } : lineCount::add;

    var stdin = Map.of(RmlMapper.DEFAULT_STREAM_NAME, System.in);
    var bytes = "nq".equals(format) ? rmlMapper.mapToNQuadsBytes(stdin, Set.of(), lineCountSink)
        : rmlMapper.mapToNTriplesBytes(stdin, Set.of(), lineCountSink);

    var limitedBytes = limit.map(bytes::take)
        .orElse(bytes);
    LongSupplier reportedLineCount = lineCount == null ? null : lineCount::sum;

    return outputOptions.getOutputPath()
        .map(outputPath -> outputBytesWithPath(outputPath, limitedBytes, reportedLineCount))
        .orElseGet(() -> outputBytesWithoutPath(limitedBytes, reportedLineCount));
  }

  /**
   * Attempts to have the in-process database write the whole output itself, returning the statement
   * count it reported when it did.
   *
   * <p>
   * Every condition checked here is one the direct path cannot express rather than one it happens not
   * to support: {@code --limit} and {@code --dedup full} both operate on the assembled statement
   * stream that this path does not produce, and there is no file to write to when output goes to
   * stdout. The mapping's own eligibility is decided further down, by the planner.
   */
  private OptionalLong tryDirectSerialization(RdfRmlMapper rmlMapper, String format, boolean inProcessDbAvailable) {
    if (directSerialization != DirectSerializationOption.auto) {
      // The one silent case, and deliberately so: a user who asked for the mapping engine is not
      // told about the path they turned off.
      return OptionalLong.empty();
    }

    var outputFormat = DIRECT_OUTPUT_FORMATS.get(format);
    if (outputFormat == null) {
      return declineDirectSerialization(
          runOptionDecline("output format '%s' has no direct-path encoder".formatted(format)));
    }

    var skipReason = directSerializationSkipReason(inProcessDbAvailable);
    if (skipReason.isPresent()) {
      return declineDirectSerialization(runOptionDecline(skipReason.get()));
    }

    var resolvedPath = resolveOutputPath(outputOptions.getOutputPath()
        .orElseThrow());
    var outcome = rmlMapper.tryMapDirectToFile(resolvedPath, outputFormat);

    if (outcome instanceof DirectSerializationOutcome.Written(long statementCount)) {
      logWritingOutputTo(resolvedPath);
      LOG.info(DIRECT_SERIALIZATION_USED);
      return OptionalLong.of(statementCount);
    }

    return declineDirectSerialization(declineOf(outcome));
  }

  /** Why a run did not take the direct path: the kind of cause, and the cause. */
  private record Decline(String category, String reason) {
  }

  private static OptionalLong declineDirectSerialization(Decline decline) {
    LOG.info(DIRECT_SERIALIZATION_NOT_TAKEN);
    LOG.debug("Direct serialization not taken ({}): {}", decline.category(), decline.reason());
    return OptionalLong.empty();
  }

  private static Decline runOptionDecline(String reason) {
    return new Decline("run options", reason);
  }

  /** Why this run's options rule the direct path out, or empty when they do not. */
  private Optional<String> directSerializationSkipReason(boolean inProcessDbAvailable) {
    if (!inProcessDbAvailable) {
      return Optional.of("the reactive evaluator is selected");
    }
    if (outputOptions.getOutputPath()
        .isEmpty()) {
      return Optional.of("output goes to stdout");
    }
    if (outputOptions.getLimit()
        .isPresent()) {
      return Optional.of("--limit is set");
    }
    if (dedup == DedupOption.full) {
      return Optional.of("--dedup full is set");
    }
    if (strict) {
      return Optional.of("--strict is set, and only the mapping engine checks references");
    }
    return Optional.empty();
  }

  /**
   * The ways a mapping can fail to qualify are kept apart, because they call for different responses:
   * the mapping's shape, the data in it, or the types the source declares.
   */
  private static Decline declineOf(DirectSerializationOutcome outcome) {
    return switch (outcome) {
      case DirectSerializationOutcome.Ineligible ineligible -> new Decline("mapping shape", ineligible.ineligibilities()
          .stream()
          .map(MappingAnalyzer::humanReadable)
          .toList()
          .toString());
      case DirectSerializationOutcome.GuardViolated guardViolated -> new Decline("data fails a guard",
          "%s on field '%s', violated by %d row(s)".formatted(guardViolated.guard()
              .kind(),
              guardViolated.guard()
                  .fieldName(),
              guardViolated.offendingRowCount()));
      case DirectSerializationOutcome.Refused refused -> new Decline("source schema", refused.reason());
      case DirectSerializationOutcome.Unavailable noDb -> new Decline("no in-process database", noDb.reason());
      // Listed so a new variant is a compile error here; the caller returns before this on Written.
      case DirectSerializationOutcome.Written written -> new Decline("written", "reached the decline path");
    };
  }

  private static Path resolveOutputPath(Path outputPath) {
    if (Files.isDirectory(outputPath)) {
      outputPath = outputPath.resolve("output");
    }
    // A bare relative filename has no parent, and there is nothing to create for it.
    var parent = outputPath.getParent();
    if (parent == null) {
      return outputPath;
    }
    try {
      Files.createDirectories(parent);
    } catch (IOException e) {
      throw new CarmlJarException("Error creating directory %s".formatted(outputPath), e);
    }
    return outputPath;
  }

  private long outputBytesWithPath(Path outputPath, Flux<byte[]> bytes, LongSupplier reportedLineCount) {
    var resolvedPath = resolveOutputPath(outputPath);
    logWritingOutputTo(resolvedPath);
    try (var outputStream = new BufferedOutputStream(Files.newOutputStream(resolvedPath))) {
      return outputHandler.outputStreamingBytes(bytes, outputStream, reportedLineCount);
    } catch (IOException e) {
      throw new CarmlJarException("Error writing to output path %s".formatted(resolvedPath), e);
    }
  }

  @SuppressWarnings("java:S106")
  private long outputBytesWithoutPath(Flux<byte[]> bytes, LongSupplier reportedLineCount) {
    logConsoleFallback();
    return outputHandler.outputStreamingBytes(bytes, System.out, reportedLineCount);
  }

  private Flux<Statement> map(RdfRmlMapper rmlMapper) {
    return rmlMapper.map(System.in);
  }

  private long handleOutput(Flux<Statement> statements) {
    var rdfFormat = outputOptions.getOutputRdfFormat();
    var pretty = outputOptions.isPretty();

    var outputStatements = outputOptions.getLimit()
        .map(statements::take)
        .orElse(statements);

    return outputOptions.getOutputPath()
        .map(outputPath -> outputWithPath(outputPath, outputStatements, rdfFormat, pretty))
        .orElseGet(() -> outputWithoutPath(outputStatements, rdfFormat, pretty));
  }

  private long outputWithPath(Path outputPath, Flux<Statement> statements, String rdfFormat, boolean pretty) {
    var resolvedPath = resolveOutputPath(outputPath);
    logWritingOutputTo(resolvedPath);
    try (var outputStream = new BufferedOutputStream(Files.newOutputStream(resolvedPath))) {
      return outputRdf(statements, rdfFormat, namespaces, outputStream, pretty);
    } catch (IOException ioException) {
      throw new CarmlJarException("Error writing to output path %s".formatted(resolvedPath), ioException);
    }
  }

  @SuppressWarnings("java:S106")
  private long outputWithoutPath(Flux<Statement> statements, String rdfFormat, boolean pretty) {
    logConsoleFallback();
    return outputRdf(statements, rdfFormat, namespaces, System.out, pretty);
  }

  private static void logWritingOutputTo(Path resolvedPath) {
    LOG.info("Writing output to {} ...", resolvedPath);
  }

  private static void logConsoleFallback() {
    LOG.info("No output file specified. Outputting to console ...{}", System::lineSeparator);
  }

  private long outputRdf(Flux<Statement> statements, String rdfFormat, Map<String, String> namespaces,
      OutputStream outputStream, boolean pretty) {
    // The serializer SPI signals an unknown output format with IllegalArgumentException; convert it
    // to a clean CLI error rather than leaking a stack trace. A mapping failure can be of the same
    // type, so only an exception that did not come through the statements is a format error.
    var mappingFailure = new AtomicReference<Throwable>();
    var trackedStatements = statements.doOnError(mappingFailure::set);
    try {
      if (outputHandler.isFormatStreamable(rdfFormat, pretty)) {
        return outputHandler.outputStreaming(trackedStatements.publishOn(Schedulers.boundedElastic()), rdfFormat,
            namespaces, outputStream);
      } else {
        return outputHandler.outputPretty(trackedStatements, rdfFormat, namespaces, outputStream);
      }
    } catch (IllegalArgumentException e) {
      if (mappingFailure.get() != null) {
        throw e;
      }
      throw new CarmlJarException("Unsupported output format '%s'.".formatted(rdfFormat));
    }
  }

  /**
   * Collects the union of all {@link LogicalTarget}s declared on any term map in the given
   * {@link TriplesMap}s. Delegates per-TriplesMap traversal to
   * {@link TriplesMap#getAllLogicalTargets()} and unions the results. Returns an empty set if no
   * logical targets are declared anywhere in the mapping — the CLI falls back to the existing
   * unrouted output path in that case.
   *
   * <p>
   * Visibility: package-private for direct unit testing against in-memory CARML models (see
   * {@code CarmlMapCommandTest}).
   */
  static Set<LogicalTarget> collectLogicalTargets(Set<TriplesMap> mapping) {
    return mapping.stream()
        .map(TriplesMap::getAllLogicalTargets)
        .flatMap(Set::stream)
        .collect(toUnmodifiableSet());
  }

  /**
   * Executes the mapping with an active {@link TargetRouter}. Statements are routed by the observer
   * chain to file targets per declared {@code rml:logicalTarget}, and unrouted statements go to the
   * CLI default sink (stdout or the {@code -o} file) via a {@link StreamTargetWriter} pointing at the
   * caller-owned output stream.
   *
   * <p>
   * Byte-streaming mode is bypassed when routing is active — the byte-level fast path does not thread
   * statements through the observer chain, so falling back to the object pipeline is the only way to
   * preserve routing semantics. This is a documented trade-off per Task 7.11.
   *
   * <p>
   * The routed pipeline logs both the <em>observed</em> count (statements seen by the CLI subscriber,
   * including mergeable results such as rdf:List / rdf:Container that currently skip the observer
   * chain) and the <em>written</em> count reported by the router. The two differ whenever a mapping
   * produces mergeable statements — writer output is strictly a subset of the observed count.
   */
  private void runRoutedMapping(Mapping mapping, Set<LogicalTarget> logicalTargets,
      DuckDbLogicalViewEvaluatorFactory duckDbFactory, MetricsObserver metricsObserver) {

    if (useBytesPipeline()) {
      LOG.warn("Byte-streaming mode (nt/nq raw output) is incompatible with target routing."
          + " Falling back to the object-statement pipeline. To re-enable byte streaming:"
          + " either remove rml:logicalTarget declarations from the mapping,"
          + " or choose a different output format.");
    }

    var resolvedOutputPath = outputOptions.getOutputPath()
        .map(CarmlMapCommand::resolveOutputPath);
    resolvedOutputPath.ifPresentOrElse(
        path -> LOG.info("Writing unrouted output to {} (declared targets: {}) ...", path, logicalTargets.size()),
        () -> LOG.info("No output file specified. Writing unrouted output to console ..."));

    try (var rawOutput = resolvedOutputPath.isPresent() ? openFileSink(resolvedOutputPath.get()) : openConsoleSink();
        var defaultWriter = StreamTargetWriter.builder()
            .outputStream(rawOutput)
            .format(outputOptions.getOutputRdfFormat())
            .mode(outputOptions.isPretty() ? SerializerMode.PRETTY : SerializerMode.STREAMING)
            .namespaces(namespaces)
            .build();
        var router = buildTargetRouter(logicalTargets, buildTargetWriterFactory(), defaultWriter)) {

      var rmlMapper = prepareMapper(mapping, duckDbFactory, metricsObserver, router);
      long observedCount = subscribeRoutedFlux(rmlMapper);
      LOG.info("Observed {} statements, wrote {} statements to {} target writers.", observedCount,
          router.getWrittenCount(), router.getTargetWriterCount());
    } catch (IOException ioException) {
      throw new CarmlJarException("Error opening output stream for routed mapping", ioException);
    }
  }

  /**
   * Opens a buffered file {@link OutputStream} at the given resolved path. The returned stream is
   * caller-owned and MUST be closed (use try-with-resources).
   */
  private static OutputStream openFileSink(Path resolvedOutputPath) throws IOException {
    return new BufferedOutputStream(Files.newOutputStream(resolvedOutputPath));
  }

  /**
   * Wraps {@code System.out} in a {@link CloseShieldOutputStream} so try-with-resources cleanup does
   * not close stdout. The returned stream is safe to close from a try-with-resources block.
   */
  @SuppressWarnings("java:S106") // stdout use is intentional for the console fallback.
  private static OutputStream openConsoleSink() {
    return CloseShieldOutputStream.wrap(System.out);
  }

  private TargetWriterFactory buildTargetWriterFactory() {
    var builder = TargetWriterFactory.builder();
    firstMappingDirectoryPath().ifPresent(builder::mappingDirectoryPath);
    return builder.build();
  }

  /**
   * Constructs a {@link TargetRouter} from the declared {@link LogicalTarget}s. File-based targets
   * ({@link FilePath}) are bound to {@link FileTargetWriter} instances via
   * {@link TargetWriterFactory}. Non-file target types are rejected with
   * {@link UnsupportedOperationException}; only file-based sinks are supported today.
   *
   * <p>
   * Visibility: package-private to permit direct unit testing of the routing-construction logic
   * without spinning up a full mapping pipeline (see {@code CarmlMapCommandTest}).
   */
  static TargetRouter buildTargetRouter(Set<LogicalTarget> logicalTargets, TargetWriterFactory targetWriterFactory,
      TargetWriter defaultWriter) {
    var writers = logicalTargets.stream()
        .collect(toUnmodifiableMap(lt -> lt, lt -> buildWriterForLogicalTarget(lt, targetWriterFactory)));
    return new TargetRouter(writers, defaultWriter);
  }

  /**
   * Resolves a single {@link LogicalTarget} to its {@link TargetWriter}. Throws
   * {@link UnsupportedOperationException} for non-file-based target types; called from the stream
   * collector in {@link #buildTargetRouter} so the exception propagates out naturally.
   */
  private static TargetWriter buildWriterForLogicalTarget(LogicalTarget logicalTarget,
      TargetWriterFactory targetWriterFactory) {
    Target target = logicalTarget.getTarget();
    if (target instanceof FilePath filePath) {
      // RML-IO precedence: serialization/encoding/compression live primarily on rml:LogicalTarget.
      // encoding/compression are declared on both Source and Target and unify on CarmlFilePath,
      // serialization is Target-only and returns null on CarmlFilePath, so target.getSerialization()
      // fallback is a no-op for bare file-path targets but fires for combined-typed
      // `a rml:Target, rml:FilePath` nodes where the nested Target carries its own serialization.
      var serialization =
          logicalTarget.getSerialization() != null ? logicalTarget.getSerialization() : target.getSerialization();
      var encoding = logicalTarget.getEncoding() != null ? logicalTarget.getEncoding() : target.getEncoding();
      var compression =
          logicalTarget.getCompression() != null ? logicalTarget.getCompression() : target.getCompression();
      return targetWriterFactory.createFileWriter(filePath, serialization, encoding, compression);
    }
    // Concatenation must be wrapped before .formatted() — otherwise .formatted() applies only to
    // the last string literal and the placeholders in the earlier fragments are lost.
    var targetTypeName = target == null ? "null"
        : target.getClass()
            .getSimpleName();
    throw new UnsupportedOperationException(("Unsupported rml:target type for rml:logicalTarget <%s>: %s."
        + " Only file-based targets (rml:FilePath) are supported in this release — please file"
        + " an issue if you need another target type.").formatted(logicalTarget.getResourceName(), targetTypeName));
  }

  /**
   * Subscribes the mapper's {@link Flux} of statements to drive the pipeline when a
   * {@link TargetRouter} is wired. The outer flux still emits every generated statement; we count via
   * {@code doOnNext} and discard the rest because the observer chain has already routed each
   * statement to the appropriate writer.
   *
   * <p>
   * Returns the <em>observed</em> count — the number of outer-flux emissions the CLI subscriber saw.
   * This includes mergeable statements (rdf:List / rdf:Container merge results) that are counted here
   * but intentionally skip the observer chain and are therefore NOT written to any target writer.
   * Writer output is reported separately via {@code TargetRouter.getWrittenCount()}.
   *
   * <p>
   * Note on {@code take(N)} + routing: with routing active, in-flight inner emissions may write up to
   * N+k statements to target writers before the cancel signal from {@code take} propagates upstream.
   * The observed count respects {@code take}'s semantics (stops at N), but writers may hold slightly
   * more. This is intrinsic to Reactor's async cancellation, not a bug.
   */
  private long subscribeRoutedFlux(RdfRmlMapper rmlMapper) {
    var statements = rmlMapper.map(System.in);
    var limited = outputOptions.getLimit()
        .map(statements::take)
        .orElse(statements);

    var observedCount = new AtomicLong();
    // publishOn shifts the observedCount++ and blockLast to boundedElastic,
    // observer firing (and writer.write()) already happened upstream on the engine's scheduler.
    limited.publishOn(Schedulers.boundedElastic())
        .doOnNext(statement -> observedCount.incrementAndGet())
        .blockLast();
    return observedCount.get();
  }

  private Optional<Path> firstMappingDirectoryPath() {
    return mappingFileOptions.getGroup()
        .getMappingFiles()
        .stream()
        .findFirst()
        .map(Path::toAbsolutePath)
        .map(Path::getParent);
  }
}
