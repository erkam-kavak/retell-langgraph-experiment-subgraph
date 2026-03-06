package com.example.receptionist.domain.hours;

public record BusinessHoursResult(boolean open, String openTime, String closeTime, String message) {
}
