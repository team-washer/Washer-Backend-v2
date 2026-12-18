package team.washer.server.v2.domain.smartthings.scheduler;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import team.washer.server.v2.domain.reservation.service.CancelOverdueReservationService;
import team.washer.server.v2.domain.smartthings.service.ShutdownIdleMachinesService;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsCallContext;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsCallSource;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsOperationTimePolicy;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsQuotaGuard;

/**
 * RESERVED 예약의 타임아웃을 정리한 뒤, 활성 예약이 없는 기기의 전원을 차단한다.
 *
 * <p>
 * 두 작업의 순서가 중요하다. 타임아웃이 지난 RESERVED 예약은 전원 차단 대상 판정에서 활성 예약으로 세지 않으므로, 먼저 정리하지
 * 않으면 늦게 시작한 예약이 구제되기 전에 작동 중인 기기의 전원이 꺼질 수 있다. 타임아웃 정리는 기기가 작동 중이면 예약을
 * RUNNING으로 살리고({@code CancelOverdueReservationService}), 그렇지 않으면 예약을 취소한다. 그
 * 결과를 확정한 뒤 전원을 차단하므로, 꺼지는 기기는 실제로 예약 없이 켜진 기기뿐이다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class IdleMachineShutdownScheduler {

    private static final long SHUTDOWN_CHECK_INTERVAL = 60000;

    private final CancelOverdueReservationService cancelOverdueReservationService;
    private final ShutdownIdleMachinesService shutdownIdleMachinesService;
    private final SmartThingsOperationTimePolicy operationTimePolicy;
    private final SmartThingsQuotaGuard quotaGuard;

    /**
     * 운영 시간 외에는 라이프사이클 스케줄러가 멈춰 있어 RESERVED → RUNNING 전환이 일어나지 않는다. 그 시간대에 타임아웃만 계속
     * 돌면 예약이 자동 시작 기회 없이 취소되고 패널티까지 부과되므로, 운영 시간을 먼저 확인한다.
     *
     * <p>
     * SmartThings 호출 한도 초과로 호출이 중단된 동안에도 타임아웃 정리는 계속한다. 상태 조회가 즉시 실패해 상태를 모르는 채로
     * 넘어가더라도, 더 새로운 예약과의 충돌 취소나 상태 미확인 유예 이후 취소처럼 DB만으로 확정되는 정리가 있기 때문이다. 전원 차단은 상태
     * 없이는 할 수 없으므로 중단 동안 건너뛴다.
     */
    @Scheduled(fixedDelay = SHUTDOWN_CHECK_INTERVAL)
    public void shutdownIdleMachines() {
        if (!operationTimePolicy.isOperationAllowed()) {
            log.debug("reservation timeout and idle shutdown skipped outside operation hours");
            return;
        }

        try {
            SmartThingsCallContext.run(SmartThingsCallSource.LIFECYCLE, cancelOverdueReservationService::execute);
        } catch (Exception e) {
            log.error("reservation timeout check failed for RESERVED, skipping idle shutdown", e);
            return;
        }

        if (quotaGuard.isPaused()) {
            log.debug("idle shutdown skipped while smartthings calls are paused");
            return;
        }

        try {
            SmartThingsCallContext.run(SmartThingsCallSource.IDLE_SHUTDOWN, shutdownIdleMachinesService::execute);
        } catch (Exception e) {
            log.error("idle shutdown check failed", e);
        }
    }
}
