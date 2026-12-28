/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte;

import static org.apache.fineract.treasury.banorte.layout.Field.amount;
import static org.apache.fineract.treasury.banorte.layout.Field.date;
import static org.apache.fineract.treasury.banorte.layout.Field.filler;
import static org.apache.fineract.treasury.banorte.layout.Field.literal;
import static org.apache.fineract.treasury.banorte.layout.Field.text;
import static org.apache.fineract.treasury.banorte.layout.Field.whole;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.fineract.treasury.banorte.TreasuryBatches.Batch;
import org.apache.fineract.treasury.banorte.TreasuryBatches.FundsGroup;
import org.apache.fineract.treasury.banorte.layout.Assurance;
import org.apache.fineract.treasury.banorte.layout.BankService;
import org.apache.fineract.treasury.banorte.layout.FixedWidthFile;
import org.apache.fineract.treasury.banorte.layout.OutboundLayout;
import org.apache.fineract.treasury.banorte.layout.RecordFormat;
import org.apache.fineract.treasury.banorte.layout.ResponseFamily;
import org.apache.fineract.treasury.banorte.layout.ResponseLayout;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.provider.StatementEntry;

/**
 * Layouts made up to exercise the framework. They are NOT Banorte layouts: positions, codes and
 * names were invented here, and must never be used as a reference for the bank's formats.
 */
public final class SyntheticLayouts {
  public static final String VERSION = "synthetic-1";
  private static final String REFERENCE = "[A-Z0-9-]+";

  private SyntheticLayouts() {}

  public static final FixedWidthFile PAYMENTS =
      new FixedWidthFile(
          StandardCharsets.ISO_8859_1,
          "\r\n",
          new RecordFormat(
              "header",
              60,
              List.of(
                  literal("type", 1, "SYNTH-H"),
                  date("businessDate", 8, "yyyyMMdd"),
                  whole("recordCount", 16, 6),
                  amount("totalAmount", 22, 15, 2),
                  filler(37, 24))),
          new RecordFormat(
              "detail",
              60,
              List.of(
                  literal("type", 1, "SYNTH-D"),
                  text("reference", 8, 16, REFERENCE),
                  amount("amount", 24, 13, 2),
                  text("destination", 37, 12, "[A-Z0-9-ÑÁÉÍÓÚ ]+"),
                  text("folio", 49, 12, REFERENCE).optional())),
          new RecordFormat(
              "trailer",
              60,
              List.of(
                  literal("type", 1, "SYNTH-T"),
                  whole("recordCount", 8, 6),
                  amount("totalAmount", 14, 15, 2),
                  filler(29, 32))),
          500);

  public static final FixedWidthFile RESULTS =
      new FixedWidthFile(
          StandardCharsets.ISO_8859_1,
          "\r\n",
          new RecordFormat(
              "header",
              60,
              List.of(
                  literal("type", 1, "SYNTH-R1"),
                  text("originalFile", 9, 40, "[A-Za-z0-9._-]+"),
                  whole("recordCount", 49, 6),
                  filler(55, 6))),
          new RecordFormat(
              "detail",
              60,
              List.of(
                  text("reference", 1, 16, REFERENCE).optional(),
                  text("externalReference", 17, 16, REFERENCE).optional(),
                  text("code", 33, 2, "[A-Z0-9]{2}"),
                  amount("amount", 35, 13, 2),
                  filler(48, 13))),
          null,
          500);

  public static class Payments implements OutboundLayout {
    private final Assurance assurance;

    public Payments(Assurance assurance) {
      this.assurance = assurance;
    }

    @Override
    public BankService service() {
      return BankService.PROVEEDORES;
    }

    @Override
    public String version() {
      return VERSION;
    }

    @Override
    public Assurance assurance() {
      return assurance;
    }

    @Override
    public String filePrefix() {
      return "SYN";
    }

    @Override
    public Set<FundsGroup> groups() {
      return Set.of(FundsGroup.CUSTOMER, FundsGroup.CREDIT_ACCESSORY);
    }

    @Override
    public Set<String> transactionTypes() {
      return Set.of("CREDIT_DISBURSEMENT", "CREDIT_ACCESSORY");
    }

    @Override
    public Set<String> currencies() {
      return Set.of("MXN");
    }

    @Override
    public String fileName(LocalDate businessDate, int sequence) {
      return "SYN%s%03d.TXT"
          .formatted(businessDate.format(DateTimeFormatter.BASIC_ISO_DATE), sequence);
    }

    @Override
    public byte[] serialize(Batch batch, String fileName) {
      var details = new ArrayList<Map<String, Object>>();
      for (var line : batch.lines()) {
        var row = new HashMap<String, Object>();
        row.put("reference", line.reference());
        row.put("amount", line.amount());
        row.put("destination", line.destinationAccountReference());
        row.put("folio", line.folio());
        details.add(row);
      }
      return PAYMENTS.write(Map.of("businessDate", batch.businessDate()), details, Map.of());
    }

    @Override
    public Summary inspect(byte[] content) {
      var read = PAYMENTS.read(content);
      return new Summary(
          read.details().size(),
          FixedWidthFile.total(read.details()),
          read.details().stream().map(d -> (String) d.get("reference")).toList());
    }
  }

  /** One delimited line per movement, wide enough for the references that treasury issues. */
  public static class LinePayments extends Payments {
    private final String version;

    public LinePayments(String version) {
      super(Assurance.SYNTHETIC);
      this.version = version;
    }

    @Override
    public String version() {
      return version;
    }

    @Override
    public Set<String> transactionTypes() {
      return Set.of("CUSTOMER_WITHDRAWAL", "CREDIT_ACCESSORY");
    }

