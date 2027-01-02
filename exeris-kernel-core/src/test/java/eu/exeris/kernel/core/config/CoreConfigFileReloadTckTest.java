/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.config;

import eu.exeris.kernel.tck.contract.bootstrap.AbstractConfigFileReloadTck;
import org.junit.jupiter.api.DisplayName;

import java.io.IOException;
import java.nio.file.Path;
import java.util.function.Consumer;

/** Core binding of {@link AbstractConfigFileReloadTck} over {@link DynamicConfigFileWatcher}. */
@DisplayName("DynamicConfigFileWatcher — file reload contract")
class CoreConfigFileReloadTckTest extends AbstractConfigFileReloadTck {

    @Override
    protected AutoCloseable watch(Path directory, String file, String key, Consumer<String> callback)
            throws IOException {
        KernelConfigRegistry registry = new KernelConfigRegistry();
        registry.register(file, key, callback::accept);
        registry.seal();
        DynamicConfigFileWatcher watcher = new DynamicConfigFileWatcher(directory, registry,
                DynamicConfigFileWatcher.PropertiesExtractor.INSTANCE);
        watcher.start();
        return watcher;
    }
}
