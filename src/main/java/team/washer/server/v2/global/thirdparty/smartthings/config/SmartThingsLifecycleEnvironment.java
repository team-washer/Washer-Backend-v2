package team.washer.server.v2.global.thirdparty.smartthings.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * SmartThings webhook event 기반 예약 lifecycle 처리 설정
 *
 * @param eventDrivenEnabled
 *            webhook event로 예약 lifecycle을 처리하고 상태 조회를 보정 주기로 줄일지 여부. webhook 수신
 *            ({@code third-party.smartthings.webhook.enabled})도 켜져 있어야 적용된다
 * @param reconciliationIntervalSeconds
 *            event 기반 처리 중 활성 예약마다 SmartThings 상태를 다시 조회하는 보정 주기(초)
 */
@ConfigurationProperties(prefix = "third-party.smartthings.lifecycle")
public record SmartThingsLifecycleEnvironment(boolean eventDrivenEnabled, long reconciliationIntervalSeconds) {

    private static final long DEFAULT_RECONCILIATION_INTERVAL_SECONDS = 300;
    private static final long MIN_RECONCILIATION_INTERVAL_SECONDS = 30;

    public SmartThingsLifecycleEnvironment {
        if (reconciliationIntervalSeconds <= 0) {
            reconciliationIntervalSeconds = DEFAULT_RECONCILIATION_INTERVAL_SECONDS;
        }
        if (reconciliationIntervalSeconds < MIN_RECONCILIATION_INTERVAL_SECONDS) {
            reconciliationIntervalSeconds = MIN_RECONCILIATION_INTERVAL_SECONDS;
        }
    }
}
