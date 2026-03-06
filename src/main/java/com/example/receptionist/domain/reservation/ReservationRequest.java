package com.example.receptionist.domain.reservation;

public record ReservationRequest(
        String date,
        String time,
        int partySize,
        String name,
        String phone,
        String locationId
) {
}
