/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap.booted;

import eu.exeris.kernel.community.testkit.runtime.BootedKernel;
import eu.exeris.kernel.tck.contract.bootstrap.booted.AbstractBootedTransportTck;
import org.junit.jupiter.api.DisplayName;

@DisplayName("Community: booted Transport contract")
class CommunityBootedTransportTckTest extends AbstractBootedTransportTck {

    @Override
    protected void boot(BootSpec spec) throws Exception {
        BootedKernel.boot(spec);
    }
}
