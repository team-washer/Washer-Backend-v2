package team.washer.server.v2.global.thirdparty.smartthings;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;
import team.washer.server.v2.global.common.error.code.ErrorCode;
import team.washer.server.v2.global.common.error.exception.ErrorCodeException;
import team.washer.server.v2.global.thirdparty.discord.service.DiscordErrorNotificationService;

/**
 * SmartThings가 {@code 402 Payment Required}를 반환하면 외부 호출을 일시 중단한다.
 *
 * <p>
 * 공식 문서상 402의 원인은 결제 만료, 플랜 구독 없음, 플랜 사용량 한도 초과 세 가지이며, 문서는 플랜 문제가 해결될 때까지
 * 재시도하지 말고 요청을 멈추라고 안내한다. 이 서버에서는 월 호출 한도 초과가 주된 원인이다.
 * </p>
 *
 * <p>
 * 한도를 넘긴 뒤에는 모든 호출이 같은 이유로 거절되므로, 402를 받으면 {@link #PAUSE_DURATION} 동안
 * SmartThings API 호출을 보내지 않고 즉시 실패시킨다. 중단이 끝나면 다음 호출 하나가 다시 한도를 확인하는 역할을 한다. 다시
 * 402를 받으면 중단을 이어 가고, 받지 않으면 정상 호출로 돌아간다.
 * </p>
 *
 * <p>
 * Discord 알림은 한도 초과 구간마다 한 번만 보낸다. 성공 응답을 감지할 수단이 없으므로, 마지막 402 이후
 * {@link #ALERT_RESET_AFTER}가 지나도록 402가 다시 오지 않았으면 구간이 끝난 것으로 보고 다음 402를 새 구간으로
 * 알린다. 스케줄러가 계속 도는 동안에는 중단이 끝날 때마다 재확인 호출이 일어나 구간이 이어진다.
 * </p>
 *
 * <p>
 * 상태는 인스턴스 메모리에만 두므로 인스턴스마다 한 번씩 알림이 갈 수 있다.
 * </p>
 */
@Component
@Slf4j
public class SmartThingsQuotaGuard {

    public static final Duration PAUSE_DURATION = Duration.ofMinutes(10);
    public static final Duration ALERT_RESET_AFTER = Duration.ofHours(1);

    private final Clock clock;
    private final ObjectProvider<DiscordErrorNotificationService> discordErrorNotificationServiceProvider;

    private Instant pausedUntil;
    private Instant lastRejectedAt;

    @Autowired
    public SmartThingsQuotaGuard(
            final ObjectProvider<DiscordErrorNotificationService> discordErrorNotificationServiceProvider) {
        this(Clock.systemUTC(), discordErrorNotificationServiceProvider);
    }

    SmartThingsQuotaGuard(final Clock clock,
            final ObjectProvider<DiscordErrorNotificationService> discordErrorNotificationServiceProvider) {
        this.clock = clock;
        this.discordErrorNotificationServiceProvider = discordErrorNotificationServiceProvider;
    }

    /**
     * 한도 초과로 SmartThings 호출이 중단된 상태인지 확인한다.
     */
    public synchronized boolean isPaused() {
        return pausedUntil != null && clock.instant().isBefore(pausedUntil);
    }

    /**
     * SmartThings가 402를 반환했음을 기록하고 호출을 중단한다. 새 한도 초과 구간이면 Discord로 한 번 알린다.
     */
    public void recordPaymentRequired() {
        final boolean newEpisode;
        final Instant resumeAt;
        synchronized (this) {
            final var now = clock.instant();
            newEpisode = lastRejectedAt == null || !now.isBefore(lastRejectedAt.plus(ALERT_RESET_AFTER));
            lastRejectedAt = now;
            pausedUntil = now.plus(PAUSE_DURATION);
            resumeAt = pausedUntil;
        }
        log.warn("smartthings api payment required, pausing calls resumeAt={} newEpisode={}", resumeAt, newEpisode);
        if (newEpisode) {
            notifyQuotaExceeded();
        }
    }

    private void notifyQuotaExceeded() {
        final var discordErrorNotificationService = discordErrorNotificationServiceProvider.getIfAvailable();
        if (discordErrorNotificationService == null) {
            return;
        }
        try {
            discordErrorNotificationService.notifyError(new ErrorCodeException(ErrorCode.SMARTTHINGS_QUOTA_EXCEEDED),
                    Map.of("Operation",
                            "smartthings_api_payment_required",
                            "조치 필요",
                            "SmartThings Developer Console에서 결제·플랜 구독 상태와 API 사용량 확인. 해결될 때까지 "
                                    + PAUSE_DURATION.toMinutes() + "분 간격으로만 재확인하며 기기 상태 조회와 제어가 실패합니다."));
        } catch (Exception e) {
            log.error("smartthings payment required alert failed errorType={}", e.getClass().getSimpleName());
        }
    }
}
