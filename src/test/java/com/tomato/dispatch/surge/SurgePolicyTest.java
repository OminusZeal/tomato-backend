package com.tomato.dispatch.surge;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SurgePolicyTest {

    @Test
    void normalDemandHasNormalPriority() {

        var result = SurgePolicy.calculate(
                10,
                20,
                5
        );

        assertEquals(
                1.0,
                result.surgeFactor(),
                0.001
        );

        assertEquals(
                1.0,
                result.dispatchPriority(),
                0.001
        );
    }

    @Test
    void highDemandIncreasesPriority() {

        var result = SurgePolicy.calculate(
                30,
                10,
                5
        );

        assertEquals(
                3.0,
                result.surgeFactor(),
                0.001
        );

        assertEquals(
                3.0,
                result.dispatchPriority(),
                0.001
        );
    }

    @Test
    void surgeFactorIsCapped() {

        var result = SurgePolicy.calculate(
                100,
                2,
                5
        );

        assertEquals(
                5.0,
                result.surgeFactor(),
                0.001
        );
    }

    @Test
    void noAvailableRidersReducesDispatchPriority() {

        var result = SurgePolicy.calculate(
                20,
                0,
                5
        );

        assertEquals(
                5.0,
                result.surgeFactor(),
                0.001
        );

        assertEquals(
                0.0,
                result.dispatchPriority(),
                0.001
        );
    }
}