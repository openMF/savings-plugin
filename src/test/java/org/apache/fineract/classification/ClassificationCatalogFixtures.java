/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import static io.restassured.RestAssured.given;

import io.restassured.response.Response;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Synthetic SCIAN and SINCO fixtures. They follow the official code structure (levels, grouped
 * sectors 31-33 and 48-49) but every name is invented and marked "sintético", and versions use 000x
 * so they cannot be mistaken for INEGI releases. They are not official catalog data.
 */
public final class ClassificationCatalogFixtures {
  public static final String SCIAN_VERSION = "0001";
  public static final String SINCO_VERSION = "0001";

  public static final String SCIAN =
      """
      code,name,economic_group
      11,Agricultura sintética,PRIMARIA
      111,Agricultura sintética de cultivos,
      1111,Rama sintética de cultivo,
      11111,Subrama sintética de cultivo,
      111110,Cultivo sintético de prueba,
      21,Minería sintética,SECUNDARIA
      211,Extracción sintética de petróleo y gas,
      2111,Extracción sintética de petróleo y gas,
      21111,Extracción sintética de petróleo y gas,
      211111,Extracción sintética de petróleo,
      211112,Extracción sintética de gas natural no asociado,
      21112,Subrama sintética de gas,
      211121,Extracción sintética de gas asociado,
      31-33,Industrias manufactureras sintéticas,SECUNDARIA
      311,Industria alimentaria sintética,
      3111,Rama sintética de alimentos,
      31111,Subrama sintética de alimentos,
      311110,Elaboración sintética de alimentos,
      321,Industria sintética de la madera,
      3211,Rama sintética de madera,
      32111,Subrama sintética de madera,
      321111,Aserraderos sintéticos,
      48-49,Transportes sintéticos,TERCIARIA
      481,Transporte aéreo sintético,
      4811,Rama sintética aérea,
      48111,Subrama sintética aérea,
      481111,Transporte aéreo sintético regular,
      491,Servicios postales sintéticos,
      4911,Rama sintética postal,
      49111,Subrama sintética postal,
      491110,Servicios postales sintéticos,
      """;

  public static final String SCIAN_RISKS =
      """
      code,risk_level
      211112,HIGH
      211111,MEDIUM
      """;

  public static final String SINCO =
      """
      code,name
      2,División sintética de profesionistas
      22,Grupo principal sintético de ingeniería
      227,Subgrupo sintético de sistemas
      2271,Ingenieros sintéticos en sistemas computacionales
      2272,Ingenieros sintéticos en telecomunicaciones
      9,División sintética de apoyo
      91,Grupo principal sintético de apoyo
      911,Subgrupo sintético de limpieza
      9111,Trabajadores sintéticos de limpieza
      """;

  public static final String SINCO_RISKS =
      """
      code,risk_level
      9111,MEDIUM
      """;

  private static final List<String> SECTORS =
      List.of(
          "11", "21", "22", "23", "31-33", "43", "46", "48-49", "51", "52", "53", "54", "55", "56",
          "61", "62", "71", "72", "81", "93");
  private static final List<String> WORDS =
      List.of(
          "fabricación",
          "comercio",
          "servicios",
          "gas",
          "petróleo",
          "maíz",
          "construcción",
          "transporte",
          "alquiler",
          "reparación",
          "educación",
          "minería");

  private ClassificationCatalogFixtures() {}

  /**
   * A synthetic catalog the size of SCIAN México: 20 sectors, 100 subsectors, 300 ramas, 600
   * subramas and 1,200 classes, with accented, overlapping names for realistic searches.
   */
  public static String scianSized() {
    var csv = new StringBuilder("code,name,economic_group\n");
    int sequence = 0;
    for (int s = 0; s < SECTORS.size(); s++) {
      String sector = SECTORS.get(s);
      String group = s == 0 ? "PRIMARIA" : s < 5 ? "SECUNDARIA" : "TERCIARIA";
      csv.append(sector).append(",Sector sintético ").append(sector).append(',').append(group);
      csv.append('\n');
      int first = Integer.parseInt(sector.substring(0, 2));
      int last = Integer.parseInt(sector.substring(sector.length() - 2));
      for (int ss = 0; ss < 5; ss++) {
        String subsector = (first + ss % (last - first + 1)) + "" + (ss + 1);
        csv.append(subsector).append(",Subsector sintético ").append(subsector).append(",\n");
        for (int r = 1; r <= 3; r++) {
          String rama = subsector + r;
          csv.append(rama).append(",Rama sintética ").append(rama).append(",\n");
          for (int sr = 1; sr <= 2; sr++) {
            String subrama = rama + sr;
            csv.append(subrama).append(",Subrama sintética ").append(subrama).append(",\n");
            for (int c = 1; c <= 2; c++) {
              String word = WORDS.get(sequence++ % WORDS.size());
              String other = WORDS.get((sequence * 7) % WORDS.size());
              csv.append(subrama)
                  .append(c)
                  .append(",Actividad sintética de ")
                  .append(word)
                  .append(" y ")
                  .append(other)
                  .append(' ')
                  .append(subrama)
                  .append(c)
                  .append(",\n");
            }
          }
        }
      }
    }
    return csv.toString();
  }

  /** Imports and activates the small fixtures in a tenant through the public import API. */
  public static void importInto(int port, String tenant) {
    importCatalog(port, tenant, "industry", SCIAN_VERSION, SCIAN, SCIAN_RISKS)
        .then()
        .statusCode(200);
    importCatalog(port, tenant, "occupation", SINCO_VERSION, SINCO, SINCO_RISKS)
        .then()
        .statusCode(200);
  }

  public static Response importCatalog(
      int port, String tenant, String type, String version, String structure, String risks) {
    var request =
        given()
            .relaxedHTTPSValidation()
            .baseUri("https://localhost")
            .port(port)
            .auth()
            .preemptive()
            .basic("mifos", "password")
            .header("Fineract-Platform-TenantId", tenant)
            .contentType("multipart/form-data")
            .multiPart("version", version);
    if (structure != null) {
      request.multiPart(
          "structure", "structure.csv", structure.getBytes(StandardCharsets.UTF_8), "text/csv");
    }
    if (risks != null) {
      request.multiPart(
          "riskLevels", "risk-levels.csv", risks.getBytes(StandardCharsets.UTF_8), "text/csv");
    }
    return request.post("/fineract-provider/api/v1/catalogs/" + type + "/import");
  }
}
