package com.example.receptionist.domain.hours;

import java.time.LocalDate;

public final class BusinessHoursService {
    private final BusinessHoursProvider provider;

    public BusinessHoursService(BusinessHoursProvider provider) {
        this.provider = provider;
    }

    public BusinessHoursResult lookup(LocalDate date, String locationId) {
        return provider.getHours(date, locationId);
    }
}
