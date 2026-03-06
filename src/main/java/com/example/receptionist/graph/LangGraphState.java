package com.example.receptionist.graph;

import com.example.receptionist.model.api.IntentType;
import com.example.receptionist.model.api.NextAction;
import com.example.receptionist.model.api.RequestedAction;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.bsc.langgraph4j.state.AgentState;
import org.bsc.langgraph4j.state.Channel;
import org.bsc.langgraph4j.state.Channels;

public final class LangGraphState extends AgentState {
    public static final String INPUT_THREAD_ID = "input_thread_id";
    public static final String INPUT_CALL_ID = "input_call_id";
    public static final String INPUT_TRANSCRIPT = "input_transcript";

    public static final String THREAD_ID = "thread_id";
    public static final String CALL_ID = "call_id";
    public static final String MESSAGES = "messages";
    public static final String INTENT = "intent";
    public static final String ASSISTANT_RESPONSE = "assistant_response";
    public static final String REQUESTED_ACTION = "requested_action";
    public static final String ACTION_PAYLOAD = "action_payload";
    public static final String NEXT_ACTION = "next_action";
    public static final String TRANSFER_TARGET = "transfer_target";
    public static final String BUSINESS_HOURS_RESULT = "business_hours_result";
    public static final String RESERVATION_RESULT = "reservation_result";
    public static final String RESERVATION_DRAFT = "reservation_draft";
    public static final String RESERVATION_MISSING = "reservation_missing";
    public static final String RESERVATION_TARGET_ACTION = "reservation_target_action";
    public static final String ERROR_CODE = "error_code";
    public static final String ERROR_MESSAGE = "error_message";

    public static final Map<String, Channel<?>> SCHEMA;

    static {
        Map<String, Channel<?>> schema = new HashMap<>();
        schema.put(INPUT_THREAD_ID, Channels.base(() -> ""));
        schema.put(INPUT_CALL_ID, Channels.base(() -> ""));
        schema.put(INPUT_TRANSCRIPT, Channels.base(() -> ""));

        schema.put(THREAD_ID, Channels.base(() -> ""));
        schema.put(CALL_ID, Channels.base(() -> ""));
        schema.put(MESSAGES, Channels.appender(ArrayList::new));
        schema.put(INTENT, Channels.base(() -> IntentType.UNKNOWN.name()));
        schema.put(ASSISTANT_RESPONSE, Channels.base(() -> ""));
        schema.put(REQUESTED_ACTION, Channels.base(() -> RequestedAction.NONE.name()));
        schema.put(ACTION_PAYLOAD, Channels.base(() -> new HashMap<String, Object>()));
        schema.put(NEXT_ACTION, Channels.base(() -> NextAction.RESPOND.name()));
        schema.put(TRANSFER_TARGET, Channels.base(() -> ""));
        schema.put(BUSINESS_HOURS_RESULT, Channels.base(() -> ""));
        schema.put(RESERVATION_RESULT, Channels.base(() -> ""));
        schema.put(RESERVATION_DRAFT, Channels.base(() -> new HashMap<String, Object>()));
        schema.put(RESERVATION_MISSING, Channels.base(() -> new ArrayList<String>()));
        schema.put(RESERVATION_TARGET_ACTION, Channels.base(() -> RequestedAction.NONE.name()));
        schema.put(ERROR_CODE, Channels.base(() -> ""));
        schema.put(ERROR_MESSAGE, Channels.base(() -> ""));
        SCHEMA = Map.copyOf(schema);
    }

    public LangGraphState(Map<String, Object> init) {
        super(init);
    }

    public String threadId() {
        return value(THREAD_ID, "");
    }

    public String callId() {
        return value(CALL_ID, "");
    }

    public String inputThreadId() {
        return value(INPUT_THREAD_ID, "");
    }

    public String inputCallId() {
        return value(INPUT_CALL_ID, "");
    }

    public String inputTranscript() {
        return value(INPUT_TRANSCRIPT, "");
    }

    @SuppressWarnings("unchecked")
    public List<String> messages() {
        List<String> messages = (List<String>) value(MESSAGES, () -> new ArrayList<String>());
        return messages == null ? List.of() : messages;
    }

    public String latestMessage() {
        List<String> messages = messages();
        return messages.isEmpty() ? "" : messages.get(messages.size() - 1);
    }

    public IntentType intent() {
        return parseEnum(IntentType.class, value(INTENT, IntentType.UNKNOWN.name()), IntentType.UNKNOWN);
    }

    public String assistantResponse() {
        return value(ASSISTANT_RESPONSE, "");
    }

    public RequestedAction requestedAction() {
        return parseEnum(RequestedAction.class, value(REQUESTED_ACTION, RequestedAction.NONE.name()), RequestedAction.NONE);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> actionPayload() {
        Map<String, Object> payload = (Map<String, Object>) value(ACTION_PAYLOAD, () -> new HashMap<String, Object>());
        return payload == null ? Map.of() : payload;
    }

    public NextAction nextAction() {
        return parseEnum(NextAction.class, value(NEXT_ACTION, NextAction.RESPOND.name()), NextAction.RESPOND);
    }

    public String transferTarget() {
        String value = value(TRANSFER_TARGET, "");
        return value == null || value.isBlank() ? null : value;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> reservationDraft() {
        Map<String, Object> draft = (Map<String, Object>) value(RESERVATION_DRAFT, () -> new HashMap<String, Object>());
        return draft == null ? Map.of() : draft;
    }

    @SuppressWarnings("unchecked")
    public List<String> reservationMissing() {
        List<String> missing = (List<String>) value(RESERVATION_MISSING, () -> new ArrayList<String>());
        return missing == null ? List.of() : missing;
    }

    public RequestedAction reservationTargetAction() {
        return parseEnum(
                RequestedAction.class,
                value(RESERVATION_TARGET_ACTION, RequestedAction.NONE.name()),
                RequestedAction.NONE
        );
    }

    private <E extends Enum<E>> E parseEnum(Class<E> enumType, String value, E fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Enum.valueOf(enumType, value);
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }
}
