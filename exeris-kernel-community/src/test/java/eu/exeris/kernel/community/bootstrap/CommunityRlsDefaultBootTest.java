/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap;

import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;
import eu.exeris.kernel.spi.exceptions.persistence.PersistenceProviderException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * H2 stands for a database that cannot hold the session keys: in PostgreSQL mode it accepts
 * {@code set_config} and stores nothing, and in its regular mode it has no such function.
 */
@DisplayName("Community: persistence.rlsEnabled at boot, on a database without session settings")
class CommunityRlsDefaultBootTest {

    @Test
    @DisplayName("left unset, the boot is refused and the message names the key")
    void unsetIsRefused() {
        assertRefused(null);
    }

    @Test
    @DisplayName("set to true, the boot is refused and the message names the key")
    void trueIsRefused() {
        assertRefused("true");
    }

    @Test
    @DisplayName("set to false, the kernel boots")
    void falseBoots() throws Exception {
        AtomicBoolean bound = new AtomicBoolean();

        boot("false", ";MODE=PostgreSQL", () -> bound.set(KernelProviders.PERSISTENCE_ENGINE.isBound()));

        assertThat(bound).isTrue();
    }

    private static void assertRefused(String rlsEnabled) {
        assertRefused(rlsEnabled, ";MODE=PostgreSQL");
        assertRefused(rlsEnabled, "");
    }

    private static void assertRefused(String rlsEnabled, String mode) {
        AtomicBoolean ran = new AtomicBoolean();

        Throwable refusal = catchThrowable(() -> boot(rlsEnabled, mode, () -> ran.set(true)));

        assertThat(ran).as("the application ran").isFalse();
        assertThat(PersistenceBoot.persistenceCause(refusal)).as("the cause chain of %s", refusal)
                .isInstanceOfSatisfying(PersistenceProviderException.class,
                        failure -> assertThat(failure.errorCode()).isEqualTo(KernelErrorCodes.EX_PERS_5001))
                .cause().hasMessageContaining("persistence.rlsEnabled=false");
    }

    private static void boot(String rlsEnabled, String mode, Runnable body) throws Exception {
        PersistenceBoot.boot("jdbc:h2:mem:rls_default_" + System.nanoTime() + mode + ";DB_CLOSE_DELAY=-1",
                "sa", "", rlsEnabled, body);
    }
}
