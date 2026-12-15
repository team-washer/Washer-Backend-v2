package team.washer.server.v2.domain.reservation.service.impl;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import team.washer.server.v2.domain.machine.entity.Machine;
import team.washer.server.v2.domain.machine.repository.MachineRepository;
import team.washer.server.v2.domain.notification.support.ReservationNotificationSupport;
import team.washer.server.v2.domain.reservation.entity.Reservation;
import team.washer.server.v2.domain.reservation.enums.ReservationStatus;
import team.washer.server.v2.domain.reservation.repository.ReservationRepository;
import team.washer.server.v2.domain.reservation.support.ReservationCompletionDecisionSupport;
import team.washer.server.v2.domain.reservation.support.ReservationStartDecisionSupport;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto;
import team.washer.server.v2.domain.smartthings.enums.MachineOperatingState;
import team.washer.server.v2.domain.smartthings.support.MachineShutdownClaimSupport;
import team.washer.server.v2.domain.smartthings.support.MachineStateDetectionSupport;
import team.washer.server.v2.domain.user.repository.UserRepository;
import team.washer.server.v2.global.common.constants.ReservationConstants;
import team.washer.server.v2.global.util.DateTimeUtil;

/**
 * 예약 라이프사이클 처리의 트랜잭션 경계를 담당하는 컴포넌트.
 *
 * <p>
 * SmartThings 외부 API 호출은 호출 측({@code ProcessReservationLifecycleServiceImpl})이
 * 트랜잭션 밖에서 수행하고, 이 컴포넌트는 조회된 상태를 바탕으로 개별 예약의 DB 갱신만 짧은 독립 트랜잭션
 * ({@link Propagation#REQUIRES_NEW})으로 처리한다. 외부 API 호출이 DB 커넥션을 점유하지 않도록 하여 커넥션
 * 풀 고갈을 방지한다.
 *
 * <p>
 * 완료 여부 판정 자체는 {@link ReservationCompletionDecisionSupport}가 전담하고, 이 컴포넌트는 그
 * 결과로 상태 전이를 확정한다. 완료 후 기기 전원 차단은 외부 API 호출이므로 호출 측이 트랜잭션 밖에서 수행한다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ReservationLifecycleProcessor {

    private final ReservationRepository reservationRepository;
    private final MachineRepository machineRepository;
    private final MachineStateDetectionSupport machineStateDetectionSupport;
    private final ReservationCompletionDecisionSupport completionDecisionSupport;
    private final ReservationStartDecisionSupport reservationStartDecisionSupport;
    private final ReservationNotificationSupport reservationNotificationSupport;
    private final MachineShutdownClaimSupport machineShutdownClaimSupport;
    private final UserRepository userRepository;

    /**
     * 외부 API 호출 대상이 되는 예약의 식별자와 기기 ID 쌍.
     */
    public record LifecycleTarget(Long reservationId, String deviceId) {
    }

    /**
     * 예약이 완료되어 전원 차단 대상이 된 기기의 식별 정보. 트랜잭션 밖에서 SmartThings 명령에 사용한다.
     */
    public record CompletedMachine(Long machineId, String machineName, String deviceId, boolean isWasher,
            String shutdownClaimToken) {
    }

    /**
     * 외부 API 호출 대상이 되는 RUNNING 예약의 스냅샷. 장기 실행 판정({@link Reservation#isLongRunning})
     * 결과와 운영 로그에 필요한 값을 함께 담아, 같은 주기에 RUNNING 예약을 다시 조회하지 않도록 한다.
     * {@code interruptionPending}은 중단 의심 횟수가 쌓여 연속 감지를 이어가야 하는지, {@code paused}는
     * 일시정지 시간 초과를 확인해야 하는지 여부다.
     */
    public record RunningTarget(Long reservationId, String deviceId, String machineName, LocalDateTime startTime,
            LocalDateTime expectedCompletionTime, boolean longRunning, boolean interruptionPending, boolean paused) {
    }

    /**
     * 만료되지 않은 RESERVED 예약의 처리 대상(예약 ID, 기기 ID)을 반환한다. 짧은 읽기 전용 트랜잭션으로 수행되며, 반환 후에는
     * 영속성 컨텍스트와 분리된 값만 남는다.
     */
    @Transactional(readOnly = true)
    public List<LifecycleTarget> findReservedTargets() {
        return reservationRepository.findByStatusWithMachineAndUser(ReservationStatus.RESERVED).stream()
                .filter(reservation -> !reservation.isExpired())
                .map(reservation -> new LifecycleTarget(reservation.getId(), reservation.getMachine().getDeviceId()))
                .toList();
    }

    /**
     * RUNNING 예약의 처리 대상을 장기 실행 판정과 함께 반환한다. 상태 전이 처리와 장기 실행 보고가 이 한 번의 조회 결과를 공유한다.
     */
    @Transactional(readOnly = true)
    public List<RunningTarget> findRunningTargets() {
        var now = DateTimeUtil.nowInKorea();
        return reservationRepository.findByStatusWithMachineAndUser(ReservationStatus.RUNNING).stream()
                .map(reservation -> new RunningTarget(reservation.getId(),
                        reservation.getMachine().getDeviceId(),
                        reservation.getMachine().getName(),
                        reservation.getStartTime(),
                        reservation.getExpectedCompletionTime(),
                        reservation.isLongRunning(now),
                        reservation.getInterruptionCount() > 0,
                        reservation.getPausedAt() != null))
                .toList();
    }

    /**
     * RESERVED 예약을 기기 상태에 따라 RUNNING으로 전환한다. 외부 API 호출 이후의 DB 갱신만 독립 트랜잭션으로 처리한다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void processReservedToRunning(Long reservationId, SmartThingsDeviceStatusResDto status) {
        var reservation = reservationRepository.findByIdForUpdate(reservationId).orElse(null);
        if (reservation == null || !reservation.isReserved() || reservation.isExpired()) {
            return;
        }
        var machine = reservation.getMachine();
        if (!reservationStartDecisionSupport.isStarted(status, machine.isWasher())) {
            return;
        }

        var reportedCompletionTime = DateTimeUtil
                .parseAndConvertToKoreaTime(status.getCompletionTime(machine.isWasher()));
        reservation.start(reportedCompletionTime);
        machine.markAsInUse();
        reservationRepository.save(reservation);
        machineRepository.save(machine);

        var expectedCompletionTime = reservation.getExpectedCompletionTime();
        if (reportedCompletionTime != null && expectedCompletionTime == null) {
            log.warn(
                    "expected completion time rejected on start reservationId={} startTime={} reported={} maxCycleMinutes={}",
                    reservation.getId(),
                    reservation.getStartTime(),
                    reportedCompletionTime,
                    ReservationConstants.MAX_REASONABLE_CYCLE_MINUTES);
        }

        reservationNotificationSupport
                .sendStarted(reservation.getId(), reservation.getUser(), machine, expectedCompletionTime);

        log.info("Reservation {} started (RESERVED → RUNNING)", reservation.getId());
    }

    /**
     * RUNNING 예약을 기기 상태에 따라 완료·중단·일시정지·진행으로 처리한다. 외부 API 호출 이후의 DB 갱신만 독립 트랜잭션으로
     * 처리한다.
     *
     * <p>
     * 판정 순서는 완료 → 완료 보류 → 비정상 중단(전원 차단 포함) → 일시정지 → 진행이다. 완료 신호 없이 전원이 꺼진 정지는 완료로
     * 확정하지 않고, 완료 판정이 남긴 분류를 관측 로그로 기록한 뒤 중단 판정으로 넘긴다.
     *
     * @return 예약이 완료된 경우 전원 차단 대상 기기 정보, 그 외에는 빈 값
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<CompletedMachine> processRunningToCompleted(Long reservationId,
            SmartThingsDeviceStatusResDto status) {
        final var userId = reservationRepository.findUserIdById(reservationId).orElse(null);
        final var machineId = reservationRepository.findMachineIdById(reservationId).orElse(null);
        if (userId == null || machineId == null) {
            return Optional.empty();
        }
        userRepository.findRoomUserIdsByUserIdForUpdate(userId);
        if (userRepository.findByIdForUpdate(userId).isEmpty()) {
            return Optional.empty();
        }
        final var machine = machineRepository.findByIdForUpdate(machineId).orElse(null);
        if (machine == null) {
            return Optional.empty();
        }
        var reservation = reservationRepository.findByIdForUpdateWithoutRelations(reservationId).orElse(null);
        if (reservation == null || !reservation.isRunning()) {
            return Optional.empty();
        }
        var isWasher = machine.isWasher();
        var interruptionCountBefore = reservation.getInterruptionCount();

        var decision = completionDecisionSupport.decide(reservation, status, isWasher);
        if (decision.isCompleted()) {
            final var claim = machineShutdownClaimSupport.claimLockedMachine(machine);
            if (claim.isEmpty()) {
                log.info("completion shutdown claim unavailable reservationId={} machineId={}",
                        reservationId,
                        machineId);
                logLifecycleEvent("completion_claim_unavailable",
                        reservation,
                        machine,
                        status,
                        isWasher,
                        decision.reason(),
                        interruptionCountBefore,
                        interruptionCountBefore);
                return Optional.empty();
            }
            completeReservation(reservation,
                    machine,
                    status,
                    isWasher,
                    decision.completionTime(),
                    decision.reason(),
                    interruptionCountBefore);
            return Optional.of(new CompletedMachine(machineId,
                    machine.getName(),
                    machine.getDeviceId(),
                    isWasher,
                    claim.get().token()));
        }
        if (decision.isDeferred()) {
            logCompletionDeferred(reservation,
                    machine,
                    status,
                    isWasher,
                    decision.reason(),
                    decision.completionTime(),
                    interruptionCountBefore);
            return Optional.empty();
        }

        if (status != null && status.getOperatingState(isWasher) == MachineOperatingState.UNKNOWN) {
            logLifecycleEvent("operating_state_unknown",
                    reservation,
                    machine,
                    status,
                    isWasher,
                    "unknown_operating_state",
                    interruptionCountBefore,
                    interruptionCountBefore);
        }
        if (decision.isCandidateRejected()) {
            logLifecycleEvent("completion_candidate_rejected",
                    reservation,
                    machine,
                    status,
                    isWasher,
                    decision.reason(),
                    interruptionCountBefore,
                    interruptionCountBefore);
        }
        if (machineStateDetectionSupport.isInterrupted(status, isWasher)) {
            processInterruption(reservation, machine, status, isWasher, interruptionCountBefore);
            return Optional.empty();
        }
        if (machineStateDetectionSupport.isPaused(status, isWasher)) {
            processPaused(reservation, machine, status, isWasher, interruptionCountBefore);
            return Optional.empty();
        }
        processRunning(reservation, machine, status, isWasher, interruptionCountBefore);
        return Optional.empty();
    }

    private void processInterruption(Reservation reservation,
            Machine machine,
            SmartThingsDeviceStatusResDto status,
            boolean isWasher,
            int interruptionCountBefore) {
        // 사이클 단계 전환 중 순간적으로 보고되는 정지를 진짜 중단으로 오판하지 않도록, 연속으로 중단이
        // 감지될 때만 취소를 확정한다.
        reservation.incrementInterruptionCount();
        if (reservation.getInterruptionCount() < ReservationConstants.INTERRUPTION_CONFIRM_THRESHOLD) {
            reservationRepository.save(reservation);
            log.warn("Reservation {} interruption suspected count={} threshold={} deferring cancellation",
                    reservation.getId(),
                    reservation.getInterruptionCount(),
                    ReservationConstants.INTERRUPTION_CONFIRM_THRESHOLD);
            logLifecycleEvent("interruption_candidate",
                    reservation,
                    machine,
                    status,
                    isWasher,
                    "interruption_candidate",
                    interruptionCountBefore,
                    reservation.getInterruptionCount());
            return;
        }

        reservation.cancel();
        reservation.clearInterruptionCount();
        machine.releaseIfHeld();
        reservationRepository.save(reservation);
        machineRepository.save(machine);

        reservationNotificationSupport.sendInterruption(reservation.getId(), reservation.getUser(), machine);

        logLifecycleEvent("reservation_cancelled",
                reservation,
                machine,
                status,
                isWasher,
                "confirmed_interruption",
                interruptionCountBefore,
                reservation.getInterruptionCount());

        log.warn(
                "Reservation {} cancelled due to confirmed machine interruption, no penalty applied (RUNNING → CANCELLED)",
                reservation.getId());
    }

    private void processPaused(Reservation reservation,
            Machine machine,
            SmartThingsDeviceStatusResDto status,
            boolean isWasher,
            int interruptionCountBefore) {
        if (reservation.getInterruptionCount() > 0) {
            reservation.clearInterruptionCount();
            reservationRepository.save(reservation);
            logLifecycleEvent("interruption_count_reset",
                    reservation,
                    machine,
                    status,
                    isWasher,
                    "paused_state_observed",
                    interruptionCountBefore,
                    0);
        }
        if (reservation.getPausedAt() == null) {
            reservation.markAsPaused();
            reservationRepository.save(reservation);
            logLifecycleEvent("pause_started",
                    reservation,
                    machine,
                    status,
                    isWasher,
                    "paused_state_observed",
                    interruptionCountBefore,
                    reservation.getInterruptionCount());
            log.info("Reservation {} pause started, tracking pause time", reservation.getId());
            return;
        }
        if (Duration.between(reservation.getPausedAt(), DateTimeUtil.nowInKorea())
                .toMinutes() < ReservationConstants.PAUSE_TIMEOUT_MINUTES) {
            return;
        }

        reservation.cancel();
        reservation.clearPausedAt();
        machine.releaseIfHeld();
        reservationRepository.save(reservation);
        machineRepository.save(machine);

        reservationNotificationSupport.sendPauseTimeout(reservation.getId(), reservation.getUser(), machine);

        logLifecycleEvent("reservation_cancelled",
                reservation,
                machine,
                status,
                isWasher,
                "pause_timeout",
                interruptionCountBefore,
                reservation.getInterruptionCount());

        log.warn("Reservation {} cancelled due to prolonged pause ({}min+), no penalty applied (RUNNING → CANCELLED)",
                reservation.getId(),
                ReservationConstants.PAUSE_TIMEOUT_MINUTES);
    }

    /**
     * 기기가 정상 진행 중일 때 디바운스 카운터와 일시정지 추적을 정리하고, 기기가 보고한 완료 예정 시각을 반영한다. 저장된 완료 예정 시각은
     * 완료 후 세탁기 배수 유예의 기준이 되며, 상한을 벗어난 이상치는 엔티티가 거부한다.
     */
    private void processRunning(Reservation reservation,
            Machine machine,
            SmartThingsDeviceStatusResDto status,
            boolean isWasher,
            int interruptionCountBefore) {
        var changed = false;
        if (reservation.getInterruptionCount() > 0) {
            reservation.clearInterruptionCount();
            changed = true;
            logLifecycleEvent("interruption_count_reset",
                    reservation,
                    machine,
                    status,
                    isWasher,
                    status != null && status.getOperatingState(isWasher) == MachineOperatingState.UNKNOWN
                            ? "unknown_state_observed"
                            : "running_state_observed",
                    interruptionCountBefore,
                    0);
        }
        if (reservation.getPausedAt() != null) {
            reservation.clearPausedAt();
            changed = true;
            log.info("Reservation {} resumed from pause, clearing pause tracking", reservation.getId());
        }

        var reportedCompletionTime = DateTimeUtil.parseAndConvertToKoreaTime(getCompletionTime(status, isWasher));
        var current = reservation.getExpectedCompletionTime();
        if (reportedCompletionTime != null
                && (current == null || Math.abs(Duration.between(current, reportedCompletionTime).toSeconds()) >= 60)) {
            if (reservation.updateExpectedCompletionTime(reportedCompletionTime)) {
                changed = true;
            } else {
                log.warn(
                        "expected completion time rejected reservationId={} startTime={} reported={} current={} "
                                + "maxCycleMinutes={}",
                        reservation.getId(),
                        reservation.getStartTime(),
                        reportedCompletionTime,
                        current,
                        ReservationConstants.MAX_REASONABLE_CYCLE_MINUTES);
            }
        }

        if (changed) {
            reservationRepository.save(reservation);
        }
    }

    /**
     * 예약을 완료 처리한다. 중단·일시정지 경로와 마찬가지로 디바운스 카운터와 일시정지 추적을 함께 정리하여, 완료된 예약에 진행 중에만 의미가
     * 있는 값이 남지 않도록 한다.
     */
    private void completeReservation(Reservation reservation,
            Machine machine,
            SmartThingsDeviceStatusResDto status,
            boolean isWasher,
            LocalDateTime completionTime,
            String reason,
            int interruptionCountBefore) {
        reservation.complete();
        reservation.clearInterruptionCount();
        reservation.clearPausedAt();
        machine.releaseIfHeld();
        reservationRepository.save(reservation);
        machineRepository.save(machine);

        reservationNotificationSupport.sendCompletion(reservation.getId(), reservation.getUser(), machine);

        log.info(
                "Reservation completed reason={} reservationId={} userId={} machineId={} machineName={} completionTime={} expectedCompletionTime={}",
                reason,
                reservation.getId(),
                reservation.getUser().getId(),
                machine.getId(),
                machine.getName(),
                completionTime,
                reservation.getExpectedCompletionTime());
        logLifecycleEvent("reservation_completed",
                reservation,
                machine,
                status,
                isWasher,
                reason,
                interruptionCountBefore,
                reservation.getInterruptionCount());
    }

    private void logCompletionDeferred(Reservation reservation,
            Machine machine,
            SmartThingsDeviceStatusResDto status,
            boolean isWasher,
            String reason,
            LocalDateTime completionTime,
            int interruptionCountBefore) {
        log.info(
                "completion deferred reason={} reservationId={} startTime={} expectedCompletionTime={} completionTime={}",
                reason,
                reservation.getId(),
                reservation.getStartTime(),
                reservation.getExpectedCompletionTime(),
                completionTime);
        logLifecycleEvent("completion_deferred",
                reservation,
                machine,
                status,
                isWasher,
                reason,
                interruptionCountBefore,
                interruptionCountBefore);
    }

    private void logLifecycleEvent(String event,
            Reservation reservation,
            Machine machine,
            SmartThingsDeviceStatusResDto status,
            boolean isWasher,
            String decisionReason,
            int interruptionCountBefore,
            int interruptionCountAfter) {
        log.info("lifecycle event={} reservationId={} machineId={} machineType={} reservationStatus={} switchState={} "
                + "machineState={} machineStateTimestamp={} jobState={} jobStateTimestamp={} reportedCompletionTime={} "
                + "reservationStartedAt={} expectedCompletionTime={} interruptionCountBefore={} "
                + "interruptionCountAfter={} shutdownClaimed={} shutdownCommandStartedAt={} decisionReason={}",
                event,
                reservation.getId(),
                machine.getId(),
                machine.getType(),
                reservation.getStatus(),
                status == null ? null : status.getSwitchStatus(),
                status == null ? null : status.getOperatingState(isWasher),
                status == null ? null : status.getOperatingStateTimestamp(isWasher),
                status == null ? null : status.getJobState(isWasher),
                status == null ? null : status.getJobStateTimestamp(isWasher),
                status == null ? null : getCompletionTime(status, isWasher),
                reservation.getStartTime(),
                reservation.getExpectedCompletionTime(),
                interruptionCountBefore,
                interruptionCountAfter,
                machine.hasActiveShutdownClaim(),
                machine.getShutdownCommandStartedAt(),
                decisionReason);
    }

    private String getCompletionTime(SmartThingsDeviceStatusResDto status, boolean isWasher) {
        if (status == null) {
            return null;
        }
        return isWasher ? status.getWasherCompletionTime() : status.getDryerCompletionTime();
    }
}
