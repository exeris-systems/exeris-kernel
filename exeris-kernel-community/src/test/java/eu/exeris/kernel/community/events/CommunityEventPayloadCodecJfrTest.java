/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.events;

import eu.exeris.kernel.spi.events.EventPayload;
import eu.exeris.kernel.spi.events.codec.EventCodecContext;
import eu.exeris.kernel.spi.events.codec.EventPayloadCodec;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Asserts the codec's encode-failure and decode-failure JFR events fire and carry the secret-safe
 * fields only (ADR-046 JFR obligation).
 *
 * <p>Uses the deterministic {@link Recording} + dump + {@link RecordingFile} pattern (mirrors
 * {@code CommunityJwksKeyRotationJfrTest}) — a synchronous recording avoids the
 * {@code RecordingStream.startAsync()} race against a single synchronous emit.
 */
@DisplayName("Community: EventPayloadCodec failure JFR events")
class CommunityEventPayloadCodecJfrTest {

    private static final String ENCODE_FAILED = "eu.exeris.kernel.events.CommunityEventPayloadEncodeFailed";
    private static final String DECODE_FAILED = "eu.exeris.kernel.events.CommunityEventPayloadDecodeFailed";

    private record Order(int quantity) {
    }

    @Test
    @DisplayName("a payload the EVENTS mapper refuses fires CommunityEventPayloadDecodeFailed")
    void refusedPayloadFiresJfrEvent() throws IOException {
        Path jfr = tmp.resolve("decode-failed.jfr");
        try (Recording recording = new Recording()) {
            recording.enable(DECODE_FAILED);
            recording.start();

            EventPayloadCodec codec = new CommunityEventProvider().eventPayloadCodecRegistry().orElseThrow()
                    .resolve(Order.class, "application/json");
            try (EventPayload payload = CommunityHeapEventPayload.wrap(
                    "{\"quantity\":12.7}".getBytes(StandardCharsets.UTF_8))) {
                EventCodecContext context = EventCodecContext.json("OrderPlaced");

                assertThatThrownBy(() -> codec.decode(payload, Order.class, context))
                        .isInstanceOf(IllegalStateException.class);
            }

            recording.stop();
            recording.dump(jfr);
        }

        List<RecordedEvent> events = RecordingFile.readAllEvents(jfr).stream()
                .filter(e -> e.getEventType().getName().equals(DECODE_FAILED))
                .toList();

        assertThat(events).hasSize(1);
        RecordedEvent event = events.getFirst();
        assertThat(event.getString("targetType")).isEqualTo(Order.class.getName());
        assertThat(event.getString("eventType")).isEqualTo("OrderPlaced");
        assertThat(event.getString("contentType")).isEqualTo("application/json");
        assertThat(event.getString("failureClass")).startsWith("tools.jackson");
    }

    @TempDir
    private Path tmp;

    @Test
    @DisplayName("encode failure fires CommunityEventPayloadEncodeFailed with secret-safe fields")
    void encodeFailureFiresJfrEvent() throws IOException {
        Path jfr = tmp.resolve("encode-failed.jfr");
        try (Recording recording = new Recording()) {
            recording.enable(ENCODE_FAILED);
            recording.start();

            // Self-referential map → Jackson trips its max-nesting-depth → encode wraps + emits.
            Map<String, Object> cyclic = new HashMap<>();
            cyclic.put("self", cyclic);
            EventPayloadCodec codec = new CommunityJsonEventPayloadCodec(new ObjectMapper());
            assertThatThrownBy(() -> codec.encode(cyclic, EventCodecContext.json("OrderPlaced")))
                    .isInstanceOf(IllegalStateException.class);

            recording.stop();
            recording.dump(jfr);
        }

        List<RecordedEvent> events = RecordingFile.readAllEvents(jfr).stream()
                .filter(e -> e.getEventType().getName().equals(ENCODE_FAILED))
                .toList();

        assertThat(events).as("encode-failure JFR event must fire").hasSize(1);
        RecordedEvent event = events.getFirst();
        assertThat(event.getString("payloadType"))
                .as("payloadType records the runtime class")
                .contains("HashMap");
        assertThat(event.getString("contentType")).isEqualTo("application/json");
        assertThat(event.getString("eventType")).isEqualTo("OrderPlaced");
        assertThat(event.getString("failureClass"))
                .as("failureClass records the actual binding (Jackson) exception class — "
                        + "guards against a swallowed/re-wrapped regression")
                .startsWith("tools.jackson");
    }
}
