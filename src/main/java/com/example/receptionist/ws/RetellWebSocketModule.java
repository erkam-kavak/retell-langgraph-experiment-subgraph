package com.example.receptionist.ws;

import com.example.receptionist.config.AppConfig;
import com.example.receptionist.graph.GraphOutput;
import com.example.receptionist.graph.GraphRunner;
import com.example.receptionist.model.retell.RetellInboundEvent;
import com.example.receptionist.model.retell.RetellOutboundMessage;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.reactive.handler.SimpleUrlHandlerMapping;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.reactive.socket.server.support.WebSocketHandlerAdapter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@Configuration
public class RetellWebSocketModule {

    @Bean
    RetellEventParser retellEventParser() {
        return new RetellEventParser();
    }

    @Bean
    RetellResponseWriter retellResponseWriter(AppConfig appConfig) {
        return new RetellResponseWriter(appConfig.initialGreeting());
    }

    @Bean
    RetellWebSocketHandler retellWebSocketHandler(
            GraphRunner graphRunner,
            RetellResponseWriter writer,
            AppConfig appConfig
    ) {
        return new RetellWebSocketHandler(graphRunner, writer, appConfig.enableCallTransfer());
    }

    @Bean
    RetellRealtimeEndpoint retellRealtimeEndpoint(
            RetellWebSocketHandler messageHandler,
            RetellEventParser parser,
            RetellResponseWriter writer
    ) {
        return new RetellRealtimeEndpoint(messageHandler, parser, writer);
    }

    @Bean
    HandlerMapping webSocketMapping(RetellRealtimeEndpoint endpoint) {
        Map<String, WebSocketHandler> map = new HashMap<>();
        map.put("/llm-websocket/{call_id}", endpoint);

        SimpleUrlHandlerMapping mapping = new SimpleUrlHandlerMapping();
        mapping.setUrlMap(map);
        mapping.setOrder(-1);
        return mapping;
    }

    @Bean
    WebSocketHandlerAdapter handlerAdapter() {
        return new WebSocketHandlerAdapter();
    }
}

final class RetellRealtimeEndpoint implements WebSocketHandler {
    private static final Logger log = LoggerFactory.getLogger(RetellRealtimeEndpoint.class);

    private final RetellWebSocketHandler messageHandler;
    private final RetellEventParser parser;
    private final RetellResponseWriter writer;

    RetellRealtimeEndpoint(
            RetellWebSocketHandler messageHandler,
            RetellEventParser parser,
            RetellResponseWriter writer
    ) {
        this.messageHandler = messageHandler;
        this.parser = parser;
        this.writer = writer;
    }

    @Override
    public Mono<Void> handle(WebSocketSession session) {
        String callId = extractCallId(session);
        log.info("ws_connected call_id={} uri={}", callId, session.getHandshakeInfo().getUri());

        Flux<String> initialEvents = Flux.defer(() -> {
            try {
                return Flux.just(
                        writer.toConfigJson(),
                        writer.toBeginJson(0L)
                );
            } catch (Exception ex) {
                return Flux.error(ex);
            }
        });

        Flux<String> responseEvents = session.receive()
                .map(msg -> msg.getPayloadAsText())
                .concatMap(payload -> Flux.defer(() -> processInbound(payload, callId))
                        .subscribeOn(Schedulers.boundedElastic()))
                .filter(json -> json != null && !json.isBlank());

        return session.send(Flux.concat(initialEvents, responseEvents).map(session::textMessage));
    }

    private Flux<String> processInbound(String payload, String defaultCallId) {
        try {
            RetellInboundEvent event = parser.parse(payload, defaultCallId);
            if (isNoisyEvent(event.eventType())) {
                log.debug(
                        "ws_inbound call_id={} event_type={} response_id={}",
                        event.callId(),
                        event.eventType(),
                        event.responseId()
                );
            } else {
                log.info(
                        "ws_inbound call_id={} event_type={} response_id={}",
                        event.callId(),
                        event.eventType(),
                        event.responseId()
                );
            }
            if ("ping_pong".equals(event.eventType())) {
                long ts = event.timestamp() == null ? System.currentTimeMillis() : event.timestamp();
                return Flux.just(writer.toPingPongJson(ts));
            }
            if (!requiresResponse(event.eventType())) {
                return Flux.empty();
            }
            if (event.transcript() != null && !event.transcript().isBlank()) {
                log.info(
                        "ws_transcript call_id={} response_id={} text={}",
                        event.callId(),
                        event.responseId(),
                        truncate(event.transcript(), 240)
                );
            }
            return messageHandler.handleEvent(event)
                    .doOnNext(frame -> log.info(
                            "ws_outbound_frame call_id={} response_id={} content_complete={}",
                            event.callId(),
                            event.responseId(),
                            frame.contains("\"content_complete\":true")
                    ))
                    .doOnComplete(() -> log.info(
                            "ws_outbound call_id={} response_id={}",
                            event.callId(),
                            event.responseId()
                    ));
        } catch (Exception ex) {
            log.error("ws_process_failed call_id={} reason={}", defaultCallId, ex.getMessage());
            return Flux.empty();
        }
    }

