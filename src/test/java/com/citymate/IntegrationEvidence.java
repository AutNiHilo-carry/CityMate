package com.citymate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

/** Keeps generated integration evidence together for each test JVM. */
public final class IntegrationEvidence {
  private static final Path DIRECTORY =
      Paths.get(
          System.getProperty(
              "citymate.evidence.dir", "target/verification/integration-" + UUID.randomUUID()));

  private IntegrationEvidence() {}

  public static Path file(String name) throws IOException {
    return Files.createDirectories(DIRECTORY).resolve(name);
  }
}
