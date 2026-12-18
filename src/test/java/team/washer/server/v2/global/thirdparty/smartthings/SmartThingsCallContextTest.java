package team.washer.server.v2.global.thirdparty.smartthings;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("SmartThingsCallContext 호출 출처 전달")
class SmartThingsCallContextTest {

    @Nested
    @DisplayName("출처를 지정하지 않으면")
    class UnboundTest {

        @Test
        @DisplayName("현재 출처가 비어 있다")
        void shouldBeEmpty() {
            // Given & When
            final var source = SmartThingsCallContext.current();

            // Then
            assertThat(source).isEmpty();
        }
    }

    @Nested
    @DisplayName("출처를 지정해 실행하면")
    class BoundTest {

        @Test
        @DisplayName("작업 안에서 지정한 출처를 읽고, 작업이 끝나면 풀린다")
        void shouldBindOnlyWithinTask() {
            // Given & When
            final var inside = SmartThingsCallContext.call(SmartThingsCallSource.LIFECYCLE,
                    SmartThingsCallContext::current);

            // Then
            assertThat(inside).contains(SmartThingsCallSource.LIFECYCLE);
            assertThat(SmartThingsCallContext.current()).isEmpty();
        }

        @Test
        @DisplayName("propagate로 감싼 비동기 작업에도 출처가 이어진다")
        void shouldPropagateToAsyncTask() {
            // Given & When
            final var propagated = SmartThingsCallContext.call(SmartThingsCallSource.IDLE_SHUTDOWN,
                    () -> CompletableFuture
                            .supplyAsync(SmartThingsCallContext.propagate(SmartThingsCallContext::current)).join());
            final var notPropagated = SmartThingsCallContext.call(SmartThingsCallSource.IDLE_SHUTDOWN,
                    () -> CompletableFuture.supplyAsync(SmartThingsCallContext::current).join());

            // Then
            assertThat(propagated).contains(SmartThingsCallSource.IDLE_SHUTDOWN);
            assertThat(notPropagated).isEqualTo(Optional.empty());
        }
    }
}
