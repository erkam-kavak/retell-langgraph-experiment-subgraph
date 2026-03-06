package com.example.receptionist.domain.reservation;

public record ReservationCancelRequest(String confirmationId, String reason) {
}
