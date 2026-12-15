package team.washer.server.v2.global.thirdparty.smartthings;

import java.time.Duration;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import team.washer.server.v2.global.thirdparty.smartthings.config.SmartThingsLifecycleEnvironment;
import team.washer.server.v2.global.thirdparty.smartthings.config.SmartThingsWebhookEnvironment;

/**
 * webhook event 기반 예약 lifecycle 처리 적용 여부 정책
 *
 * <p>
 * webhook 수신과 event 기반 처리 설정이 모두 켜져 있을 때만 적용한다. 둘 중 하나라도 꺼지면 event가 들어오지 않거나 쓰지
 * 않으므로 기존처럼 30초 주기 상태 조회로 동작한다. 설정을 끄는 것만으로 polling 중심으로 되돌릴 수 있다.
 * </p>
 */
@Component
@RequiredArgsConstructor
public class SmartThingsEventDrivenPolicy {

    private final SmartThingsWebhookEnvironment webhookEnvironment;
    private final SmartThingsLifecycleEnvironment lifecycleEnvironment;

    /**
     * webhook event 기반 처리를 적용하는지 반환한다.
     */
    public boolean isEnabled() {
        return webhookEnvironment.enabled() && lifecycleEnvironment.eventDrivenEnabled();
    }

    /**
     * event 기반 처리 중 활성 예약의 보정 조회 주기를 반환한다.
     */
    public Duration reconciliationInterval() {
        return Duration.ofSeconds(lifecycleEnvironment.reconciliationIntervalSeconds());
    }
}