    private boolean requiresResponse(String eventType) {
        return "response_required".equals(eventType) || "reminder_required".equals(eventType);
    }

    private boolean isNoisyEvent(String eventType) {
        return "ping_pong".equals(eventType) || "update_only".equals(eventType);
    }

    private String truncate(String text, int max) {
        if (text == null || text.length() <= max) {
            return text;
        }
        return text.substring(0, max) + "...";
    }

    @SuppressWarnings("unchecked")
    private String extractCallId(WebSocketSession session) {
        Object pathVars = session.getHandshakeInfo().getAttributes().get(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (pathVars instanceof Map<?, ?> map && map.get("call_id") != null) {
            return map.get("call_id").toString();
        }
        URI uri = session.getHandshakeInfo().getUri();
        String path = uri.getPath();
        int idx = path.lastIndexOf('/');
        if (idx >= 0 && idx + 1 < path.length()) {
            return path.substring(idx + 1);
        }
        return "unknown-call";
    }
}

final class RetellWebSocketHandler {
    private static final Logger log = LoggerFactory.getLogger(RetellWebSocketHandler.class);
    private static final int STREAM_CHUNK_CHARS = 80;

    private final GraphRunner graphRunner;
    private final RetellResponseWriter writer;
    private final boolean transferEnabled;

    RetellWebSocketHandler(GraphRunner graphRunner, RetellResponseWriter writer, boolean transferEnabled) {
        this.graphRunner = graphRunner;
        this.writer = writer;
        this.transferEnabled = transferEnabled;
    }

    Flux<String> handleEvent(RetellInboundEvent event) throws Exception {
        String threadId = event.callId();

        GraphOutput graphOutput = graphRunner.handleEvent(threadId, event);
        RetellOutboundMessage response = toRetellMessage(graphOutput, event.responseId());
        List<String> frames = writer.toStreamingJson(response, STREAM_CHUNK_CHARS);
        log.info(
                "retell_response call_id={} response_id={} end_call={} transfer={} frames={}",
                event.callId(),
                event.responseId(),
                response.endCall(),
                response.transferNumber() != null,
                frames.size()
        );
        log.info(
                "assistant_response call_id={} response_id={} text={}",
                event.callId(),
                event.responseId(),
                truncate(response.responseText(), 240)
        );
        return Flux.fromIterable(frames);
    }

    private RetellOutboundMessage toRetellMessage(GraphOutput output, Long responseId) {
        if (output.endCall()) {
            return RetellOutboundMessage.end(responseId, output.assistantResponse());
        }
        if (output.transferNumber() != null && !output.transferNumber().isBlank()) {
            if (!transferEnabled) {
                String content = "I can connect you to a human agent, but transfer is disabled in this environment.";
                return RetellOutboundMessage.speak(responseId, content);
            }
            return RetellOutboundMessage.transfer(responseId, output.assistantResponse(), output.transferNumber());
        }
        return RetellOutboundMessage.speak(responseId, output.assistantResponse());
    }

    private String truncate(String text, int max) {
        if (text == null || text.length() <= max) {
            return text;
        }
        return text.substring(0, max) + "...";
    }
}

final class RetellResponseWriter {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String initialGreeting;

    RetellResponseWriter(String initialGreeting) {
        this.initialGreeting = initialGreeting == null ? "" : initialGreeting.trim();
    }

