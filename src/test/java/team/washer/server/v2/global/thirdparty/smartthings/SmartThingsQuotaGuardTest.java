package team.washer.server.v2.global.thirdparty.smartthings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import team.washer.server.v2.global.thirdparty.discord.service.DiscordErrorNotificationService;

@DisplayName("SmartThingsQuotaGuard 클래스의")
class SmartThingsQuotaGuardTest {

    private MutableClock clock;
    private DiscordErrorNotificationService discordErrorNotificationService;
    private SmartThingsQuotaGuard quotaGuard;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-12-14T12:00:00Z"));
        discordErrorNotificationService = mock(DiscordErrorNotificationService.class);
        final ObjectProvider<DiscordErrorNotificationService> provider = mock(ObjectProvider.class);
        given(provider.getIfAvailable()).willReturn(discordErrorNotificationService);
        quotaGuard = new SmartThingsQuotaGuard(clock, provider);
    }

    @Nested
    @DisplayName("402를 기록하면")
    class Describe_recordPaymentRequired {

        @Test
        @DisplayName("중단 시간 동안만 호출을 중단한다")
        void it_pauses_calls_for_pause_duration() {
            // Given
            assertThat(quotaGuard.isPaused()).isFalse();

            // When
            quotaGuard.recordPaymentRequired();

            // Then
            assertThat(quotaGuard.isPaused()).isTrue();
            clock.advance(SmartThingsQuotaGuard.PAUSE_DURATION.minusSeconds(1));
            assertThat(quotaGuard.isPaused()).isTrue();
            clock.advance(Duration.ofSeconds(1));
            assertThat(quotaGuard.isPaused()).isFalse();
        }

        @Test
        @DisplayName("재확인 호출이 계속 402를 받는 동안에는 Discord 알림을 한 번만 보낸다")
        void it_notifies_once_per_episode() {
            // Given
            quotaGuard.recordPaymentRequired();

            // When
            for (var i = 0; i < 10; i++) {
                clock.advance(SmartThingsQuotaGuard.PAUSE_DURATION.plusMinutes(1));
                quotaGuard.recordPaymentRequired();
            }

            // Then
            then(discordErrorNotificationService).should(times(1)).notifyError(any(), anyMap());
        }

        @Test
        @DisplayName("402가 끊긴 뒤 다시 받으면 새 구간으로 보고 다시 알린다")
        void it_notifies_again_after_episode_ends() {
            // Given
            quotaGuard.recordPaymentRequired();

            // When
            clock.advance(SmartThingsQuotaGuard.ALERT_RESET_AFTER);
            quotaGuard.recordPaymentRequired();

            // Then
            then(discordErrorNotificationService).should(times(2)).notifyError(any(), anyMap());
        }
    }

    private static final class MutableClock extends Clock {

        private Instant instant;

        private MutableClock(final Instant instant) {
            this.instant = instant;
        }

        private void advance(final Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
