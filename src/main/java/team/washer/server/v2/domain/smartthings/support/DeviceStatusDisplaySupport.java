package team.washer.server.v2.domain.smartthings.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.AttributeState;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.ComponentStatus;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.DryerOperatingState;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.SwitchCapability;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.WasherOperatingState;
import team.washer.server.v2.domain.smartthings.entity.SmartThingsDeviceEvent;
import team.washer.server.v2.domain.smartthings.repository.SmartThingsDeviceEventRepository;
import team.washer.server.v2.global.common.error.code.ErrorCode;
import team.washer.server.v2.global.common.error.exception.ErrorCodeException;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsQuotaGuard;
import team.washer.server.v2.global.thirdparty.smartthings.config.SmartThingsDisplayCacheEnvironment;
import team.washer.server.v2.global.thirdparty.smartthings.config.SmartThingsWebhookEnvironment;

/**
 * 기기 현황 화면에 표시할 SmartThings 상태를 조회한다.
 *
 * <p>
 * <b>화면 표시 전용이다.</b> 캐시 유지 시간만큼 지난 값이나 webhook event로 추정한 값을 반환할 수 있으므로 예약
 * 검증·lifecycle·전원 차단·강제 종료·통세척 같은 상태 판정 경로에서는 사용하지 않는다. 그런 경로는
 * {@link DeviceStatusQuerySupport}로 매번 실시간 조회한다.
 * </p>
 *
 * <p>
 * 기기별로 다음 순서로 응답을 정한다.
 * </p>
 * <ol>
 * <li>webhook 수신이 켜져 있고
 * {@link IdleShutdownTargetSelector#findKnownOffDeviceIds}가 전원이 꺼져 있다고 판단한 기기는
 * SmartThings를 호출하지 않고 전원 꺼짐·대기 상태({@code switch=off},
 * {@code machineState=stop}, {@code jobState=none})를 반환한다. 실제로 꺼진 기기를 조회했을 때와
 * 같은 값이다. 마지막 {@code switch} 값이 {@code off}이고 그 뒤에 {@code on} event가 없으면 그 값을
 * 언제 확인했는지와 관계없이 이렇게 처리한다. 켜짐 event가 유실되면 켜진 기기가 꺼짐으로 보일 수 있지만, 직접 조회 기록이
 * {@link IdleShutdownTargetSelector#DIRECT_CHECK_INTERVAL}을 넘긴 기기는 캐시 경로로 보내므로
 * 그 간격 안에서 바로잡힌다.</li>
 * <li>나머지 기기는 기기별 캐시를 쓴다. 진행 중인 조회는 유지 시간과 관계없이 함께 기다리고(single-flight), 완료된 값은
 * 유지 시간 안에서만 재사용한다. 실패한 조회는 캐시에 남기지 않으므로 다음 요청이 바로 다시 조회한다.</li>
 * <li>webhook 수신이 켜져 있으면 캐시 값의 조회 시작 이후에 서버가 저장한 event가 있는 기기는 유지 시간 전이라도 다시
 * 조회한다. 현황 응답에 쓰는 값(machineState, jobState, completionTime, switch)은 모두 구독 중인
 * attribute라서, event가 오지 않는 동안에는 캐시 값이 그대로 유효하다. 그래서 이때 유지 시간은 event 누락에 대비한
 * 상한으로만 쓰고 길게 둔다.</li>
 * <li>webhook 수신이 꺼져 있거나 event를 확인하지 못하면 짧은 유지 시간만 쓴다.</li>
 * </ol>
 *
 * <p>
 * event 비교에는 SmartThings의 {@code eventTime} 대신 서버가 저장한 시각({@code created_at})을
 * 쓴다. 서버 시계끼리 비교하므로 SmartThings와 서버의 시계 차이와 eventTime의 초 단위 절삭에 영향을 받지 않고, 다른
 * 인스턴스가 받은 event도 DB를 거쳐 반영된다.
 * </p>
 *
 * <p>
 * {@link SmartThingsQuotaGuard}가 호출을 중단한 동안에는 새 조회를 만들지 않는다. 유지 시간 안의 캐시 값과 꺼진
 * 기기 추정 값만 반환하고, 나머지 기기는 조회 실패와 같이 결과에서 뺀다.
 * </p>
 *
 * <p>
 * 캐시는 인스턴스 메모리에만 두므로 인스턴스가 여러 대면 인스턴스마다 따로 조회한다. 캐시한 상태 객체는 여러 요청이 함께 쓰므로 호출 측은
 * 읽기만 한다.
 * </p>
 */
