package io.carml.jar.runner.option;

import java.util.Locale;
import picocli.CommandLine.ITypeConverter;

/**
 * CLI-facing switch for letting the in-process database write the output itself. The lowercase
 * names match the convention used by {@link EvaluatorMode} and {@link DedupOption}.
 */
public enum DirectSerializationOption {
  auto, off;

  public static class Converter implements ITypeConverter<DirectSerializationOption> {

    @Override
    public DirectSerializationOption convert(String value) {
      return DirectSerializationOption.valueOf(value.toLowerCase(Locale.ROOT));
    }
  }
}
