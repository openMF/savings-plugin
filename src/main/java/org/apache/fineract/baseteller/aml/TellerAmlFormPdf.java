package org.apache.fineract.baseteller.aml;

import static org.apache.fineract.baseteller.aml.TellerAmlData.Recorded;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import org.openpdf.text.Document;
import org.openpdf.text.DocumentException;
import org.openpdf.text.PageSize;
import org.openpdf.text.pdf.BaseFont;
import org.openpdf.text.pdf.PdfContentByte;
import org.openpdf.text.pdf.PdfWriter;

final class TellerAmlFormPdf {
  private static final float MARGIN = 54;
  private static final float WIDTH = PageSize.A4.getWidth() - 2 * MARGIN;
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
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    Document document = new Document(PageSize.A4);
    try (document) {
      var writer = PdfWriter.getInstance(document, bytes);
      document.addTitle("Teller AML Escalation Form");
      document.open();
      PageWriter page = new PageWriter(document, writer.getDirectContent());
      var t = record.transaction();
      page.line("Teller AML Escalation Form", 21, true);
      page.gap(9);
      page.wrap(institution);
      page.wrap("Form " + formId + "  /  Version " + version);
      page.gap(14);

      page.line("Transaction", 13, true);
      page.wrap(
          "Customer ID " + t.clientId() + "  /  " + record.customerType().name().replace('_', ' '));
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
              + (record.providerReference() == null ? "Unavailable" : record.providerReference()));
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
    } catch (DocumentException e) {
      throw new IOException("Unable to render the escalation form", e);
    }
    return bytes.toByteArray();
  }

  private static final class PageWriter {
    private final Document document;
    private final PdfContentByte content;
    private final BaseFont normal;
    private final BaseFont bold;
    private float y = PageSize.A4.getHeight() - MARGIN;

    private PageWriter(Document document, PdfContentByte content)
        throws IOException, DocumentException {
      this.document = document;
      this.content = content;
      normal = BaseFont.createFont(BaseFont.HELVETICA, BaseFont.WINANSI, false);
      bold = BaseFont.createFont(BaseFont.HELVETICA_BOLD, BaseFont.WINANSI, false);
    }

    private void ensureSpace(float required) {
      if (y - required >= MARGIN) return;
      document.newPage();
      y = PageSize.A4.getHeight() - MARGIN;
    }

    private void line(String text, float size, boolean heading) {
      BaseFont font = heading ? bold : normal;
      if (text.codePoints().anyMatch(codePoint -> !font.charExists(codePoint))) {
        throw new IllegalArgumentException("The form contains unsupported characters.");
      }
      ensureSpace(Math.max(STEP, size + 5));
      content.beginText();
      content.setFontAndSize(font, size);
      content.setTextMatrix(MARGIN, y);
      content.showText(text);
      content.endText();
      y -= Math.max(STEP, size + 5);
    }

    private void gap(float amount) {
      y -= amount;
    }

    private void wrap(String text) {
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

    private float width(String text) {
      return normal.getWidthPoint(text, SIZE);
    }
  }
}
