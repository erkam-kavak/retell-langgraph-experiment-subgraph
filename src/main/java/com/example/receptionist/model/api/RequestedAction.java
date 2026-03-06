package com.example.receptionist.model.api;

public enum RequestedAction {
    NONE,
    TRANSFER_HANDOFF,
    END_CALL,
    CHECK_HOURS,
    GET_AVAILABILITY,
    CREATE_RESERVATION,
    LOOKUP_RESERVATION,
    MODIFY_RESERVATION,
    CANCEL_RESERVATION
}
