package com.example.receptionist.domain.reservation;

public final class ReservationValidator {
    public void validate(ReservationRequest request) {
        if (request.partySize() <= 0) {
            throw new IllegalArgumentException("partySize must be positive");
        }
        if (request.date() == null || request.date().isBlank()) {
            throw new IllegalArgumentException("date is required");
        }
        if (request.time() == null || request.time().isBlank()) {
            throw new IllegalArgumentException("time is required");
        }
    }
}
