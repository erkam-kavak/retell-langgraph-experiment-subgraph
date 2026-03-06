package com.example.receptionist.model.retell;

import java.util.Map;

public record RetellInboundEvent(
        String eventType,
        String callId,
        Long responseId,
        Long timestamp,
        String transcript,
        Map<String, Object> payload
) {
    public RetellInboundEvent {
        payload = payload == null ? Map.of() : Map.copyOf(payload);
    }
}
