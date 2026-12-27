/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.stp.synthetic;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Puts the synthetic STP next to a real Fineract. Only the runtime of the HTTP integration tests
 * has this class on its class path, and only its settings switch it on.
 */
@Configuration
@ConditionalOnProperty("test.synthetic-stp.secret-file")
public class SyntheticStpRuntime {
  public static final int PORT = 9099;
  public static final byte[] SECRET =
      "synthetic-secret-of-the-tests".getBytes(StandardCharsets.UTF_8);

  @Bean(destroyMethod = "close")
  SyntheticStpServer syntheticStpServer() {
    return new SyntheticStpServer(new InetSocketAddress(PORT), SECRET);
  }

  @Bean
  SyntheticStpProvider syntheticStpProvider(@Value("${test.synthetic-stp.secret-file}") String file)
      throws IOException {
    write(Path.of(file));
    return new SyntheticStpProvider();
  }

  /** Readable by its owner only, as secrets have to be. */
  public static void write(Path file) throws IOException {
    Files.deleteIfExists(file);
    Files.createFile(
        file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    Files.write(file, SECRET);
  }
}
