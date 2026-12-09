/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.geo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

class GeoCatalogCsvTest {
  static final String HEADER =
      "ID_PAIS,NOM_PAIS,ID_ESTADO,NOM_ESTADO,ID_MUNICIPIO,NOM_MUNICIPIO,ID_CIUDAD,NOM_CIUDAD,"
          + "ID_COLONIA,ID_COLONIA_NUM,NOM_COLONIA,TIP_COLONIA,COD_POST\r\n";
  static final String FIRST =
      "MX,MÉXICO,01,AGUASCALIENTES,01001,VILLA DE ÁLAMOS,01001001,CENTRO,"
          + "010010010001,10010010001,\"JARDÍN, NORTE\",COLONIA,00123\r\n";

  static ByteArrayInputStream input(String csv) {
    return new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void readsBomAndQuotedFieldsWithoutLosingLeadingZeros() {
    var rows = new ArrayList<GeoCatalogCsv.Row>();
    assertEquals(1, GeoCatalogCsv.read(input("\ufeff" + HEADER + FIRST), rows::add));
    var row = rows.getFirst();
    assertEquals("00123", row.postalCode());
    assertEquals("010010010001", row.settlementId());
    assertEquals("JARDÍN, NORTE", row.settlement());
  }

  @Test
  void rejectsChangedHeaderWrongWidthAndInvalidPostalCode() {
    assertEquals(
        "invalid-header",
        assertThrows(
                GeoCatalogCsv.Invalid.class,
                () -> GeoCatalogCsv.read(input(HEADER.replace("ID_PAIS", "PAIS") + FIRST), r -> {}))
            .reason());
    assertEquals(
        "invalid-column-count",
        assertThrows(
                GeoCatalogCsv.Invalid.class,
                () -> GeoCatalogCsv.read(input(HEADER + "MX,MÉXICO\r\n"), r -> {}))
            .reason());
    assertEquals(
        1,
        assertThrows(
                GeoCatalogCsv.Invalid.class,
                () -> GeoCatalogCsv.read(input(HEADER + FIRST.replace("00123", "123")), r -> {}))
            .row());
    assertEquals(
        "malformed-csv",
        assertThrows(
                GeoCatalogCsv.Invalid.class,
                () -> GeoCatalogCsv.read(input(HEADER + "\"unclosed"), r -> {}))
            .reason());
  }

  @Test
  void displayNamesPreferCuratedNamesAndPreserveAccentsFromSource() {
    assertEquals("Vista del Río", GeoNames.display(null, "VISTA DEL RÍO"));
    assertEquals("Vista del Rio", GeoNames.display(null, "VISTA DEL RIO"));
    assertEquals("Ciudad de México", GeoNames.display("Ciudad de México", "DISTRITO FEDERAL"));
    assertEquals("villa de alamos", GeoNames.search("  VILLA  DE ÁLAMOS"));
  }
}
