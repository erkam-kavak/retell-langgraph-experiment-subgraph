package com.example.receptionist.domain.reservation;

public final class ReservationService {
    private final ReservationProvider provider;
    private final ReservationValidator validator;

    public ReservationService(ReservationProvider provider, ReservationValidator validator) {
        this.provider = provider;
        this.validator = validator;
    }

    public AvailabilityResult availability(ReservationRequest request) {
        validator.validate(request);
        return provider.checkAvailability(request);
    }

    public ReservationConfirmation create(ReservationRequest request) {
        validator.validate(request);
        return provider.createReservation(request);
    }

    public ReservationRecord lookup(ReservationLookupRequest request) {
        return provider.lookupReservation(request);
    }

    public ReservationConfirmation modify(ReservationModifyRequest request) {
        return provider.modifyReservation(request);
    }

    public CancellationResult cancel(ReservationCancelRequest request) {
        return provider.cancelReservation(request);
    }
}
