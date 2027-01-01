/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.json;

import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Community: heap used to read a JSON array into a primitive array")
class ArrayGuardHeapTest {

    private static final int ELEMENTS = 500_000;
    private static final int WARM_UP = 3;

    @ParameterizedTest(name = "{0} elements into {1}")
    @CsvSource({"1, '[B'", "100, '[B'", "1, '[F'", "70000, '[F'", "1, '[D'", "1.5, '[D'"})
    @DisplayName("stays close to what the mapper needs without the guard")
    void staysCloseToAnUnguardedMapper(String element, Class<?> target) {
        byte[] json = ('[' + (element + ',').repeat(ELEMENTS - 1) + element + ']').getBytes(StandardCharsets.UTF_8);

        long guarded = allocated(CommunityJsonMappers.forScope(JsonMapperScope.HTTP_REQUEST_DECODE), json, target);
        long plain = allocated(new ObjectMapper(), json, target);

        assertThat(guarded).isLessThan(plain + json.length);
    }

    private static long allocated(ObjectMapper mapper, byte[] json, Class<?> target) {
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long used = 0;
        for (int round = 0; round <= WARM_UP; round++) {
            long before = threads.getCurrentThreadAllocatedBytes();
            assertThat(mapper.readValue(json, target)).isNotNull();
            used = threads.getCurrentThreadAllocatedBytes() - before;
        }
        return used;
    }
}
