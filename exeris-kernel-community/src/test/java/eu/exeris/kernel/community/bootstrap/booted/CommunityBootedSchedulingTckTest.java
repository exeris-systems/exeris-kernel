/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap.booted;

import eu.exeris.kernel.community.testkit.runtime.BootedKernel;
import eu.exeris.kernel.tck.contract.bootstrap.booted.AbstractBootedSchedulingTck;
import org.junit.jupiter.api.DisplayName;

@DisplayName("Community: booted Scheduling contract")
class CommunityBootedSchedulingTckTest extends AbstractBootedSchedulingTck {

    @Override
    protected void boot(BootSpec spec) throws Exception {
        BootedKernel.boot(spec);
    }
}
