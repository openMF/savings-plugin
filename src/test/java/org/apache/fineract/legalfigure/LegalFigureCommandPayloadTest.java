/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.gson.JsonParser;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class LegalFigureCommandPayloadTest {
  private static final String FIXTURE_KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=";

  @AfterEach
  void resetTenant() {
    ThreadLocalContextUtil.reset();
  }

  @Test
  void authenticatesTenantAndTargetWhileKeepingTheCommandPayloadConfidential() {
    setTenant("one");
    var crypto = new LegalFigureCommandPayload(FIXTURE_KEY);
    String json =
        """
        {"reasonId":123,"version":4,"note":"Synthetic confidential statement"}
        """;
    String encrypted = crypto.protect(json, "DELETE", "LEGALFIGURE", 1, 2L);
    assertThat(encrypted)
        .doesNotContain("confidential", "reasonId")
        .isNotEqualTo(crypto.protect(json, "DELETE", "LEGALFIGURE", 1, 2L));
    JsonCommand command = command(encrypted, 2L);
    assertThat(crypto.open(command, "DELETE", "LEGALFIGURE").removal().note())
        .isEqualTo("Synthetic confidential statement");
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> crypto.open(command, "UPDATE", "LEGALFIGURE"));
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> crypto.open(command(encrypted, 3L), "DELETE", "LEGALFIGURE"));
    setTenant("two");
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> crypto.open(command, "DELETE", "LEGALFIGURE"));
  }

  @Test
  void requiresAConfiguredAes256Key() {
    assertThrows(IllegalStateException.class, () -> new LegalFigureCommandPayload(""));
    assertThrows(IllegalStateException.class, () -> new LegalFigureCommandPayload("invalid"));
  }

  private static JsonCommand command(String json, long figureId) {
    return JsonCommand.from(
        json,
        JsonParser.parseString(json),
        new FromJsonHelper(),
        "LEGALFIGURE",
        figureId,
        null,
        null,
        1L,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  private static void setTenant(String name) {
    ThreadLocalContextUtil.setTenant(
        FineractPlatformTenant.builder().tenantIdentifier(name).build());
  }
}
