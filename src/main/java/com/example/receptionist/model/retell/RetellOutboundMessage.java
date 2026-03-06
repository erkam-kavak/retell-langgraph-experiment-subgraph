package com.example.receptionist.model.retell;

public record RetellOutboundMessage(
        Long responseId,
        String responseText,
        String transferNumber,
        boolean endCall
) {
    public static RetellOutboundMessage speak(Long responseId, String text) {
        return new RetellOutboundMessage(responseId, text, null, false);
    }

    public static RetellOutboundMessage transfer(Long responseId, String text, String transferNumber) {
        return new RetellOutboundMessage(responseId, text, transferNumber, false);
    }

    public static RetellOutboundMessage end(Long responseId, String text) {
        return new RetellOutboundMessage(responseId, text, null, true);
    }
}
