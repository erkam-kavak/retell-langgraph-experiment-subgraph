package com.example.receptionist.graph;

public record GraphOutput(
        String assistantResponse,
        String transferNumber,
        boolean endCall
) {
}
