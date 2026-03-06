package com.example.receptionist.domain.hours;

import java.time.LocalDate;

public interface BusinessHoursProvider {
    BusinessHoursResult getHours(LocalDate date, String locationId);
}
