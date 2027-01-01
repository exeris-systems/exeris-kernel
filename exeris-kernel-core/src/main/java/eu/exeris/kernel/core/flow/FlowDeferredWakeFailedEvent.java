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
 * Emitted when {@link CoreFlowRuntime} drops a wake it had recorded for an instance that another run
 * held, because the run owed to it could not be launched.
 *
 * <p>The instance is {@code PARKED} again before this fires and a later wake resumes it. The caller
 * of the dropped wake returned long ago, so this event is the only trace that the wake has to be
 * sent again.
 *
 * <p>Carries the failure's exception type only — a saga's failure message can hold the business
 * payload the step was processing.
 */
@Name("eu.exeris.kernel.flow.DeferredWakeFailed")
@Label("Flow Deferred Wake Failed")
@Category({"Exeris Kernel", "Flow"})
@Description("Emitted when a wake recorded while a run held the instance could not be honoured. "
        + "The instance is PARKED again and stays so until another wake is sent; the recorded one "
        + "is dropped.")
@StackTrace(false)
final class FlowDeferredWakeFailedEvent extends Event {

    @Label("Definition Name")
    @Description("Flow plan definition name")
    /* default */ String definitionName;

    @Label("Exception Type")
    @Description("Class name of the failure. Type only — a saga's failure message can carry the "
            + "business payload it was processing.")
    /* default */ String exceptionType;

    /* default */ static void emit(String definitionName, Throwable failure) {
        FlowDeferredWakeFailedEvent event = new FlowDeferredWakeFailedEvent();
        event.definitionName = definitionName;
        event.exceptionType = failure.getClass().getName();
        event.commit();
    }
}
