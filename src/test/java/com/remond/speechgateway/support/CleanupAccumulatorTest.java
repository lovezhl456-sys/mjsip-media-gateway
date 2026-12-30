package com.remond.speechgateway.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class CleanupAccumulatorTest {

    @Test
    void runsEveryCleanupAndAggregatesFailures() {
        CleanupAccumulator cleanup = new CleanupAccumulator();
        List<String> completed = new ArrayList<>();
        IllegalStateException first = new IllegalStateException("first");
        IllegalArgumentException second = new IllegalArgumentException("second");

        cleanup.attempt(() -> {
            throw first;
        });
        cleanup.attempt(() -> completed.add("middle"));
        cleanup.attempt(() -> {
            throw second;
        });
        cleanup.attempt(() -> completed.add("last"));

        assertThat(completed).containsExactly("middle", "last");
        assertThatThrownBy(cleanup::rethrowIfFailed)
                .isSameAs(first)
                .satisfies(error -> assertThat(error.getSuppressed()).containsExactly(second));
    }

    @Test
    void preservesAnErrorWhileStillRunningLaterCleanup() {
        CleanupAccumulator cleanup = new CleanupAccumulator();
        List<String> completed = new ArrayList<>();
        AssertionError failure = new AssertionError("fatal cleanup failure");

        cleanup.attempt(() -> {
            throw failure;
        });
        cleanup.attempt(() -> completed.add("released"));

        assertThat(completed).containsExactly("released");
        assertThatThrownBy(cleanup::rethrowIfFailed).isSameAs(failure);
    }
}
