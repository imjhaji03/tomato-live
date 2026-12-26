package com.tomato.live.dispatch;

import java.util.UUID;

/** Called with the READY order and current job locked. All writes must join this transaction. */
@FunctionalInterface
interface DispatchProcessor {
    /** Select and lock the candidate identity before taking order and job locks in the same transaction. */
    @FunctionalInterface
    interface Planner {
        DispatchProcessor prepare(UUID orderId);
    }

    enum Result { COMPLETED, UNAVAILABLE }

    Result process(UUID orderId);
}
