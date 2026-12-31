package com.aireviewer.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class RequestPacerTest {

    private long now;
    private final List<Duration> waits = new ArrayList<>();

    private RequestPacer pacer(int requestsPerMinute) {
        return new RequestPacer(requestsPerMinute, () -> now, nanos -> {
            waits.add(Duration.ofNanos(nanos));
            now += nanos;
        });
    }

    private void pass(Duration time) {
        now += time.toNanos();
    }

    @Test
    void requests_within_the_limit_are_not_delayed() throws Exception {
        RequestPacer pacer = pacer(3);

        for (int i = 0; i < 3; i++) {
            pacer.awaitTurn();
        }

        assertThat(waits).isEmpty();
    }

    @Test
    void further_requests_wait_until_the_oldest_one_is_a_minute_old() throws Exception {
        RequestPacer pacer = pacer(2);
        pacer.awaitTurn();
        pass(Duration.ofSeconds(20));
        pacer.awaitTurn();
        pass(Duration.ofSeconds(10));

        pacer.awaitTurn();
        pacer.awaitTurn();

        assertThat(waits).containsExactly(Duration.ofSeconds(30), Duration.ofSeconds(20));
    }

    @Test
    void a_quiet_minute_frees_the_whole_limit() throws Exception {
        RequestPacer pacer = pacer(2);
        pacer.awaitTurn();
        pacer.awaitTurn();
        pass(Duration.ofMinutes(2));

        pacer.awaitTurn();
        pacer.awaitTurn();

        assertThat(waits).isEmpty();
    }

    @Test
    void zero_switches_pacing_off() throws Exception {
        RequestPacer pacer = pacer(0);

        for (int i = 0; i < 100; i++) {
            pacer.awaitTurn();
        }

        assertThat(waits).isEmpty();
    }

    @Test
    void an_interrupted_wait_does_not_block_the_next_request() throws Exception {
        List<Long> interrupted = new ArrayList<>();
        RequestPacer pacer = new RequestPacer(1, () -> now, nanos -> {
            if (interrupted.isEmpty()) {
                interrupted.add(nanos);
                throw new InterruptedException();
            }
            now += nanos;
        });
        pacer.awaitTurn();

        assertThatThrownBy(pacer::awaitTurn).isInstanceOf(InterruptedException.class);
        pacer.awaitTurn();

        assertThat(Duration.ofNanos(now)).isEqualTo(Duration.ofMinutes(1));
    }
}
