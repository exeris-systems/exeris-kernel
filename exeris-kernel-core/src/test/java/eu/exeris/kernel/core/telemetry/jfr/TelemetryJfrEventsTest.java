/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.telemetry.jfr;

import eu.exeris.kernel.core.telemetry.jfr.TelemetryJfrEvents.MemoryExhaustionJfrEvent;
import eu.exeris.kernel.core.telemetry.jfr.TelemetryJfrEvents.TransportBindJfrEvent;
import jdk.jfr.Event;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** What the emit helpers of {@link TelemetryJfrEvents} write into a recording. */
@DisplayName("TelemetryJfrEvents: the emit helpers fill every field")
class TelemetryJfrEventsTest {

    private static final String TRANSPORT_BIND = "eu.exeris.kernel.telemetry.TransportBind";
    private static final String MEMORY_EXHAUSTION = "eu.exeris.kernel.telemetry.MemoryExhaustion";

    @TempDir
    private Path directory;

    @Test
    @DisplayName("a transport start carries the error code, the engine, the port and the component")
    void transportBindCarriesItsFields() throws IOException {
        List<RecordedEvent> events = record(TransportBindJfrEvent.class, TRANSPORT_BIND, true,
                () -> TransportBindJfrEvent.emit("EX-NET-4005", "engine", 8443, "Carrier"));

        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.getString("errorCode")).isEqualTo("EX-NET-4005");
            assertThat(event.getString("transportName")).isEqualTo("engine");
            assertThat(event.getInt("port")).isEqualTo(8443);
            assertThat(event.getString("component")).isEqualTo("Carrier");
        });
    }

    @Test
    @DisplayName("exhausted memory carries EX-MEM-1001, both byte counts and the component")
    void memoryExhaustionCarriesItsFields() throws IOException {
        List<RecordedEvent> events = record(MemoryExhaustionJfrEvent.class, MEMORY_EXHAUSTION, true,
                () -> MemoryExhaustionJfrEvent.emit(4096L, 512L, "Allocator"));

        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.getString("errorCode")).isEqualTo("EX-MEM-1001");
            assertThat(event.getLong("requestedBytes")).isEqualTo(4096L);
            assertThat(event.getLong("availableBytes")).isEqualTo(512L);
            assertThat(event.getString("component")).isEqualTo("Allocator");
        });
    }

    @Test
    @DisplayName("a disabled event is not recorded")
    void disabledEventIsNotRecorded() throws IOException {
        assertThat(record(TransportBindJfrEvent.class, TRANSPORT_BIND, false,
                () -> TransportBindJfrEvent.emit("", "engine", 8443, "Carrier"))).isEmpty();
        assertThat(record(MemoryExhaustionJfrEvent.class, MEMORY_EXHAUSTION, false,
                () -> MemoryExhaustionJfrEvent.emit(4096L, 512L, "Allocator"))).isEmpty();
    }

    private List<RecordedEvent> record(Class<? extends Event> type, String name, boolean enabled,
                                       Runnable emit) throws IOException {
        Path file = directory.resolve(type.getSimpleName() + '-' + enabled + ".jfr");
        try (Recording recording = new Recording()) {
            if (enabled) {
                recording.enable(type);
            } else {
                recording.disable(type);
            }
            recording.start();
            emit.run();
            recording.stop();
            recording.dump(file);
        }
        return RecordingFile.readAllEvents(file).stream()
                .filter(event -> name.equals(event.getEventType().getName()))
                .toList();
    }
}
