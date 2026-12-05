package com.zhang.llmproxy.router;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WeightedRoundRobinTest {

    private static WeightedRoundRobin.Entry entry(String key, int weight) {
        return new WeightedRoundRobin.Entry(key, weight);
    }

    @Test
    void equalWeightsBehaveAsPlainRoundRobin() {
        WeightedRoundRobin roundRobin = new WeightedRoundRobin();
        List<WeightedRoundRobin.Entry> entries = Arrays.asList(entry("a", 1), entry("b", 1), entry("c", 1));
        List<String> picks = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            picks.add(roundRobin.rank(entries, true).get(0));
        }
        assertEquals(Arrays.asList("a", "b", "c", "a", "b", "c"), picks);
    }

    @Test
    void smoothWeightedSequenceForWeightsFiveOneOne() {
        WeightedRoundRobin roundRobin = new WeightedRoundRobin();
        List<WeightedRoundRobin.Entry> entries = Arrays.asList(entry("a", 5), entry("b", 1), entry("c", 1));
        List<String> picks = new ArrayList<>();
        for (int i = 0; i < 14; i++) {
            picks.add(roundRobin.rank(entries, true).get(0));
        }
        assertEquals(Arrays.asList("a", "a", "b", "a", "c", "a", "a", "a", "a", "b", "a", "c", "a", "a"), picks);
    }

    @Test
    void rankReturnsEveryCandidateExactlyOnce() {
        WeightedRoundRobin roundRobin = new WeightedRoundRobin();
        List<String> order = roundRobin.rank(Arrays.asList(entry("a", 1), entry("b", 1), entry("c", 1)), true);
        assertEquals(3, order.size());
        assertEquals(new java.util.HashSet<>(Arrays.asList("a", "b", "c")), new java.util.HashSet<>(order));
        // 第一个就是本次选中的上游，其余依次作为故障转移的备选
        assertEquals("a", order.get(0));
    }

    @Test
    void rankWithoutCommitDoesNotAdvanceTheRotation() {
        WeightedRoundRobin roundRobin = new WeightedRoundRobin();
        List<WeightedRoundRobin.Entry> entries = Arrays.asList(entry("a", 1), entry("b", 1));
        assertEquals("a", roundRobin.rank(entries, false).get(0));
        assertEquals("a", roundRobin.rank(entries, false).get(0));
        assertEquals("a", roundRobin.rank(entries, true).get(0));
        assertEquals("b", roundRobin.rank(entries, true).get(0));
    }

    @Test
    void onlyTheFirstPickIsCommitted() {
        // 排在后面的备选不应消耗轮询状态：连续两次排名，下一次的首选仍然轮转
        WeightedRoundRobin roundRobin = new WeightedRoundRobin();
        List<WeightedRoundRobin.Entry> entries = Arrays.asList(entry("a", 1), entry("b", 1), entry("c", 1));
        roundRobin.rank(entries, true);
        roundRobin.rank(entries, true);
        assertEquals("c", roundRobin.rank(entries, true).get(0));
    }

    @Test
    void emptyCandidatesYieldEmptyOrder() {
        assertEquals(Collections.emptyList(), new WeightedRoundRobin().rank(Collections.<WeightedRoundRobin.Entry>emptyList(), true));
    }
}
