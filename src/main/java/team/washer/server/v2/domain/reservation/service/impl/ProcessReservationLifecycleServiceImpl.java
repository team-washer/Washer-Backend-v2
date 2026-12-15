package team.washer.server.v2.domain.reservation.service.impl;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import team.washer.server.v2.domain.reservation.service.ProcessReservationLifecycleService;
import team.washer.server.v2.domain.reservation.service.impl.ReservationLifecycleProcessor.CompletedMachine;
import team.washer.server.v2.domain.reservation.service.impl.ReservationLifecycleProcessor.LifecycleTarget;
import team.washer.server.v2.domain.reservation.service.impl.ReservationLifecycleProcessor.RunningTarget;
import team.washer.server.v2.domain.reservation.support.LifecycleReconciliationTracker;
import team.washer.server.v2.domain.reservation.support.LongRunningReservationMonitor;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto;
import team.washer.server.v2.domain.smartthings.support.DeviceEventTriggerSupport;
import team.washer.server.v2.domain.smartthings.support.DeviceObservationSupport;
import team.washer.server.v2.domain.smartthings.support.DeviceShutdownSupport;
import team.washer.server.v2.domain.smartthings.support.MachineShutdownClaimSupport;
import team.washer.server.v2.global.common.error.code.ErrorCode;
import team.washer.server.v2.global.common.error.exception.ErrorCodeException;
import team.washer.server.v2.global.thirdparty.discord.service.DiscordErrorNotificationService;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsEventDrivenPolicy;
import team.washer.server.v2.global.thirdparty.smartthings.feign.SmartThingsErrorMapper;
import team.washer.server.v2.global.util.DateTimeUtil;

