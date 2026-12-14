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
        @DisplayName("event 기반 처리 중이어도 중단 의심·일시정지 예약은 30초 간격으로 조회한다")
        void it_keeps_polling_interval_for_pending_interruption() {
            // Given
            when(eventDrivenPolicy.isEnabled()).thenReturn(true);
            tracker.recordQueried(1L, NOW);

            // When & Then
            assertThat(tracker.isDue(1L, true, NOW.plusSeconds(30))).isTrue();
        }
    }

    @Nested
    @DisplayName("recordFailed 메서드는")
    class Describe_recordFailed {

        @Test
        @DisplayName("event 기반 처리 중이어도 실패한 예약은 30초 뒤에 다시 조회하고, 다시 조회하면 보정 주기로 돌아간다")
        void it_retries_failed_reservation_with_polling_interval() {
            // Given
            when(eventDrivenPolicy.isEnabled()).thenReturn(true);
            tracker.recordQueried(1L, NOW);

            // When
            tracker.recordFailed(1L);

            // Then
            assertThat(tracker.isDue(1L, false, NOW.plusSeconds(29))).isFalse();
            assertThat(tracker.isDue(1L, false, NOW.plusSeconds(30))).isTrue();
            tracker.recordQueried(1L, NOW.plusSeconds(30));
            assertThat(tracker.isDue(1L, false, NOW.plusSeconds(60))).isFalse();
        }
    }

    @Nested
    @DisplayName("isEventDue 메서드는")
    class Describe_isEventDue {

        @Test
        @DisplayName("새 event가 기록되지 않은 예약이면 조회 차례로 보지 않는다")
        void it_is_not_due_without_event() {
            assertThat(tracker.isEventDue(1L, NOW)).isFalse();
        }

        @Test
        @DisplayName("직전 조회 후 10초가 지나야 조회하고, 그 전에는 event를 남겨 둔다")
        void it_waits_min_interval_and_keeps_event() {
            // Given
            tracker.recordQueried(1L, NOW);
            tracker.markEventTriggered(1L);

            // When & Then
            assertThat(tracker.isEventDue(1L, NOW.plusSeconds(9))).isFalse();
            assertThat(tracker.isEventDue(1L, NOW.plusSeconds(10))).isTrue();
        }

        @Test
        @DisplayName("조회하면 남아 있던 event 기록을 지운다")
        void it_clears_event_after_query() {
            // Given
            tracker.markEventTriggered(1L);

            // When
            tracker.recordQueried(1L, NOW);

            // Then
            assertThat(tracker.isEventDue(1L, NOW.plusMinutes(1))).isFalse();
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