@Component
@Slf4j
public class DeviceStatusDisplaySupport {

    /**
     * 전원이 꺼진 기기를 조회했을 때와 같은 상태. 세탁기·건조기 어느 쪽으로 읽어도 같은 값이 나오도록 두 capability를 모두 채운다.
     */
    static final SmartThingsDeviceStatusResDto POWERED_OFF_STATUS = poweredOffStatus();

    /**
     * event 저장 시각 비교 여유. 저장 시각은 DB 정밀도로 잘리고 인스턴스마다 시계가 조금씩 다르므로, 조회 시작 직후에 저장된
     * event가 조회 시작 전 시각으로 보일 수 있다. 조회 범위와 캐시 무효화 판단에 같은 여유를 둬 그런 event를 놓치지 않는다.
     */
    private static final Duration EVENT_LOOKUP_MARGIN = Duration.ofSeconds(1);

    private final DeviceStatusQuerySupport deviceStatusQuerySupport;
    private final IdleShutdownTargetSelector idleShutdownTargetSelector;
    private final SmartThingsDeviceEventRepository deviceEventRepository;
    private final SmartThingsWebhookEnvironment webhookEnvironment;
    private final SmartThingsQuotaGuard quotaGuard;
    private final Duration ttl;
    private final Duration eventInvalidatedTtl;
    private final Clock clock;
    private final ConcurrentHashMap<String, CachedStatus> cache = new ConcurrentHashMap<>();

    @Autowired
    public DeviceStatusDisplaySupport(final DeviceStatusQuerySupport deviceStatusQuerySupport,
            final IdleShutdownTargetSelector idleShutdownTargetSelector,
            final SmartThingsDeviceEventRepository deviceEventRepository,
            final SmartThingsWebhookEnvironment webhookEnvironment,
            final SmartThingsQuotaGuard quotaGuard,
            final SmartThingsDisplayCacheEnvironment displayCacheEnvironment) {
        this(deviceStatusQuerySupport, idleShutdownTargetSelector, deviceEventRepository, webhookEnvironment,
                quotaGuard, displayCacheEnvironment, Clock.systemUTC());
    }

    DeviceStatusDisplaySupport(final DeviceStatusQuerySupport deviceStatusQuerySupport,
            final IdleShutdownTargetSelector idleShutdownTargetSelector,
            final SmartThingsDeviceEventRepository deviceEventRepository,
            final SmartThingsWebhookEnvironment webhookEnvironment,
            final SmartThingsQuotaGuard quotaGuard,
            final SmartThingsDisplayCacheEnvironment displayCacheEnvironment,
            final Clock clock) {
        this.deviceStatusQuerySupport = deviceStatusQuerySupport;
        this.idleShutdownTargetSelector = idleShutdownTargetSelector;
        this.deviceEventRepository = deviceEventRepository;
        this.webhookEnvironment = webhookEnvironment;
        this.quotaGuard = quotaGuard;
        this.ttl = Duration.ofSeconds(displayCacheEnvironment.ttlSeconds());
        this.eventInvalidatedTtl = Duration.ofSeconds(displayCacheEnvironment.eventInvalidatedTtlSeconds());
        this.clock = clock;
    }

