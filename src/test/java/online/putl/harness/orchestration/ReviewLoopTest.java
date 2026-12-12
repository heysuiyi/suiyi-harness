package online.putl.harness.orchestration;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ReviewLoopTest {
    @Test void onlyReviewableCandidatesCanBeReturnedForRepair() {
        var reviewed = new ArrayList<Integer>();
        var attempts = new AtomicInteger();
        var result = ReviewLoop.<Integer, String>run(4, (previous, issue) -> {
            return switch (attempts.incrementAndGet()) {
                case 1 -> {
                    assertNull(previous);
                    assertNull(issue);
                    yield 3;
                }
                case 2 -> {
                    assertEquals(3, previous);
                    assertEquals("not even", issue);
                    yield -2;
                }
                case 3 -> {
                    assertNull(previous);
                    assertEquals("negative", issue);
                    yield 2;
                }
                default -> throw new AssertionError("Already approved");
            };
        }, n -> n < 0 ? Optional.of("negative") : Optional.empty(), n -> {
            reviewed.add(n);
            return n % 2 == 0 ? Optional.empty() : Optional.of("not even");
        });
        assertEquals(Optional.of(2), result);
        assertEquals(List.of(3, 2), reviewed);
    }

    @Test void missingOutputsConsumeAttemptsWithoutReachingTheReviewer() {
        var attempts = new AtomicInteger();
        var result = ReviewLoop.<String, String>run(2, (previous, issue) -> {
            assertNull(previous);
            if (attempts.incrementAndGet() == 2) assertEquals("missing", issue);
            return null;
        }, value -> Optional.of("missing"), value -> fail());
        assertTrue(result.isEmpty());
        assertEquals(2, attempts.get());
    }

    @Test void neverPublishesRejectedResultsOrRetriesExceptions() {
        var reviews = new AtomicInteger();
        assertTrue(ReviewLoop.<String, Integer>run(2, (previous, issue) -> "candidate",
                value -> Optional.empty(), value -> Optional.of(reviews.incrementAndGet())).isEmpty());
        assertEquals(2, reviews.get());
        var failure = new IllegalStateException("review unavailable");
        assertSame(failure, assertThrows(IllegalStateException.class, () ->
                ReviewLoop.<String, Integer>run(2, (previous, issue) -> "candidate",
                        value -> Optional.empty(), value -> {
                            reviews.incrementAndGet();
                            throw failure;
                        })));
        assertEquals(3, reviews.get());
    }

    @Test void refusesInvalidLimitsBeforeGenerating() {
        assertThrows(IllegalArgumentException.class, () ->
                ReviewLoop.run(0, (previous, issue) -> fail(), value -> fail(), value -> fail()));
    }
}
