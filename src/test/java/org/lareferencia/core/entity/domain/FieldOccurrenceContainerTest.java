package org.lareferencia.core.entity.domain;

import java.util.List;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FieldOccurrenceContainerTest {
    @Test
    void twoIndexingThreadsSeeTheCompleteFieldsOfASharedEntity() throws Exception {
        var author = new Entity();
        var name = mock(FieldOccurrence.class);
        author.setOccurrences(Set.of(name));
        var fieldNames = Map.of(1L, "name");
        var building = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        when(name.getFieldTypeId()).thenAnswer(call -> {
            building.countDown();
            assertTrue(resume.await(10, SECONDS));
            return 1L;
        });

        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> author.loadOcurrences(fieldNames));
            assertTrue(building.await(5, SECONDS));
            var secondStarted = new CountDownLatch(1);
            var secondFinished = new CountDownLatch(1);
            var second = executor.submit(() -> {
                secondStarted.countDown();
                author.loadOcurrences(fieldNames);
                var observed = List.copyOf(author.getFieldOccurrences("name"));
                secondFinished.countDown();
                return observed;
            });
            assertTrue(secondStarted.await(5, SECONDS));
            // Give an unprotected reader a chance to observe the unfinished map.
            secondFinished.await(300, MILLISECONDS);
            resume.countDown();
            first.get(5, SECONDS);
            assertEquals(List.of(name), second.get(5, SECONDS));
        } finally {
            resume.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void aFailedLoadCanBeRetriedOnTheSameEntity() {
        var author = new Entity();
        var name = mock(FieldOccurrence.class);
        author.setOccurrences(Set.of(name));
        when(name.getFieldTypeId()).thenThrow(new IllegalStateException("field unavailable")).thenReturn(1L);
        var fieldNames = Map.of(1L, "name");

        assertThrows(IllegalStateException.class, () -> author.loadOcurrences(fieldNames));
        author.loadOcurrences(fieldNames);
        assertEquals(List.of(name), List.copyOf(author.getFieldOccurrences("name")));
    }

    @Test
    void changingTheOccurrencesInvalidatesTheFieldIndex() throws Exception {
        var author = new Entity();
        var first = mock(FieldOccurrence.class);
        var second = mock(FieldOccurrence.class);
        when(first.getFieldName()).thenReturn("first");
        when(second.getFieldName()).thenReturn("second");
        when(second.getContent()).thenReturn("value");
        author.setOccurrences(new HashSet<>(Set.of(first)));
        assertEquals(Set.of("first"), author.getOccurrencesAsMap().keySet());
        author.addFieldOccurrence(second);
        assertEquals(Set.of("first", "second"), author.getOccurrencesAsMap().keySet());
        author.setOccurrences(new HashSet<>(Set.of(second)));
        assertEquals(Set.of("second"), author.getOccurrencesAsMap().keySet());
        author.removeAllFieldOccurrences();
        assertTrue(author.getOccurrencesAsMap().isEmpty());
    }
}
