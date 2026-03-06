package com.example.receptionist.domain.reservation;

public interface ReservationProvider {
    AvailabilityResult checkAvailability(ReservationRequest request);

    ReservationConfirmation createReservation(ReservationRequest request);

    ReservationRecord lookupReservation(ReservationLookupRequest request);

    ReservationConfirmation modifyReservation(ReservationModifyRequest request);

    CancellationResult cancelReservation(ReservationCancelRequest request);
}
