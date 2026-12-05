package com.zhang.llmproxy.router;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CircuitStateTest {

    @Test
    void staysAvailableUntilFailuresReachTheThreshold() {
        CircuitState circuit = new CircuitState();
        circuit.recordFailure(1_000L, 30_000L, 2);
        assertTrue(circuit.isAvailable(1_000L), "第一次失败不应打开熔断");
        circuit.recordFailure(1_100L, 30_000L, 2);
        assertFalse(circuit.isAvailable(1_100L));
        assertFalse(circuit.isAvailable(31_099L));
    }

    @Test
    void becomesAvailableAgainAfterTheCooldown() {
        CircuitState circuit = new CircuitState();
        circuit.recordFailure(1_000L, 30_000L, 1);
        assertTrue(circuit.isAvailable(31_000L), "冷却到期后应放行，让下一次请求去试探");
    }

    @Test
    void successResetsTheFailureCount() {
        CircuitState circuit = new CircuitState();
        circuit.recordFailure(1_000L, 30_000L, 2);
        circuit.recordSuccess();
        circuit.recordFailure(2_000L, 30_000L, 2);
        assertTrue(circuit.isAvailable(2_000L), "成功一次之后又只需再失败一次才应打开");
        circuit.recordSuccess();
        assertTrue(circuit.isAvailable(Long.MAX_VALUE));
    }

    @Test
    void failureDuringHalfOpenReopensTheCircuit() {
        CircuitState circuit = new CircuitState();
        circuit.recordFailure(1_000L, 30_000L, 1);
        circuit.recordFailure(35_000L, 30_000L, 1);
        assertFalse(circuit.isAvailable(35_000L));
    }
}
