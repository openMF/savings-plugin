/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.stp;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Binds the server's STP profiles, which are off unless they are enabled. Even then nothing is sent
 * without an installed {@link StpProvider}, an approved configuration and signed batches.
 */
@Configuration
@ConditionalOnProperty(name = StpProperties.PREFIX + ".enabled", havingValue = "true")
@EnableConfigurationProperties(StpProperties.class)
public class StpConfiguration {}
