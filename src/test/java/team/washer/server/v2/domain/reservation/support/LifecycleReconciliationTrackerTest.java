package team.washer.server.v2.domain.reservation.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsEventDrivenPolicy;

@DisplayName("LifecycleReconciliationTracker 클래스의")
class LifecycleReconciliationTrackerTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 14, 12, 0);

    private SmartThingsEventDrivenPolicy eventDrivenPolicy;
    private LifecycleReconciliationTracker tracker;

    @BeforeEach
    void setUp() {
        eventDrivenPolicy = mock(SmartThingsEventDrivenPolicy.class);
        lenient().when(eventDrivenPolicy.reconciliationInterval()).thenReturn(Duration.ofMinutes(5));
        tracker = new LifecycleReconciliationTracker(eventDrivenPolicy);
    }

    @Nested
    @DisplayName("isDue 메서드는")
    class Describe_isDue {

        @Test
        @DisplayName("조회 기록이 없는 예약이면 조회할 차례로 본다")
        void it_is_due_without_record() {
            assertThat(tracker.isDue(1L, false, NOW)).isTrue();
        }

        @Test
        @DisplayName("event 기반 처리가 꺼져 있으면 30초가 지나야 다시 조회한다")
        void it_uses_polling_interval_when_disabled() {
            // Given
            when(eventDrivenPolicy.isEnabled()).thenReturn(false);
            tracker.recordQueried(1L, NOW);

            // When & Then
            assertThat(tracker.isDue(1L, false, NOW.plusSeconds(29))).isFalse();
            assertThat(tracker.isDue(1L, false, NOW.plusSeconds(30))).isTrue();
        }

        @Test
        @DisplayName("event 기반 처리가 켜져 있으면 보정 주기가 지나야 다시 조회한다")
        void it_uses_reconciliation_interval_when_enabled() {
            // Given
            when(eventDrivenPolicy.isEnabled()).thenReturn(true);
            tracker.recordQueried(1L, NOW);

            // When & Then
            assertThat(tracker.isDue(1L, false, NOW.plusMinutes(4))).isFalse();
            assertThat(tracker.isDue(1L, false, NOW.plusMinutes(5))).isTrue();
        }

        @Test
        @DisplayName("event 기반 처리 중이어도 중단 의심 예약은 30초 간격으로 조회한다")
        void it_keeps_polling_interval_for_pending_interruption() {
            // Given
            when(eventDrivenPolicy.isEnabled()).thenReturn(true);
            tracker.recordQueried(1L, NOW);

            // When & Then
            assertThat(tracker.isDue(1L, true, NOW.plusSeconds(30))).isTrue();
        }
    }

    @Nested
    @DisplayName("retainOnly 메서드는")
    class Describe_retainOnly {

        @Test
        @DisplayName("활성 예약이 아닌 기록을 지워 다시 활성화되면 바로 조회한다")
        void it_removes_inactive_records() {
            // Given
            when(eventDrivenPolicy.isEnabled()).thenReturn(true);
            tracker.recordQueried(1L, NOW);
            tracker.recordQueried(2L, NOW);

            // When
            tracker.retainOnly(List.of(2L));

            // Then
            assertThat(tracker.isDue(1L, false, NOW.plusSeconds(1))).isTrue();
            assertThat(tracker.isDue(2L, false, NOW.plusSeconds(1))).isFalse();
        }
    }
}