    List<String> toStreamingJson(RetellOutboundMessage response, int chunkSizeChars) throws JsonProcessingException {
        long responseId = response.responseId() == null ? 0L : response.responseId();
        String content = response.responseText() == null ? "" : response.responseText();
        List<String> chunks = splitIntoChunks(content, Math.max(24, chunkSizeChars));
        List<String> frames = new ArrayList<>();

        if (chunks.isEmpty()) {
            frames.add(toJsonChunk(
                    responseId,
                    "",
                    true,
                    response.endCall(),
                    response.transferNumber()
            ));
            return frames;
        }

        for (int i = 0; i < chunks.size(); i++) {
            boolean isFinal = i == chunks.size() - 1;
            frames.add(toJsonChunk(
                    responseId,
                    chunks.get(i),
                    isFinal,
                    isFinal && response.endCall(),
                    isFinal ? response.transferNumber() : null
            ));
        }
        return frames;
    }

    String toConfigJson() throws JsonProcessingException {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("auto_reconnect", true);
        config.put("call_details", true);
        config.put("transcript_with_tool_calls", true);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("response_type", "config");
        root.put("config", config);
        return objectMapper.writeValueAsString(root);
    }

    String toBeginJson(long responseId) throws JsonProcessingException {
        return toJsonChunk(responseId, initialGreeting, true, false, null);
    }

    String toPingPongJson(long timestamp) throws JsonProcessingException {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("response_type", "ping_pong");
        root.put("timestamp", timestamp);
        return objectMapper.writeValueAsString(root);
    }

    private String toJsonChunk(
            long responseId,
            String content,
            boolean contentComplete,
            boolean endCall,
            String transferNumber
    ) throws JsonProcessingException {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("response_type", "response");
        root.put("response_id", responseId);
        root.put("content", content == null ? "" : content);
        root.put("content_complete", contentComplete);
        root.put("end_call", endCall);
        if (transferNumber != null && !transferNumber.isBlank()) {
            root.put("transfer_number", transferNumber);
        }
        return objectMapper.writeValueAsString(root);
    }

    private List<String> splitIntoChunks(String content, int chunkSizeChars) {
        if (content == null || content.isBlank()) {
            return List.of();
        }

        List<String> chunks = new ArrayList<>();
        String[] words = content.trim().split("\\s+");
        StringBuilder current = new StringBuilder();
        for (String word : words) {
            if (word.isBlank()) {
                continue;
            }
            if (current.isEmpty()) {
                current.append(word);
                continue;
            }

            if (current.length() + 1 + word.length() <= chunkSizeChars) {
                current.append(' ').append(word);
                continue;
            }

            chunks.add(current.toString());
            current.setLength(0);
            current.append(word);
        }
        if (!current.isEmpty()) {
            chunks.add(current.toString());
        }
        return chunks;
    }
}

final class RetellEventParser {
    private final ObjectMapper objectMapper = new ObjectMapper();

    RetellInboundEvent parse(String json, String defaultCallId) throws JsonProcessingException {
        Map<String, Object> root = objectMapper.readValue(json, new TypeReference<>() {
        });
        String eventType = valueAsString(root.get("interaction_type"), "response_required");
        String callId = valueAsString(root.get("call_id"), defaultCallId == null ? "unknown-call" : defaultCallId);
        Long responseId = valueAsLong(root.get("response_id"));
        Long timestamp = valueAsLong(root.get("timestamp"));
        String transcript = extractTranscript(root.get("transcript"));
        return new RetellInboundEvent(eventType, callId, responseId, timestamp, transcript, root);
    }

    private String valueAsString(Object value, String defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        String text = value.toString();
        return text.isBlank() ? defaultValue : text;
    }

    private Long valueAsLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(value.toString());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private String extractTranscript(Object transcriptValue) {
        if (transcriptValue == null) {
            return "";
        }
        if (transcriptValue instanceof String text) {
            return text;
        }
        if (!(transcriptValue instanceof List<?> list) || list.isEmpty()) {
            return transcriptValue.toString();
        }

        for (int i = list.size() - 1; i >= 0; i--) {
            Object item = list.get(i);
            if (item instanceof Map<?, ?> map) {
                Object role = map.get("role");
                Object content = map.get("content");
                if ("user".equals(String.valueOf(role)) && content != null) {
                    return content.toString();
                }
            }
        }
        Object last = list.getLast();
        if (last instanceof Map<?, ?> map && map.get("content") != null) {
            return map.get("content").toString();
        }
        return last.toString();
    }
}
