package com.example.receptionist.domain.transfer;

import com.example.receptionist.graph.state.ReceptionistState;

public final class TransferRoutingService {
    private final TransferRoutingProvider provider;
    private final String defaultTransferNumber;

    public TransferRoutingService(TransferRoutingProvider provider, String defaultTransferNumber) {
        this.provider = provider;
        this.defaultTransferNumber = defaultTransferNumber;
    }

    public TransferTarget resolveTarget(String transferReason, ReceptionistState state) {
        TransferTarget target = provider.resolve(transferReason == null ? "general" : transferReason);
        if (target == null || target.phoneNumber() == null || target.phoneNumber().isBlank()) {
            return new TransferTarget("default", defaultTransferNumber);
        }
        return target;
    }
}
