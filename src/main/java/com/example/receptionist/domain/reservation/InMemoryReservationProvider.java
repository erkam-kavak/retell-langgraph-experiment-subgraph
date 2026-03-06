package com.example.receptionist.domain.reservation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public final class InMemoryReservationProvider implements ReservationProvider {
    private final AtomicLong sequence = new AtomicLong(10000);
    private final Map<String, ReservationRecord> reservations = new ConcurrentHashMap<>();

    @Override
    public AvailabilityResult checkAvailability(ReservationRequest request) {
        String requestedTime = request.time() == null || request.time().isBlank() ? "19:00" : request.time();
        List<String> alternatives = List.of(requestedTime, "19:30", "20:00");
        return new AvailabilityResult(true, alternatives, "We have availability around " + requestedTime + ".");
    }

    @Override
    public ReservationConfirmation createReservation(ReservationRequest request) {
        String confirmationId = "RES-" + sequence.getAndIncrement();
        ReservationRecord record = new ReservationRecord(
                confirmationId,
                request.date(),
                request.time(),
                request.partySize(),
                request.name(),
                request.phone(),
                "CONFIRMED"
        );
        reservations.put(confirmationId, record);
        return new ReservationConfirmation(
                confirmationId,
                "Your reservation is confirmed for " + request.date() + " at " + request.time()
                        + ". Your confirmation ID is " + confirmationId + "."
        );
    }

    @Override
    public ReservationRecord lookupReservation(ReservationLookupRequest request) {
        List<ReservationRecord> candidates = new ArrayList<>(reservations.values());
        candidates.sort(Comparator.comparing(ReservationRecord::confirmationId).reversed());

        if (request.confirmationId() != null && !request.confirmationId().isBlank()) {
            return reservations.get(request.confirmationId());
        }

        String requestedName = normalizeText(request.name());
        String requestedPhone = normalizePhone(request.phone());
        boolean hasName = !requestedName.isBlank();
        boolean hasPhone = !requestedPhone.isBlank();

        if (hasName && hasPhone) {
            for (ReservationRecord record : candidates) {
                if (Objects.equals(normalizeText(record.name()), requestedName)
                        && Objects.equals(normalizePhone(record.phone()), requestedPhone)) {
                    return record;
                }
            }
            return null;
        }

        if (hasName) {
            for (ReservationRecord record : candidates) {
                if (Objects.equals(normalizeText(record.name()), requestedName)) {
                    return record;
                }
            }
        }

        if (hasPhone) {
            for (ReservationRecord record : candidates) {
                if (Objects.equals(normalizePhone(record.phone()), requestedPhone)) {
                    return record;
                }
            }
        }
        return null;
    }

    @Override
    public ReservationConfirmation modifyReservation(ReservationModifyRequest request) {
        String confirmationId = request.confirmationId();
        if (confirmationId == null || confirmationId.isBlank()) {
            return new ReservationConfirmation("", "Please provide a valid confirmation ID to modify the reservation.");
        }

        ReservationRecord current = reservations.get(confirmationId);
        if (current == null) {
            return new ReservationConfirmation(confirmationId, "I couldn't find that reservation to modify.");
        }

        ReservationRecord updated = new ReservationRecord(
                confirmationId,
                nonBlankOrDefault(request.newDate(), current.date()),
                nonBlankOrDefault(request.newTime(), current.time()),
                request.newPartySize() != null && request.newPartySize() > 0 ? request.newPartySize() : current.partySize(),
                current.name(),
                current.phone(),
                current.status()
        );
        reservations.put(confirmationId, updated);
        return new ReservationConfirmation(
                confirmationId,
                "Your reservation has been updated to " + updated.date() + " at " + updated.time()
                        + " for " + updated.partySize() + " people."
        );
    }

    @Override
    public CancellationResult cancelReservation(ReservationCancelRequest request) {
        String confirmationId = request.confirmationId();
        if (confirmationId == null || confirmationId.isBlank()) {
            return new CancellationResult(false, "Please provide a valid confirmation ID to cancel.");
        }

        ReservationRecord current = reservations.get(confirmationId);
        if (current == null) {
            return new CancellationResult(false, "I couldn't find that reservation to cancel.");
        }

        ReservationRecord cancelled = new ReservationRecord(
                current.confirmationId(),
                current.date(),
                current.time(),
                current.partySize(),
                current.name(),
                current.phone(),
                "CANCELLED"
        );
        reservations.put(confirmationId, cancelled);
        return new CancellationResult(true, "Your reservation " + confirmationId + " has been cancelled.");
    }

    private String normalizeText(String value) {
        if (value == null) {
            return "";
        }
        return value.trim().toLowerCase();
    }

    private String normalizePhone(String value) {
        if (value == null) {
            return "";
        }
        return value.replaceAll("[^0-9+]", "");
    }

    private String nonBlankOrDefault(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return value;
    }
}