    /**
     * 여러 기기의 화면 표시용 상태를 조회한다. 기존
     * {@link DeviceStatusQuerySupport#queryAllDevicesStatus}와 같이 조회에 실패한 기기는 결과에서
     * 뺀다.
     *
     * <p>
     * 캐시 유지 시간만큼 지난 값이나 추정한 꺼짐 상태를 반환할 수 있으므로 상태 판정 경로에서는 사용하지 않는다.
     * </p>
     *
     * @param deviceIds
     *            조회할 기기 ID
     * @return 기기 ID별 상태. 조회에 실패했거나 호출 중단 중이라 값이 없는 기기는 포함하지 않는다
     */
    public Map<String, SmartThingsDeviceStatusResDto> queryAllDevicesStatusForDisplay(final List<String> deviceIds) {
        if (deviceIds == null || deviceIds.isEmpty()) {
            return Map.of();
        }
        final var targetIds = deviceIds.stream().filter(Objects::nonNull).distinct().toList();
        final var now = clock.instant();

        final var knownOffIds = idleShutdownTargetSelector.findKnownOffDeviceIds(targetIds);
        final var queryIds = targetIds.stream().filter(deviceId -> !knownOffIds.contains(deviceId)).toList();
        final var freshness = resolveFreshness(queryIds, now);
        final var paused = quotaGuard.isPaused();

        final var pending = new LinkedHashMap<String, CompletableFuture<SmartThingsDeviceStatusResDto>>();
        var loaded = 0;
        var pausedSkipped = 0;
        for (final var deviceId : queryIds) {
            final var lookup = lookup(deviceId, now, freshness, paused);
            if (lookup == null) {
                pausedSkipped++;
                continue;
            }
            if (lookup.loaded()) {
                loaded++;
            }
            pending.put(deviceId, lookup.future());
        }

        final var results = new HashMap<String, SmartThingsDeviceStatusResDto>();
        knownOffIds.forEach(deviceId -> results.put(deviceId, POWERED_OFF_STATUS));
        var failed = 0;
        for (final var entry : pending.entrySet()) {
            final var status = join(entry.getKey(), entry.getValue());
            if (status == null) {
                failed++;
                continue;
            }
            results.put(entry.getKey(), status);
        }

        log.info(
                "display device status resolved requested={} assumedOff={} reused={} loaded={} pausedSkipped={} failed={} eventAware={}",
                targetIds.size(),
                knownOffIds.size(),
                pending.size() - loaded,
                loaded,
                pausedSkipped,
                failed,
                freshness.eventAware());
        return results;
    }

    /**
     * 이번 요청에서 쓸 캐시 유지 시간과 기기별 최근 event 저장 시각을 정한다. 재사용될 수 있는 캐시 값이 없으면 event를 조회하지
     * 않는다.
     */
    private Freshness resolveFreshness(final List<String> queryIds, final Instant now) {
        if (!webhookEnvironment.enabled() || queryIds.isEmpty()) {
            return Freshness.timeOnly(ttl);
        }
        final var oldestLoadedAt = queryIds.stream().map(cache::get).filter(Objects::nonNull).filter(
                cached -> !cached.future().isDone() || now.isBefore(cached.loadedAt().plus(eventInvalidatedTtl)))
                .map(CachedStatus::loadedAt).min(Instant::compareTo);
        if (oldestLoadedAt.isEmpty()) {
            return new Freshness(eventInvalidatedTtl, Map.of(), true);
        }
        try {
            final var since = toLocalDateTime(oldestLoadedAt.get().minus(EVENT_LOOKUP_MARGIN));
            final var lastReceivedAt = new HashMap<String, Instant>();
            for (final SmartThingsDeviceEvent event : deviceEventRepository
                    .findByCreatedAtGreaterThanAndDeviceIdIn(since, queryIds)) {
                if (event.getCreatedAt() == null) {
                    continue;
                }
                lastReceivedAt.merge(event.getDeviceId(), toInstant(event.getCreatedAt()), this::later);
            }
            return new Freshness(eventInvalidatedTtl, lastReceivedAt, true);
        } catch (Exception e) {
            log.warn("display status event lookup failed, falling back to short ttl errorType={}",
                    e.getClass().getSimpleName());
            return Freshness.timeOnly(ttl);
        }
    }

    /**
     * 재사용할 수 있는 캐시 값을 고르거나 새 조회를 만든다. 맵 갱신은 {@code compute}로 원자적으로 하고, 외부 호출은 맵 잠금을
     * 오래 잡지 않도록 {@code compute} 밖에서 시작한다.
     *
     * @return 기다릴 조회와 이번에 새로 만들었는지 여부. 호출 중단 중이라 재사용할 값도 새 조회도 없으면 null
     */
    private Lookup lookup(final String deviceId, final Instant now, final Freshness freshness, final boolean paused) {
        final var lastEventReceivedAt = freshness.lastEventReceivedAt().get(deviceId);
        final var selected = new AtomicReference<CachedStatus>();
        final var created = new AtomicBoolean(false);
        cache.compute(deviceId, (id, cached) -> {
            if (cached != null && cached.reusableAt(now, freshness.ttl(), lastEventReceivedAt)) {
                selected.set(cached);
                return cached;
            }
            if (paused) {
                // 호출 중단 중에는 새 조회를 만들지 않는다. 기존 값은 중단이 끝난 뒤 판단하도록 그대로 둔다
                return cached;
            }
            final var fresh = new CachedStatus(new CompletableFuture<>(), now);
            selected.set(fresh);
            created.set(true);
            return fresh;
        });

        final var entry = selected.get();
        if (entry == null) {
            return null;
        }
        if (created.get()) {
            load(deviceId, entry);
        }
        return new Lookup(entry.future(), created.get());
    }

