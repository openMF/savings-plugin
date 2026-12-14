/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "fineract.module.legal-figures.enabled", havingValue = "true")
class LegalFigureCommandPayload {
  private static final String PAYLOAD = "protectedPayload";
  private static final int NONCE_LENGTH = 12;

  private final SecureRandom random = new SecureRandom();
  private final SecretKeySpec key;

  LegalFigureCommandPayload(
      @Value("${fineract.module.legal-figures.command-key:}") String configuredKey) {
    byte[] decoded;
    try {
      decoded = Base64.getDecoder().decode(configuredKey);
    } catch (IllegalArgumentException ex) {
      throw new IllegalStateException("Invalid legal figure command key.");
    }
    if (decoded.length != 32) {
      throw new IllegalStateException(
          "The legal figure command key must be a Base64-encoded 256-bit key.");
    }
    key = new SecretKeySpec(decoded, "AES");
  }

  String protect(String json, String action, String entity, long companyId, Long figureId) {
    byte[] nonce = new byte[NONCE_LENGTH];
    random.nextBytes(nonce);
    try {
      byte[] encrypted =
          cipher(Cipher.ENCRYPT_MODE, nonce, action, entity, companyId, figureId)
              .doFinal(json.getBytes(StandardCharsets.UTF_8));
      JsonObject envelope = new JsonObject();
      envelope.addProperty(
          PAYLOAD,
          "v1."
              + Base64.getEncoder().encodeToString(nonce)
              + "."
              + Base64.getEncoder().encodeToString(encrypted));
      return envelope.toString();
    } catch (GeneralSecurityException ex) {
      throw new IllegalStateException("Could not protect the legal figure command payload.");
    }
  }

  LegalFigureInput open(JsonCommand command, String action, String entity) {
    String envelope = command.stringValueOfParameterNamed(PAYLOAD);
    if (envelope == null) {
      throw invalidEnvelope();
    }
    String[] parts = envelope.split("\\.", -1);
    if (parts.length != 3 || !"v1".equals(parts[0])) {
      throw invalidEnvelope();
    }
    String plaintext;
    try {
      byte[] nonce = Base64.getDecoder().decode(parts[1]);
      byte[] data = Base64.getDecoder().decode(parts[2]);
      if (nonce.length != NONCE_LENGTH) {
        throw invalidEnvelope();
      }
      plaintext =
          new String(
              cipher(
                      Cipher.DECRYPT_MODE,
                      nonce,
                      action,
                      entity,
                      command.getClientId(),
                      command.entityId())
                  .doFinal(data),
              StandardCharsets.UTF_8);
    } catch (GeneralSecurityException | IllegalArgumentException ex) {
      throw invalidEnvelope();
    }
    return LegalFigureInput.parse(plaintext);
  }

  private Cipher cipher(
      int mode, byte[] nonce, String action, String entity, long companyId, Long figureId)
      throws GeneralSecurityException {
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(mode, key, new GCMParameterSpec(128, nonce));
    String tenant = ThreadLocalContextUtil.getTenant().getTenantIdentifier();
    String scope = tenant + "/" + action + "/" + entity + "/" + companyId + "/" + figureId;
    cipher.updateAAD(scope.getBytes(StandardCharsets.UTF_8));
    return cipher;
  }

  private static RuntimeException invalidEnvelope() {
    return LegalFigureErrors.invalid(
        "body",
        "command.payload.invalid",
        "The protected legal figure command payload could not be read.");
  }
}
