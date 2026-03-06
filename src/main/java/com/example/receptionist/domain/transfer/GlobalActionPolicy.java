package com.example.receptionist.domain.transfer;

import com.example.receptionist.graph.state.ReceptionistState;
import com.example.receptionist.llm.LlmClient.ToolCall;

public final class GlobalActionPolicy {
    private final TransferRoutingService transferRoutingService;

    public GlobalActionPolicy(TransferRoutingService transferRoutingService) {
        this.transferRoutingService = transferRoutingService;
    }

    public TransferTarget resolveTransferTarget(ReceptionistState state, ToolCall toolCall) {
        Object reason = toolCall == null ? null : toolCall.args().get("reason");
        String transferReason = reason == null ? "general" : reason.toString();
        return transferRoutingService.resolveTarget(transferReason, state);
    }

    public boolean allowEndCall(ReceptionistState state, ToolCall toolCall) {
        return state.getMessages().size() >= 2;
    }
}
