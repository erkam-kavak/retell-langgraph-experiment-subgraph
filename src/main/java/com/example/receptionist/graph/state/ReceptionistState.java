package com.example.receptionist.graph.state;

import com.example.receptionist.model.api.IntentType;
import com.example.receptionist.model.api.NextAction;
import com.example.receptionist.model.api.RequestedAction;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class ReceptionistState {
    private final String threadId;
    private String callId;
    private final List<String> messages;
    private IntentType intent;
    private final SlotData slots;
    private String businessHoursResult;
    private String reservationResult;
    private String transferTarget;
    private RequestedAction requestedAction;
    private final Map<String, Object> actionPayload;
    private String assistantResponse;
    private NextAction nextAction;
    private String errorCode;
    private String errorMessage;

    private ReceptionistState(String threadId) {
        this.threadId = threadId;
        this.messages = new ArrayList<>();
        this.intent = IntentType.UNKNOWN;
        this.slots = new SlotData();
        this.requestedAction = RequestedAction.NONE;
        this.actionPayload = new HashMap<>();
        this.nextAction = NextAction.RESPOND;
    }

    public static ReceptionistState forThread(String threadId) {
        return new ReceptionistState(threadId);
    }

    public String getThreadId() {
        return threadId;
    }

    public String getCallId() {
        return callId;
    }

    public void setCallId(String callId) {
        this.callId = callId;
    }

    public List<String> getMessages() {
        return messages;
    }

    public void addMessage(String message) {
        if (message != null && !message.isBlank()) {
            messages.add(message);
        }
    }

    public IntentType getIntent() {
        return intent;
    }

    public void setIntent(IntentType intent) {
        this.intent = intent;
    }

    public SlotData getSlots() {
        return slots;
    }

    public String getBusinessHoursResult() {
        return businessHoursResult;
    }

    public void setBusinessHoursResult(String businessHoursResult) {
        this.businessHoursResult = businessHoursResult;
    }

    public String getReservationResult() {
        return reservationResult;
    }

    public void setReservationResult(String reservationResult) {
        this.reservationResult = reservationResult;
    }

    public String getTransferTarget() {
        return transferTarget;
    }

    public void setTransferTarget(String transferTarget) {
        this.transferTarget = transferTarget;
    }

    public RequestedAction getRequestedAction() {
        return requestedAction;
    }

    public void setRequestedAction(RequestedAction requestedAction) {
        this.requestedAction = requestedAction;
    }

    public Map<String, Object> getActionPayload() {
        return actionPayload;
    }

    public void clearActionPayload() {
        actionPayload.clear();
    }

    public void putActionPayload(String key, Object value) {
        actionPayload.put(key, value);
    }

    public String getAssistantResponse() {
        return assistantResponse;
    }

    public void setAssistantResponse(String assistantResponse) {
        this.assistantResponse = assistantResponse;
    }

    public NextAction getNextAction() {
        return nextAction;
    }

    public void setNextAction(NextAction nextAction) {
        this.nextAction = nextAction;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public void setErrorCode(String errorCode) {
        this.errorCode = errorCode;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }
}
