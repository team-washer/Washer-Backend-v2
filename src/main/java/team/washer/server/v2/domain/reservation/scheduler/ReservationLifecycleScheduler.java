package team.washer.server.v2.domain.reservation.scheduler;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import team.washer.server.v2.domain.reservation.service.ProcessReservationLifecycleService;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsCallContext;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsCallSource;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsOperationTimePolicy;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsQuotaGuard;

/**
 * 예약 라이프사이클 처리 스케줄러.
 *
 * <p>
 * webhook event를 빠르게 반영하도록 5초마다 실행한다. 실행마다 SmartThings를 호출하지는 않으며, 예약별 조회 간격은
 * {@link team.washer.server.v2.domain.reservation.support.LifecycleReconciliationTracker}가
 * 정한다. event 기반 처리가 꺼져 있으면 예약마다 30초 간격으로 조회한다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ReservationLifecycleScheduler {

    private static final long LIFECYCLE_CHECK_INTERVAL = 5000;

    private final ProcessReservationLifecycleService processReservationLifecycleService;
    private final SmartThingsOperationTimePolicy operationTimePolicy;
    private final SmartThingsQuotaGuard quotaGuard;

    @Scheduled(fixedDelay = LIFECYCLE_CHECK_INTERVAL)
    public void processLifecycle() {
        if (!operationTimePolicy.isOperationAllowed()) {
            log.debug("운영 시간 외 - 예약 라이프사이클 스케줄러 건너뜀");
            return;
        }
        // 호출 한도 초과로 SmartThings 호출이 중단된 동안에는 상태를 조회할 수 없으므로 이번 주기를 건너뛴다
        if (quotaGuard.isPaused()) {
            log.debug("reservation lifecycle skipped while smartthings calls are paused");
            return;
        }
        try {
            log.debug("Starting reservation lifecycle processing");
            SmartThingsCallContext.run(SmartThingsCallSource.LIFECYCLE, processReservationLifecycleService::execute);
            log.debug("Reservation lifecycle processing completed");
        } catch (Exception e) {
            log.error("Reservation lifecycle processing failed", e);
        }
    }
}