/**
 * 예약 라이프사이클 스케줄링 진입점.
 *
 * <p>
 * 처리 대상 조회와 개별 예약의 DB 갱신은 {@link ReservationLifecycleProcessor}가 독립 트랜잭션으로
 * 수행하고, 이 클래스는 트랜잭션 밖에서 SmartThings 외부 API를 호출한 뒤 그 결과를 넘겨주는 조율만 담당한다. 외부 API
 * 호출이 DB 커넥션을 점유하지 않도록 하기 위함이다.
 *
 * <p>
 * 예약이 완료되면 트랜잭션이 끝난 뒤 완료 판정에 사용한 기기 상태로 전원을 차단한다. 서버는 전원을 켜지 않으므로 다음 예약자가 직접
 * 기기를 켜야만 동작한다. 전원 차단이 SmartThings 권한 오류로 실패하면 남은 예약도 같은 이유로 실패하므로, 유휴 기기 종료
 * 스케줄러와 마찬가지로 Discord로 한 번만 알리고 이번 주기를 중단한다.
 *
 * <p>
 * RUNNING 예약의 기기 상태 조회 실패는 연속 실패 횟수와 함께 기록하고, 매 주기 끝에 장기 실행 예약을
 * {@link LongRunningReservationMonitor}로 보고한다. 장기 실행 예약도 자동으로 완료하지 않고 완료 신호를 받을
 * 때까지 기존 판정을 따른다.
 *
 * <p>
 * webhook event 기반 처리가 켜져 있으면 새 event가 온 기기의 활성 예약만 바로 처리하고, 나머지 활성 예약은
 * {@link LifecycleReconciliationTracker}가 정한 보정 주기마다 조회한다. event를 놓쳐도 보정 조회가
 * 상태를 맞추며, 판정에 쓰는 상태는 {@link DeviceObservationSupport}가 조회한 snapshot에 event를
 * 병합해 만든다. 꺼져 있으면 예약마다 30초 간격으로 조회하는 기존 동작과 같다. 상태 전이는 어느 경로든 같은
 * {@link ReservationLifecycleProcessor}가 예약 행 잠금과 상태 재검증 아래 처리하므로 event와 보정 조회가
 * 겹쳐도 전이와 알림이 중복되지 않는다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProcessReservationLifecycleServiceImpl implements ProcessReservationLifecycleService {

    public static final String LIFECYCLE_RUN_ID_MDC_KEY = "lifecycleRunId";
    private static final String TRIGGER_EVENT = "event";
    private static final String TRIGGER_RECONCILIATION = "reconciliation";

    private final ReservationLifecycleProcessor reservationLifecycleProcessor;
    private final DeviceObservationSupport deviceObservationSupport;
    private final DeviceEventTriggerSupport deviceEventTriggerSupport;
    private final LifecycleReconciliationTracker reconciliationTracker;
    private final SmartThingsEventDrivenPolicy eventDrivenPolicy;
    private final DeviceShutdownSupport deviceShutdownSupport;
    private final MachineShutdownClaimSupport machineShutdownClaimSupport;
    private final LongRunningReservationMonitor longRunningReservationMonitor;

    @Autowired(required = false)
    private DiscordErrorNotificationService discordErrorNotificationService;

    @Override
    public void execute() {
        MDC.put(LIFECYCLE_RUN_ID_MDC_KEY, UUID.randomUUID().toString());
        try {
            final var now = DateTimeUtil.nowInKorea();
            final var triggeredDeviceIds = claimTriggeredDeviceIds();

            final var reservedTargets = reservationLifecycleProcessor.findReservedTargets();
            final var queriedReservationIds = processReservedToRunning(reservedTargets, triggeredDeviceIds, now);

            var runningTargets = reservationLifecycleProcessor.findRunningTargets();
            reconciliationTracker.retainOnly(Stream.concat(reservedTargets.stream().map(LifecycleTarget::reservationId),
                    runningTargets.stream().map(RunningTarget::reservationId)).toList());
            longRunningReservationMonitor
                    .retainOnly(runningTargets.stream().map(RunningTarget::reservationId).toList());
            processRunningToCompleted(runningTargets, triggeredDeviceIds, queriedReservationIds, now);
            reportLongRunningReservations(runningTargets);
        } finally {
            MDC.remove(LIFECYCLE_RUN_ID_MDC_KEY);
        }
    }

    /**
     * webhook event 기반 처리가 켜져 있으면 inbox에서 새 event를 가져가고, lifecycle을 바로 처리할 기기 ID를
     * 반환한다. event를 가져오지 못해도 보정 조회는 이어간다.
     */
    private Set<String> claimTriggeredDeviceIds() {
        if (!eventDrivenPolicy.isEnabled()) {
            return Set.of();
        }
        try {
            return deviceEventTriggerSupport.claimTriggeredDeviceIds();
        } catch (Exception e) {
            log.error("lifecycle event=device_event_claim_failed errorType={}", e.getClass().getSimpleName());
            return Set.of();
        }
    }

    /**
     * RESERVED 예약 중 조회 차례인 예약을 처리하고, 이번 주기에 조회한 예약 ID를 반환한다.
     */
    private Set<Long> processReservedToRunning(List<LifecycleTarget> targets,
            Set<String> triggeredDeviceIds,
            LocalDateTime now) {
        final var queriedReservationIds = new HashSet<Long>();
        for (var target : targets) {
            final var trigger = resolveTrigger(target
                    .reservationId(), target.deviceId(), false, triggeredDeviceIds, now);
            if (trigger == null) {
                continue;
            }
            reconciliationTracker.recordQueried(target.reservationId(), now);
            queriedReservationIds.add(target.reservationId());
            try {
                var status = deviceObservationSupport.observe(target.deviceId(), null, trigger);
                reservationLifecycleProcessor.processReservedToRunning(target.reservationId(), status);
            } catch (Exception e) {
                reconciliationTracker.recordFailed(target.reservationId());
                log.error("lifecycle event=reserved_processing_failed reservationId={} errorType={} errorCode={}",
                        target.reservationId(),
                        e.getClass().getSimpleName(),
                        getErrorCode(e));
            }
        }
        return queriedReservationIds;
    }

    /**
     * RUNNING 예약 중 조회 차례인 예약을 처리한다. 같은 주기에 RESERVED 단계에서 이미 조회한 예약은 다시 조회하지 않는다.
     */
    private void processRunningToCompleted(List<RunningTarget> targets,
            Set<String> triggeredDeviceIds,
            Set<Long> queriedReservationIds,
            LocalDateTime now) {
        for (var target : targets) {
            if (queriedReservationIds.contains(target.reservationId())) {
                continue;
            }
            final var trigger = resolveTrigger(target.reservationId(),
                    target.deviceId(),
                    target.interruptionPending() || target.paused(),
                    triggeredDeviceIds,
                    now);
            if (trigger == null) {
                continue;
            }
            reconciliationTracker.recordQueried(target.reservationId(), now);
            SmartThingsDeviceStatusResDto status;
            try {
                status = deviceObservationSupport.observe(target.deviceId(), target.startTime(), trigger);
                longRunningReservationMonitor.recordQuerySuccess(target.reservationId());
            } catch (Exception e) {
                reconciliationTracker.recordFailed(target.reservationId());
                var failures = longRunningReservationMonitor.recordQueryFailure(target.reservationId());
                log.warn(
                        "lifecycle event=status_query_failed reservationId={} consecutiveFailures={} errorType={} errorCode={}",
                        target.reservationId(),
                        failures,
                        e.getClass().getSimpleName(),
                        getErrorCode(e));
                continue;
            }
            try {
                var completedMachine = reservationLifecycleProcessor.processRunningToCompleted(target.reservationId(),
                        status);
                if (completedMachine.isPresent() && !shutdownCompletedMachine(completedMachine.get(), status)) {
                    return;
                }
            } catch (Exception e) {
                reconciliationTracker.recordFailed(target.reservationId());
                log.error("lifecycle event=running_processing_failed reservationId={} errorType={} errorCode={}",
                        target.reservationId(),
                        e.getClass().getSimpleName(),
                        getErrorCode(e));
            }
        }
    }

    /**
     * 이번 주기에 예약의 기기 상태를 조회할 계기를 반환한다. 기기에 새 event가 왔으면 {@code event}, 보정 조회 차례면
     * {@code reconciliation}, 둘 다 아니면 {@code null}이다.
     */
    private String resolveTrigger(Long reservationId,
            String deviceId,
            boolean pollingRequired,
            Set<String> triggeredDeviceIds,
            LocalDateTime now) {
        if (triggeredDeviceIds.contains(deviceId)) {
            reconciliationTracker.markEventTriggered(reservationId);
        }
        if (reconciliationTracker.isEventDue(reservationId, now)) {
            return TRIGGER_EVENT;
        }
        return reconciliationTracker.isDue(reservationId, pollingRequired, now) ? TRIGGER_RECONCILIATION : null;
    }

    /**
     * 장기 실행 기준을 넘긴 RUNNING 예약을 운영 로그로 보고한다. 상태 전이 처리와 같은 조회 결과를 사용하며, 식별만 하고 예약 상태를
     * 바꾸지 않는다.
     */
    private void reportLongRunningReservations(List<RunningTarget> targets) {
        var longRunningTargets = targets.stream().filter(RunningTarget::longRunning).toList();
        if (longRunningTargets.isEmpty()) {
            return;
        }
        try {
            longRunningReservationMonitor.report(longRunningTargets, DateTimeUtil.nowInKorea());
        } catch (Exception e) {
            log.error("lifecycle event=long_running_report_failed errorType={}", e.getClass().getSimpleName());
        }
    }

    /**
     * 완료된 예약의 기기 전원을 차단한다.
     *
     * @return 남은 예약 처리를 계속해도 되면 {@code true}, SmartThings 권한 오류로 이번 주기를 중단해야 하면
     *         {@code false}
     */
    private boolean shutdownCompletedMachine(CompletedMachine completedMachine, SmartThingsDeviceStatusResDto status) {
        final var claim = new MachineShutdownClaimSupport.ShutdownClaim(completedMachine.machineId(),
                completedMachine.shutdownClaimToken());
        try {
            final var shutdownResult = deviceShutdownSupport.shutdownAfterCompletion(completedMachine.machineName(),
                    completedMachine.deviceId(),
                    completedMachine.isWasher(),
                    status,
                    () -> machineShutdownClaimSupport.beginCommand(claim));
            final var claimReleased = releaseClaim(claim, completedMachine);
            log.info("lifecycle event=shutdown_after_completion machineId={} outcome={} claimReleased={}",
                    completedMachine.machineId(),
                    shutdownResult,
                    claimReleased);
            return true;
        } catch (ErrorCodeException e) {
            if (e.getErrorCode() != ErrorCode.SMARTTHINGS_PERMISSION_DENIED) {
                if (SmartThingsErrorMapper.shouldReleaseCommandClaim(e)) {
                    releaseClaim(claim, completedMachine);
                }
                log.error("lifecycle event=shutdown_after_completion machineId={} outcome=failed errorCode={}",
                        completedMachine.machineId(),
                        e.getErrorCode());
                return true;
            }
            log.warn("lifecycle event=shutdown_after_completion machineId={} outcome=permission_denied errorCode={}",
                    completedMachine.machineId(),
                    e.getErrorCode());
            releaseClaim(claim, completedMachine);
            notifyPermissionError(completedMachine, e);
            return false;
        } catch (Exception e) {
            log.error("lifecycle event=shutdown_after_completion machineId={} outcome=unknown errorType={}",
                    completedMachine.machineId(),
                    e.getClass().getSimpleName());
            return true;
        }
    }

    private boolean releaseClaim(MachineShutdownClaimSupport.ShutdownClaim claim, CompletedMachine completedMachine) {
        try {
            machineShutdownClaimSupport.release(claim);
            return true;
        } catch (Exception e) {
            log.error("lifecycle event=shutdown_claim_release_failed machineId={} errorType={}",
                    completedMachine.machineId(),
                    e.getClass().getSimpleName());
            return false;
        }
    }

    private static Object getErrorCode(Exception exception) {
        return exception instanceof ErrorCodeException errorCodeException ? errorCodeException.getErrorCode() : "none";
    }

    private void notifyPermissionError(CompletedMachine completedMachine, ErrorCodeException e) {
        if (discordErrorNotificationService == null) {
            return;
        }
        discordErrorNotificationService.notifyError(e,
                Map.of("Operation",
                        "completed_machine_shutdown_permission_error",
                        "Machine ID",
                        completedMachine.machineId(),
                        "감지된 기기",
                        completedMachine.machineName(),
                        "조치 필요",
                        "SmartThings OAuth 재인증 또는 x:devices:* 스코프 확인"));
    }
}
