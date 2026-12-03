package org.apache.fineract.baseteller.aml;

import static org.apache.fineract.baseteller.aml.TellerAmlData.Recorded;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

final class TellerAmlFormPdf {
  private static final float MARGIN = 54;
  private static final float WIDTH = PDRectangle.A4.getWidth() - 2 * MARGIN;
  private static final float SIZE = 11;
  private static final float STEP = 17;

  private TellerAmlFormPdf() {}

  static byte[] render(
      String formId,
      Recorded record,
      String institution,
      String version,
      String wording,
      long signer,
      String operatorName,
      String signerName,
      String threshold)
      throws IOException {
    try (PDDocument document = new PDDocument();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
      document.getDocumentInformation().setTitle("Teller AML Escalation Form");
      try (PageWriter page = new PageWriter(document)) {
        var t = record.transaction();
        page.line("Teller AML Escalation Form", 21, true);
        page.gap(9);
        page.wrap(institution);
        page.wrap("Form " + formId + "  /  Version " + version);
        page.gap(14);

        page.line("Transaction", 13, true);
        page.wrap(
            "Customer ID "
                + t.clientId()
                + "  /  "
                + record.customerType().name().replace('_', ' '));
        page.wrap("Account ID " + t.accountId() + "  /  Date " + t.transactionDate());
        page.wrap("Amount " + t.currency() + " " + t.amount().stripTrailingZeros().toPlainString());
        page.wrap("Escalation reason  Cash deposit at or above " + t.currency() + " " + threshold);
        page.wrap("Teller  " + operatorName + " (ID " + record.operatorId() + ")");
        page.wrap("Authorized person  " + signerName + " (ID " + signer + ")");
        page.gap(14);

        page.line("Screening and audit", 13, true);
        page.wrap("Audit reference  " + record.status().correlationId());
        page.wrap(
            "Screening reference  "
                + (record.providerReference() == null
                    ? "Unavailable"
                    : record.providerReference()));
        page.wrap("Policy version  " + record.status().policyVersion());
        page.gap(14);
        page.line("Institution instructions", 13, true);
        for (String paragraph : wording.split("\\R")) page.wrap(paragraph.strip());
        page.gap(18);
        page.ensureSpace(114);
        page.line("Signatures", 13, true);
        page.gap(25);
        page.wrap("Teller signature  ____________________________    Date  ______________");
        page.gap(22);
        page.wrap("Authorized signature  ________________________    Date  ______________");
      }
      document.save(bytes);
      return bytes.toByteArray();
    }
  }

  private static final class PageWriter implements AutoCloseable {
    private final PDDocument document;
    private final PDType1Font normal = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
    private final PDType1Font bold = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
    private PDPageContentStream content;
    private float y;

    private PageWriter(PDDocument document) {
      this.document = document;
    }

    private void ensureSpace(float required) throws IOException {
      if (content != null && y - required >= MARGIN) return;
      close();
      var page = new PDPage(PDRectangle.A4);
      document.addPage(page);
      content = new PDPageContentStream(document, page);
      y = PDRectangle.A4.getHeight() - MARGIN;
    }

    private void line(String text, float size, boolean heading) throws IOException {
      ensureSpace(Math.max(STEP, size + 5));
      content.beginText();
      content.setFont(heading ? bold : normal, size);
      content.newLineAtOffset(MARGIN, y);
      content.showText(text);
      content.endText();
      y -= Math.max(STEP, size + 5);
    }

    private void gap(float amount) {
      y -= amount;
    }

    private void wrap(String text) throws IOException {
      String row = "";
      for (String word : text.split("\\s+")) {
        String candidate = row.isEmpty() ? word : row + " " + word;
        if (width(candidate) > WIDTH && !row.isEmpty()) {
          line(row, SIZE, false);
          row = "";
        }
        if (width(word) > WIDTH) {
          String part = "";
          for (int codePoint : word.codePoints().toArray()) {
            String letter = Character.toString(codePoint);
            if (width(part + letter) > WIDTH) {
              line(part, SIZE, false);
              part = "";
            }
            part += letter;
          }
          row = part;
        } else {
          row = row.isEmpty() ? word : row + " " + word;
        }
      }
      line(row, SIZE, false);
    }

    private float width(String text) throws IOException {
      return normal.getStringWidth(text) / 1000 * SIZE;
    }

    @Override
    public void close() throws IOException {
      if (content != null) {
        content.close();
        content = null;
      }
    }
  }
}
