package com.example.receptionist.domain.reservation;

public record ReservationRecord(
        String confirmationId,
        String date,
        String time,
        int partySize,
        String name,
        String phone,
        String status
) {
}
