package com.example.receptionist.domain.transfer;

public interface TransferRoutingProvider {
    TransferTarget resolve(String reason);
}
