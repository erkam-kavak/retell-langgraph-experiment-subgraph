package com.example.receptionist.ws;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.receptionist.model.retell.RetellOutboundMessage;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RetellResponseWriterTest {
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void streamingFramesSetCompletionFlags() throws Exception {
        RetellResponseWriter writer = new RetellResponseWriter("Hi");
        RetellOutboundMessage outbound = RetellOutboundMessage.speak(
                12L,
                "This is a long enough message to produce multiple chunks in streaming mode."
        );

        List<String> frames = writer.toStreamingJson(outbound, 25);
        assertTrue(frames.size() > 1);

        for (int i = 0; i < frames.size(); i++) {
            Map<String, Object> json = parse(frames.get(i));
            assertEquals("response", json.get("response_type"));
            assertEquals(12, ((Number) json.get("response_id")).intValue());
            boolean complete = Boolean.TRUE.equals(json.get("content_complete"));
            if (i < frames.size() - 1) {
                assertFalse(complete);
                assertFalse(Boolean.TRUE.equals(json.get("end_call")));
                assertNull(json.get("transfer_number"));
            } else {
                assertTrue(complete);
                assertFalse(Boolean.TRUE.equals(json.get("end_call")));
            }
        }
    }

    @Test
    void finalFrameCarriesTransferAndEndCall() throws Exception {
        RetellResponseWriter writer = new RetellResponseWriter("Hi");
        RetellOutboundMessage outbound = RetellOutboundMessage.transfer(
                5L,
                "Please hold while I transfer you now.",
                "+15550001111"
        );

        List<String> frames = writer.toStreamingJson(outbound, 12);
        Map<String, Object> last = parse(frames.getLast());

        assertTrue(Boolean.TRUE.equals(last.get("content_complete")));
        assertEquals("+15550001111", last.get("transfer_number"));
        assertFalse(Boolean.TRUE.equals(last.get("end_call")));
    }

    private Map<String, Object> parse(String json) throws Exception {
        return objectMapper.readValue(json, new TypeReference<>() {
        });
    }
}
