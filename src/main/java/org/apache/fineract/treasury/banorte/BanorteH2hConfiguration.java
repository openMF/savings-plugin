/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte;

import java.time.Clock;
import java.util.List;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.treasury.banorte.crypto.PgpFileProtection;
import org.apache.fineract.treasury.banorte.file.H2hFileStore;
import org.apache.fineract.treasury.banorte.file.InboundFileService;
import org.apache.fineract.treasury.banorte.file.OutboundFileService;
import org.apache.fineract.treasury.banorte.layout.LayoutRegistry;
import org.apache.fineract.treasury.banorte.layout.OutboundLayout;
import org.apache.fineract.treasury.banorte.layout.ResponseLayout;
import org.apache.fineract.treasury.banorte.transport.DropFolderTransport;
import org.apache.fineract.treasury.banorte.transport.ExchangeTransport;
import org.apache.fineract.treasury.banorte.transport.FileVault;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.util.ClassUtils;

/**
 * Wires the exchange, which is off unless it is enabled. While off, nothing here is created and the
 * Bouncy Castle libraries, which the Fineract image does not contain, are not needed.
 */
@Configuration
@ConditionalOnProperty(name = H2hProperties.PREFIX + ".enabled", havingValue = "true")
@EnableConfigurationProperties(H2hProperties.class)
public class BanorteH2hConfiguration {

  @Bean
  public LayoutRegistry banorteLayoutRegistry(
      ObjectProvider<OutboundLayout> outbound, ObjectProvider<ResponseLayout> responses) {
    return new LayoutRegistry(outbound.stream().toList(), responses.stream().toList());
  }

  @Bean
  public H2hFileStore banorteFileStore(JdbcTemplate jdbc, PlatformTransactionManager manager) {
    return new H2hFileStore(jdbc, manager, Clock.systemUTC());
  }

  @Bean
  public ExchangeTransport banorteTransport() {
    return new DropFolderTransport(Clock.systemUTC());
  }

  @Bean
  public OutboundFileService banorteOutboundFileService(
      PlatformSecurityContext security,
      H2hProperties properties,
      ObjectProvider<TreasuryBatches> treasury,
      LayoutRegistry layouts,
      ExchangeTransport transport,
      H2hFileStore store) {
    requireOpenPgp(getClass().getClassLoader());
    return new OutboundFileService(
        new H2hAccess(security, properties),
        treasury::getIfAvailable,
        layouts,
        new PgpFileProtection(),
        new FileVault(),
        transport,
        store);
  }

  @Bean
  public InboundFileService banorteInboundFileService(
      PlatformSecurityContext security,
      H2hProperties properties,
      ObjectProvider<TreasuryBatches> treasury,
      LayoutRegistry layouts,
      ExchangeTransport transport,
      H2hFileStore store) {
    requireOpenPgp(getClass().getClassLoader());
    return new InboundFileService(
        new H2hAccess(security, properties),
        treasury::getIfAvailable,
        layouts,
        new PgpFileProtection(),
        new FileVault(),
        transport,
        store);
  }

  static void requireOpenPgp(ClassLoader loader) {
    for (var type :
        List.of(
            "org.bouncycastle.openpgp.api.OpenPGPApi",
            "org.bouncycastle.crypto.CipherParameters",
            "org.bouncycastle.asn1.cryptlib.CryptlibObjectIdentifiers"))
      if (!ClassUtils.isPresent(type, loader))
        throw new IllegalStateException(
            H2hProperties.PREFIX
                + " needs the Bouncy Castle libraries bcpg-jdk18on, bcprov-jdk18on and"
                + " bcutil-jdk18on, all in one version, next to the plugin.");
  }
}
