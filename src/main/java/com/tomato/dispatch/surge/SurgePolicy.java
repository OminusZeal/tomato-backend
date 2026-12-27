package com.tomato.dispatch.surge;

public final class SurgePolicy {

    private SurgePolicy() {
    }

    public static Score calculate(
            long waitingOrders,
            long availableSlots,
            double maxFactor
    ) {

        if (waitingOrders < 0
                || availableSlots < 0
                || maxFactor < 1.0
                || !Double.isFinite(maxFactor)) {

            throw new IllegalArgumentException(
                    "Invalid surge calculation inputs"
            );
        }

        double factor = Math.max(
                1.0,
                (double) waitingOrders
                        / Math.max(1L, availableSlots)
        );

        factor = Math.min(
                factor,
                maxFactor
        );

        /*
         * A zone with no available riders should not
         * consume all dispatch worker capacity.
         *
         * Older jobs still receive priority through
         * starvation protection in the queue.
         */

        double priority = availableSlots == 0
                ? 0.0
                : factor;

        return new Score(
                factor,
                priority
        );
    }

    public record Score(
            double surgeFactor,
            double dispatchPriority
    ) {
    }
}