package com.example.receptionist.domain.reservation;

public record ReservationModifyRequest(
        String confirmationId,
        String newDate,
        String newTime,
        Integer newPartySize
) {
}
