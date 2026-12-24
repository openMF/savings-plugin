/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.layout;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/**
 * Services named in the WEB-1704 specification, without payroll ({@code nomina}), which is out of
 * scope and therefore has no value. Being listed does not mean that a service is contracted or that
 * its layout is known.
 */
public enum BankService {
  PROVEEDORES,
  SPID,
  OPI,
  REGISTRO_PROVEEDORES,
  PAGO_SERVICIOS,
  IMPUESTOS,
  CHEQUE_PROTEGIDO,
  COBRANZA_DOMICILIADA,
  COBRANZA_INTEGRAL,
  SUA_SIPARE;

  /** Identifier used by the specification and by treasury configuration. */
  public String code() {
    return name().toLowerCase(Locale.ROOT);
  }

  public static Optional<BankService> of(String code) {
    return Arrays.stream(values()).filter(s -> s.code().equals(code)).findFirst();
  }
}
