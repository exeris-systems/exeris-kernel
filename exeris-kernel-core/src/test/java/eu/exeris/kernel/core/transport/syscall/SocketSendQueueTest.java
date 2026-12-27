/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.transport.syscall;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import static java.lang.foreign.ValueLayout.JAVA_INT;
import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SocketSendQueue - a count that cannot be read")
class SocketSendQueueTest {

    @Test
    @DisplayName("is reported as unknown, never as an empty queue")
    void invalidDescriptorIsUnknown() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment out = arena.allocate(JAVA_INT);

            assertThat(SocketSendQueue.unacknowledgedBytes(-1, out)).isEqualTo(SocketSendQueue.UNKNOWN);
        }
    }
}