    @Override
    public byte[] serialize(Batch batch, String fileName) {
      var text = new StringBuilder();
      for (var line : batch.lines())
        text.append(line.reference())
            .append('|')
            .append(line.amount().toPlainString())
            .append('|')
            .append(line.destinationAccountReference())
            .append('|')
            .append(line.folio())
            .append('\n');
      return text.toString().getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public Summary inspect(byte[] content) {
      var lines =
          new String(content, StandardCharsets.UTF_8).lines().map(l -> l.split("\\|")).toList();
      return new Summary(
          lines.size(),
          lines.stream().map(l -> new BigDecimal(l[1])).reduce(BigDecimal.ZERO, BigDecimal::add),
          lines.stream().map(l -> l[0]).toList());
    }
  }

  public static class Results implements ResponseLayout {
    @Override
    public ResponseFamily family() {
      return ResponseFamily.RES;
    }

    @Override
    public String version() {
      return VERSION;
    }

    @Override
    public Assurance assurance() {
      return Assurance.SYNTHETIC;
    }

    @Override
    public ParsedResponse parse(String fileName, byte[] content) {
      var read = RESULTS.read(content);
      return new ParsedResponse(
          (String) read.header().get("originalFile"),
          read.details().stream()
              .map(
                  d ->
                      new BankRecord(
                          (String) d.get("reference"),
                          (String) d.get("externalReference"),
                          (String) d.get("code"),
                          switch ((String) d.get("code")) {
                            case "YA" -> Meaning.APPLIED;
                            case "EP" -> Meaning.IN_PROCESS;
                            case "NO" -> Meaning.REJECTED;
                            default -> Meaning.UNRECOGNIZED;
                          },
                          (BigDecimal) d.get("amount"),
                          null))
              .toList());
    }
  }

  /** The payments of the institution itself, which never share a file with customer money. */
  public static class EntityPayments extends LinePayments {
    public EntityPayments(String version) {
      super(version);
    }

    @Override
    public String filePrefix() {
      return "ENT";
    }

    @Override
    public String fileName(LocalDate businessDate, int sequence) {
      return super.fileName(businessDate, sequence).replace("SYN", "ENT");
    }

    @Override
    public Set<FundsGroup> groups() {
      return Set.of(FundsGroup.ENTITY);
    }

    @Override
    public Set<String> transactionTypes() {
      return Set.of("SUPPLIER_PAYMENT");
    }
  }

  /**
   * Answers as delimited lines: the answered file first, or nothing when the file answers none, and
   * then reference, bank reference, code and amount of each operation.
   */
  public record LineResults(ResponseFamily family, String version) implements ResponseLayout {
    @Override
    public Assurance assurance() {
      return Assurance.SYNTHETIC;
    }

    @Override
    public ParsedResponse parse(String fileName, byte[] content) {
      var lines = new String(content, StandardCharsets.UTF_8).lines().toList();
      return new ParsedResponse(
          blankToNull(lines.getFirst()),
          lines.stream()
              .skip(1)
              .map(line -> line.split("\\|", -1))
              .map(
                  part ->
                      new BankRecord(
                          blankToNull(part[0]),
                          blankToNull(part[1]),
                          blankToNull(part[2]),
                          switch (part[2]) {
                            case "AK" -> Meaning.ACKNOWLEDGED;
                            case "EP" -> Meaning.IN_PROCESS;
                            case "YA" -> Meaning.APPLIED;
                            case "NO" -> Meaning.REJECTED;
                            case "CA" -> Meaning.CANCELLED;
                            case "" -> Meaning.APPLIED;
                            default -> Meaning.UNRECOGNIZED;
                          },
                          new BigDecimal(part[3]),
                          null))
              .toList());
    }

    private static String blankToNull(String value) {
      return value.isBlank() ? null : value;
    }
  }

  /**
   * Entries of a statement as delimited lines: our reference, the bank's, code, amount, currency,
   * direction (I or O), account, operation date, number of the entry, and F once it is final. Lines
   * may end early. The first line is empty, as for any file that answers none.
   */
  public record Statement(ResponseFamily family, String version) implements ResponseLayout {
    @Override
    public Assurance assurance() {
      return Assurance.SYNTHETIC;
    }

    @Override
    public ParsedResponse parse(String fileName, byte[] content) {
      return new ParsedResponse(
          null,
          new String(content, StandardCharsets.UTF_8)
              .lines()
              .skip(1)
              .map(line -> read(fileName, (line + "||||||||||").split("\\|", -1)))
              .toList());
    }

    private static BankRecord read(String fileName, String[] part) {
      return new BankRecord(
          LineResults.blankToNull(part[0]),
          LineResults.blankToNull(part[1]),
          LineResults.blankToNull(part[2]),
          switch (part[2]) {
            case "YA", "" -> Meaning.APPLIED;
            case "NO" -> Meaning.REJECTED;
            default -> Meaning.UNRECOGNIZED;
          },
          part[3].isEmpty() ? null : new BigDecimal(part[3]),
          LineResults.blankToNull(part[4]),
          new StatementEntry(
              fileName,
              LineResults.blankToNull(part[8]),
              LineResults.blankToNull(part[6]),
              switch (part[5]) {
                case "I" -> TreasuryDirection.INCOMING;
                case "O" -> TreasuryDirection.OUTGOING;
                default -> null;
              },
              part[7].isEmpty() ? null : LocalDate.parse(part[7]),
              null,
              "SYN",
              part[9].equals("F")));
    }
  }

  /** One record of a synthetic result file. */
  public static Map<String, Object> result(
      String reference, String external, String code, String amount) {
    var row = new HashMap<String, Object>();
    row.put("reference", reference);
    row.put("externalReference", external);
    row.put("code", code);
    row.put("amount", new BigDecimal(amount));
    return row;
  }
}