    private void load(final String deviceId, final CachedStatus entry) {
        try {
            CompletableFuture.supplyAsync(() -> deviceStatusQuerySupport.queryDeviceStatus(deviceId))
                    .whenComplete((status, error) -> complete(deviceId, entry, status, error));
        } catch (RuntimeException e) {
            complete(deviceId, entry, null, e);
        }
    }

    private void complete(final String deviceId,
            final CachedStatus entry,
            final SmartThingsDeviceStatusResDto status,
            final Throwable error) {
        if (error != null) {
            // 실패한 결과는 재사용하지 않는다. 429·timeout을 유지 시간 동안 고정하지 않도록 기다리는 쪽에 알리기 전에 먼저 뺀다
            cache.remove(deviceId, entry);
            entry.future().completeExceptionally(unwrap(error));
            return;
        }
        entry.future().complete(status);
    }

    private SmartThingsDeviceStatusResDto join(final String deviceId,
            final CompletableFuture<SmartThingsDeviceStatusResDto> future) {
        try {
            return future.join();
        } catch (CompletionException | CancellationException e) {
            final var cause = unwrap(e);
            final var errorCode = cause instanceof ErrorCodeException errorCodeException
                    ? errorCodeException.getErrorCode()
                    : ErrorCode.SMARTTHINGS_STATUS_UNAVAILABLE;
            log.warn("smartthings display status query skipped deviceId={} errorCode={}", deviceId, errorCode);
            return null;
        }
    }

    private Throwable unwrap(final Throwable error) {
        if (error instanceof CompletionException && error.getCause() != null) {
            return error.getCause();
        }
        return error;
    }

    private Instant later(final Instant left, final Instant right) {
        return left.isAfter(right) ? left : right;
    }

    /** 저장 시각은 JPA auditing이 서버 기본 시간대의 현재 시각으로 채우므로 호출 시점의 기본 시간대로 바꾼다. */
    private LocalDateTime toLocalDateTime(final Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneId.systemDefault());
    }

    private Instant toInstant(final LocalDateTime dateTime) {
        return dateTime.atZone(ZoneId.systemDefault()).toInstant();
    }

    private static SmartThingsDeviceStatusResDto poweredOffStatus() {
        final var stopped = new AttributeState("stop", null, null);
        final var idle = new AttributeState("none", null, null);
        final var component = new ComponentStatus(new WasherOperatingState(stopped, idle, null),
                new DryerOperatingState(stopped, idle, null),
                new SwitchCapability(new AttributeState("off", null, null)),
                null);
        return new SmartThingsDeviceStatusResDto(Map.of("main", component));
    }

    /**
     * 이번 요청의 캐시 판단 기준
     *
     * @param ttl
     *            완료된 값을 재사용할 최대 시간
     * @param lastEventReceivedAt
     *            기기별로 서버가 마지막으로 저장한 event 시각
     * @param eventAware
     *            event로 캐시를 무효화하는지 여부
     */
    private record Freshness(Duration ttl, Map<String, Instant> lastEventReceivedAt, boolean eventAware) {

        private static Freshness timeOnly(final Duration ttl) {
            return new Freshness(ttl, Map.of(), false);
        }
    }

    private record Lookup(CompletableFuture<SmartThingsDeviceStatusResDto> future, boolean loaded) {
    }

    /**
     * 기기별 캐시 값
     *
     * @param future
     *            조회 결과. 진행 중이면 함께 기다린다
     * @param loadedAt
     *            외부 호출을 시작한 시각. 응답이 늦을수록 재사용 시간이 줄어 최신성 쪽으로 안전하다
     */
    private record CachedStatus(CompletableFuture<SmartThingsDeviceStatusResDto> future, Instant loadedAt) {

        private boolean reusableAt(final Instant now, final Duration ttl, final Instant lastEventReceivedAt) {
            if (lastEventReceivedAt != null && !lastEventReceivedAt.isBefore(loadedAt.minus(EVENT_LOOKUP_MARGIN))) {
                // 조회를 시작한 뒤에 저장됐을 수 있는 event가 있으면 상태가 바뀌었을 수 있다
                return false;
            }
            if (!future.isDone()) {
                return true;
            }
            return !future.isCompletedExceptionally() && now.isBefore(loadedAt.plus(ttl));
        }
    }
}
