/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.transport;

import java.util.List;
import java.util.Optional;
import org.apache.fineract.treasury.banorte.H2hProfile;

/**
 * The boundary where files change hands with the bank.
 *
 * <p>The specification has two descriptions of it: shared folders that Banorte reads and writes,
 * and a mailbox on a Banorte SFTP server. Only the first is defined well enough to implement (see
 * {@link DropFolderTransport}). An SFTP client would be another implementation of this interface.
 */
public interface ExchangeTransport {

  /** Where the only publishable copy of an outbound file is. */
  enum Presence {
    /** Not published: the bank has never been able to read it. */
    STAGED,
    PUBLISHED,
    /** Neither staged nor visible. The bank may have collected it. */
    GONE
  }

  enum ArrivalState {
    COMPLETE,
    /** Possibly still being written. Looked at again later. */
    INCOMPLETE,
    /** Never opened: a link, an unsafe name or an excessive size. */
    REFUSED
  }

  record Arrival(String name, ArrivalState state) {}

  /**
   * Publishes a staged file at most once, whole or not at all, and reports where it ended up.
   * Repeating it cannot publish the file a second time.
   */
  Presence publish(H2hProfile profile, String fileName, String sha256);

  Presence locate(H2hProfile profile, String fileName, String sha256);

  /** Files waiting to be received, without opening or removing them. */
  List<Arrival> arrivals(H2hProfile profile);

  /** Complete content of an arrival, or empty when it changed or disappeared meanwhile. */
  Optional<byte[]> read(H2hProfile profile, String fileName);

  /** Removes an arrival that is safely stored, unless its content is no longer the same. */
  void remove(H2hProfile profile, String fileName, String sha256);

  /**
   * Moves a refused arrival out of the bank's reach, unopened.
   *
   * @return the generated name it is kept under
   */
  String isolate(H2hProfile profile, String fileName);
}
