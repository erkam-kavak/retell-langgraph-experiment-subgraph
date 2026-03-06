package com.example.receptionist.domain.reservation;

public record ReservationLookupRequest(String confirmationId, String name, String phone) {
}
