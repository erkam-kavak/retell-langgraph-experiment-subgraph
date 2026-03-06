package com.example.receptionist.domain.reservation;

import java.util.List;

public record AvailabilityResult(boolean available, List<String> alternatives, String message) {
    public AvailabilityResult {
        alternatives = alternatives == null ? List.of() : List.copyOf(alternatives);
    }
}
