package team.washer.server.v2.global.thirdparty.smartthings;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsApiCallCounter.SourceCount;

@DisplayName("SmartThingsApiCallCounter 출처별 호출 수 집계")
class SmartThingsApiCallCounterTest {

    private final SmartThingsApiCallCounter callCounter = new SmartThingsApiCallCounter();

    @Nested
    @DisplayName("drain 호출 시")
    class DrainTest {

        @Test
        @DisplayName("보낸 요청과 보내지 않은 요청을 출처별로 따로 반환한다")
        void shouldReturnSentAndBlockedPerSource() {
            // Given
            callCounter.recordSent(SmartThingsCallSource.DISPLAY);
            callCounter.recordSent(SmartThingsCallSource.DISPLAY);
            callCounter.recordSent(SmartThingsCallSource.LIFECYCLE);
            callCounter.recordBlocked(SmartThingsCallSource.LIFECYCLE);
            callCounter.recordBlocked(SmartThingsCallSource.IDLE_SHUTDOWN);

            // When
            final var counts = callCounter.drain();

            // Then
            assertThat(counts).containsExactly(new SourceCount(SmartThingsCallSource.DISPLAY, 2, 0),
                    new SourceCount(SmartThingsCallSource.LIFECYCLE, 1, 1),
                    new SourceCount(SmartThingsCallSource.IDLE_SHUTDOWN, 0, 1),
                    new SourceCount(SmartThingsCallSource.COMMAND, 0, 0),
                    new SourceCount(SmartThingsCallSource.OTHER, 0, 0));
        }

        @Test
        @DisplayName("반환한 뒤 모든 값을 0으로 되돌린다")
        void shouldResetAfterDrain() {
            // Given
            callCounter.recordSent(SmartThingsCallSource.COMMAND);
            callCounter.recordBlocked(SmartThingsCallSource.OTHER);
            callCounter.drain();

            // When
            final var counts = callCounter.drain();

            // Then
            assertThat(counts).allSatisfy(count -> {
                assertThat(count.sent()).isZero();
                assertThat(count.blocked()).isZero();
            });
        }
    }
}
