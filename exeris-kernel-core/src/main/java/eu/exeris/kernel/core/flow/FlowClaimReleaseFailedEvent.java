/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.flow;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * Emitted when the bound {@code IdempotencyGuard} refused to release an instance's step claims.
 *
 * <p>The run has ended as it would have, and the claims stay. If the instance had not finished and the
 * guard outlives the engine, the next run skips every step it still holds a claim for, so those claims
 * have to be removed before the saga is resumed.
 *
 * <p>Carries the failure's exception type only, as a message can hold a payload.
 */
@Name("eu.exeris.kernel.flow.ClaimReleaseFailed")
@Label("Flow Claim Release Failed")
@Category({"Exeris Kernel", "Flow"})
@Description("Emitted when the idempotency guard refused to release an instance's step claims. Under a guard "
        + "that outlives the engine, an instance that had not finished will skip the claimed steps.")
@StackTrace(false)
final class FlowClaimReleaseFailedEvent extends Event {

    @Label("Definition Name")
    @Description("Flow plan definition name")
    /* default */ String definitionName;

    @Label("Instance ID Most")
    @Description("Most-significant bits of the instance whose claims stay")
    /* default */ long instanceIdMost;

    @Label("Instance ID Least")
    @Description("Least-significant bits of the instance whose claims stay")
    /* default */ long instanceIdLeast;

    @Label("Exception Type")
    @Description("Class name of the failure")
    /* default */ String exceptionType;

    /* default */ static void emit(String definitionName, FlowKey key, Throwable failure) {
        FlowClaimReleaseFailedEvent event = new FlowClaimReleaseFailedEvent();
        event.definitionName = definitionName;
        event.instanceIdMost = key.instanceIdMost();
        event.instanceIdLeast = key.instanceIdLeast();
        event.exceptionType = failure.getClass().getName();
        event.commit();
    }
}
