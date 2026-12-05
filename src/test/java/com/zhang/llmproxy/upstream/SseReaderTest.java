package com.zhang.llmproxy.upstream;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SseReaderTest {

    private static List<SseEvent> read(String sse) throws IOException {
        List<SseEvent> events = new ArrayList<>();
        try (SseReader reader = new SseReader(new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)))) {
            SseEvent event;
            while ((event = reader.next()) != null) {
                events.add(event);
            }
        }
        return events;
    }

    @Test
    void eventsAreSplitOnBlankLinesAndRawTextIsPreserved() throws IOException {
        List<SseEvent> events = read("data: {\"a\":1}\n\ndata: {\"a\":2}\n\n");
        assertEquals(2, events.size());
        assertEquals("{\"a\":1}", events.get(0).getData());
        assertEquals("data: {\"a\":1}\n\n", events.get(0).getRaw(), "透传时原样写回");
        assertEquals("data: {\"a\":2}\n\n", events.get(1).getRaw());
        assertFalse(events.get(0).isComment());
    }

    @Test
    void commentsAreReturnedAsTheirOwnEvents() throws IOException {
        List<SseEvent> events = read(": OPENROUTER PROCESSING\n\ndata: {\"a\":1}\n\n: ping\n\n");
        assertEquals(3, events.size());
        assertTrue(events.get(0).isComment());
        assertEquals(": OPENROUTER PROCESSING\n\n", events.get(0).getRaw());
        assertEquals("{\"a\":1}", events.get(1).getData());
        assertTrue(events.get(2).isComment());
    }

    @Test
    void eventNameAndMultiLineDataAreParsed() throws IOException {
        List<SseEvent> events = read("event: content_block_delta\ndata: {\ndata: \"a\":1}\n\n");
        assertEquals("content_block_delta", events.get(0).getEvent());
        assertEquals("{\n\"a\":1}", events.get(0).getData());
    }

    @Test
    void dataWithoutSpaceCrLfBomAndMissingFinalBlankLineAreHandled() throws IOException {
        List<SseEvent> events = read("\uFEFFdata:{\"a\":1}\r\n\r\ndata: [DONE]");
        assertEquals(2, events.size());
        assertEquals("{\"a\":1}", events.get(0).getData());
        assertFalse(events.get(0).isDone());
        assertTrue(events.get(1).isDone());
        assertEquals("data: [DONE]\n\n", events.get(1).getRaw(), "流在事件中途结束时补上结束空行");
    }

    @Test
    void emptyStreamYieldsNoEvents() throws IOException {
        assertTrue(read("").isEmpty());
        assertTrue(read("\n\n\n").isEmpty());
        assertNull(new SseReader(new ByteArrayInputStream(new byte[0])).next());
    }

    @Test
    void eventWithoutDataLineStillProducesAnEvent() throws IOException {
        List<SseEvent> events = read("event: ping\n\n");
        assertEquals(1, events.size());
        assertEquals("ping", events.get(0).getEvent());
        assertEquals("", events.get(0).getData());
    }
}
