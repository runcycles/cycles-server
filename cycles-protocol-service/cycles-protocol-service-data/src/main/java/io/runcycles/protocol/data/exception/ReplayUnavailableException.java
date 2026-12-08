package io.runcycles.protocol.data.exception;

import io.runcycles.protocol.model.Enums;

/**
 * An idempotency key maps to an earlier operation whose receipt can no longer be
 * reproduced. Surfaces as 500 INTERNAL_ERROR, but lets the controller authorize first
 * against the original operation's scope (cycles-protocol-v0 0.1.25.17): a key with a
 * scope_filter receives 403 when that scope is outside the filter or cannot be determined.
 */
public class ReplayUnavailableException extends CyclesProtocolException {

    private final String originalId;

    public ReplayUnavailableException(String message, String originalId) {
        super(Enums.ErrorCode.INTERNAL_ERROR, message, 500);
        this.originalId = originalId;
    }

    /** The id the idempotency key maps to, or null when unknown. */
    public String getOriginalId() {
        return originalId;
    }
}
