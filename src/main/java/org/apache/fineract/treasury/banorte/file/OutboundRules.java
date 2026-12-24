/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.file;

import java.math.BigDecimal;
import java.util.HashSet;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.H2hProfile;
import org.apache.fineract.treasury.banorte.TreasuryBatches.Batch;
import org.apache.fineract.treasury.banorte.TreasuryBatches.FundsGroup;
import org.apache.fineract.treasury.banorte.TreasuryBatches.Line;
import org.apache.fineract.treasury.banorte.layout.BankService;
import org.apache.fineract.treasury.banorte.layout.LayoutRegistry;
import org.apache.fineract.treasury.banorte.layout.OutboundLayout;

/**
 * Decides whether a batch may become a bank file. The treasury domain applies its own rules when it
 * builds a batch; these are checked again because this is the last point before the bank.
 */
final class OutboundRules {
  private static final String BANORTE = "BANORTE";

  private OutboundRules() {}

  /** Returns the layout to write the batch with, or throws the first reason not to. */
  static OutboundLayout check(Batch batch, H2hProfile profile, LayoutRegistry layouts) {
    if (!batch.authorized())
      throw refused(H2hError.BATCH_NOT_AUTHORIZED, "The batch does not have its signatures.");
    if (batch.contentHash() == null || !batch.contentHash().equals(batch.authorizedContentHash()))
      throw refused(H2hError.BATCH_CONTENT_CHANGED, "The batch changed after it was signed.");
    if (!BANORTE.equals(batch.channel()))
      throw refused(H2hError.MOVEMENT_EXCLUDED, "The batch belongs to another channel.");
    var service =
        BankService.of(batch.serviceCode())
            .orElseThrow(
                () -> refused(H2hError.SERVICE_NOT_SUPPORTED, "The service is not supported."));
    if (!profile.settings().services().contains(service))
      throw refused(
          H2hError.SERVICE_NOT_CONTRACTED, "The profile has not contracted " + service.code());
    var layout = layouts.outbound(profile, service, batch.layoutVersion());
    if (!layout.groups().contains(batch.group()))
      throw refused(H2hError.MOVEMENT_EXCLUDED, "The layout does not carry these funds.");
    if (!layout.currencies().contains(batch.currencyCode()))
      throw refused(H2hError.BATCH_MIXED, "The layout does not carry this currency.");

    var references = new HashSet<String>();
    var total = BigDecimal.ZERO;
    for (int i = 0; i < batch.lines().size(); i++) {
      var line = batch.lines().get(i);
      check(batch, line, layout, i + 1);
      if (line.reference() == null || !references.add(line.reference()))
        throw refused(H2hError.BATCH_MIXED, "Record " + (i + 1) + " has no unique reference.");
      total = total.add(line.amount());
    }
    if (batch.lines().size() != batch.transactionCount()
        || batch.lines().isEmpty()
        || total.compareTo(batch.totalAmount()) != 0)
      throw refused(H2hError.CONTROL_TOTAL_MISMATCH, "The batch does not add up.");
    return layout;
  }

  private static void check(Batch batch, Line line, OutboundLayout layout, int number) {
    String record = "Record " + number;
    if (!BANORTE.equals(line.channel())
        || !layout.transactionTypes().contains(line.transactionType()))
      throw refused(H2hError.MOVEMENT_EXCLUDED, record + " cannot travel in this file.");
    if (line.group() != batch.group())
      throw refused(H2hError.BATCH_MIXED, record + " mixes customer and entity funds.");
    if (!batch.currencyCode().equals(line.currencyCode()))
      throw refused(H2hError.BATCH_MIXED, record + " is in another currency.");
    if (batch.accountReference() == null
        || !batch.accountReference().equals(line.sourceAccountReference()))
      throw refused(H2hError.BATCH_MIXED, record + " uses another account.");
    if ((line.group() == FundsGroup.CREDIT_ACCESSORY) != (line.folio() != null))
      throw refused(H2hError.BATCH_MIXED, record + " has a missing or unexpected folio.");
    if (line.amount() == null || line.amount().signum() <= 0)
      throw refused(H2hError.CONTROL_TOTAL_MISMATCH, record + " has no positive amount.");
  }

  private static H2hException refused(H2hError error, String message) {
    return new H2hException(error, message);
  }
}
