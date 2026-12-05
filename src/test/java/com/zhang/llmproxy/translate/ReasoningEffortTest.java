package com.zhang.llmproxy.translate;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ReasoningEffortTest {

    @Test
    void budgetThresholdsMatchCliproxyApi() {
        assertEquals("auto", ReasoningEffort.fromBudget(-1));
        assertEquals("none", ReasoningEffort.fromBudget(0));
        assertEquals("minimal", ReasoningEffort.fromBudget(1));
        assertEquals("minimal", ReasoningEffort.fromBudget(512));
        assertEquals("low", ReasoningEffort.fromBudget(513));
        assertEquals("low", ReasoningEffort.fromBudget(1024));
        assertEquals("medium", ReasoningEffort.fromBudget(1025));
        assertEquals("medium", ReasoningEffort.fromBudget(8192));
        assertEquals("high", ReasoningEffort.fromBudget(8193));
        assertEquals("high", ReasoningEffort.fromBudget(24576));
        assertEquals("xhigh", ReasoningEffort.fromBudget(24577));
        assertEquals("xhigh", ReasoningEffort.fromBudget(32768));
        assertEquals("max", ReasoningEffort.fromBudget(32769));
    }

    @Test
    void defaultSupportedSetIsLowMediumHigh() {
        assertEquals("low", ReasoningEffort.normalize("LOW", null));
        assertEquals("medium", ReasoningEffort.normalize(" medium ", Collections.<String>emptySet()));
        assertEquals("low", ReasoningEffort.normalize("minimal", null));
        assertEquals("high", ReasoningEffort.normalize("max", null));
        assertNull(ReasoningEffort.normalize("none", null), "多数接口不接受 none，不传即关闭");
        assertNull(ReasoningEffort.normalize("auto", null), "auto 无法表达，交给上游默认");
        assertNull(ReasoningEffort.normalize("bogus", null));
        assertNull(ReasoningEffort.normalize("  ", null));
        assertNull(ReasoningEffort.normalize(null, null));
    }

    @Test
    void providerSpecificLevelsPassThrough() {
        Set<String> supported = new LinkedHashSet<>(Arrays.asList("none", "low", "xhigh"));
        assertEquals("none", ReasoningEffort.normalize("none", supported));
        assertEquals("xhigh", ReasoningEffort.normalize("max", supported), "max 夹取到最接近的 xhigh");
        assertEquals("low", ReasoningEffort.normalize("medium", supported), "medium 夹取到最接近的 low");
    }

    @Test
    void tiesResolveToTheLowerLevel() {
        Set<String> supported = new LinkedHashSet<>(Arrays.asList("none", "low", "xhigh"));
        // minimal 到 none 和到 low 的距离都是 1，取较低的 none
        assertEquals("none", ReasoningEffort.normalize("minimal", supported));
        Set<String> lowHigh = new LinkedHashSet<>(Arrays.asList("low", "high"));
        assertEquals("low", ReasoningEffort.normalize("medium", lowHigh));
    }

    @Test
    void autoIsOnlySentWhenTheProviderDeclaresIt() {
        Set<String> withAuto = new LinkedHashSet<>(Arrays.asList("low", "medium", "high", "auto"));
        assertEquals("auto", ReasoningEffort.normalize("auto", withAuto));
    }
}
