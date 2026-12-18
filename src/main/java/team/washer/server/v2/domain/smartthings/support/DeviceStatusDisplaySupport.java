package team.washer.server.v2.domain.smartthings.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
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
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsCallContext;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsCallSource;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsQuotaGuard;
import team.washer.server.v2.global.thirdparty.smartthings.config.SmartThingsDisplayCacheEnvironment;
import team.washer.server.v2.global.thirdparty.smartthings.config.SmartThingsWebhookEnvironment;
import team.washer.server.v2.global.util.DateTimeUtil;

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
 * <li>나머지 기기는 기기별 캐시를 쓴다. 진행 중인 조회는 유지 시간·event와 관계없이 함께 기다리고(single-flight),
 * 완료된 값은 유지 시간 안에서만 재사용한다. 실패한 조회는 캐시에 남기지 않으므로 다음 요청이 바로 다시 조회한다.</li>
 * <li>webhook 수신이 켜져 있으면 캐시 값의 조회 시작 이후에 서버가 저장한 event를
 * {@link DeviceStatusEventMerger}로 캐시 값에 병합해 응답하고 SmartThings를 다시 조회하지 않는다. 현황
 * 응답에 쓰는 값(machineState, jobState, completionTime, switch)은 모두 구독 중인
 * attribute라서 event만으로 최신 값을 알 수 있다. 그래서 이때 유지 시간은 event 누락에 대비한 상한으로만 쓰고 길게
 * 둔다. 병합 결과가 attribute별 최신 event 값과 다르거나 병합 중 오류가 나면 병합 값을 믿을 수 없으므로 다시 조회한다.
 * 진행 중인 조회를 함께 기다린 요청도 조회가 끝나면 그 사이에 저장된 event를 병합한다.</li>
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

    private static final String MAIN_COMPONENT = "main";
    private static final String COMPLETION_TIME_SUFFIX = ".completionTime";

    private final DeviceStatusQuerySupport deviceStatusQuerySupport;
    private final IdleShutdownTargetSelector idleShutdownTargetSelector;
    private final SmartThingsDeviceEventRepository deviceEventRepository;
    private final DeviceStatusEventMerger eventMerger;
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
            final DeviceStatusEventMerger eventMerger,
            final SmartThingsWebhookEnvironment webhookEnvironment,
            final SmartThingsQuotaGuard quotaGuard,
            final SmartThingsDisplayCacheEnvironment displayCacheEnvironment) {
        this(deviceStatusQuerySupport, idleShutdownTargetSelector, deviceEventRepository, eventMerger,
                webhookEnvironment, quotaGuard, displayCacheEnvironment, Clock.systemUTC());
    }

    DeviceStatusDisplaySupport(final DeviceStatusQuerySupport deviceStatusQuerySupport,
            final IdleShutdownTargetSelector idleShutdownTargetSelector,
            final SmartThingsDeviceEventRepository deviceEventRepository,
            final DeviceStatusEventMerger eventMerger,
            final SmartThingsWebhookEnvironment webhookEnvironment,
            final SmartThingsQuotaGuard quotaGuard,
            final SmartThingsDisplayCacheEnvironment displayCacheEnvironment,
            final Clock clock) {
        this.deviceStatusQuerySupport = deviceStatusQuerySupport;
        this.idleShutdownTargetSelector = idleShutdownTargetSelector;
        this.deviceEventRepository = deviceEventRepository;
        this.eventMerger = eventMerger;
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
        var merged = 0;
        var mergeFallback = 0;
        var pausedSkipped = 0;
        for (final var deviceId : queryIds) {
            final var lookup = lookup(deviceId, now, freshness, paused);
            if (lookup == null) {
                pausedSkipped++;
                continue;
            }
            switch (lookup.source()) {
                case LOADED -> loaded++;
                case MERGED -> merged++;
                case RELOADED_AFTER_MERGE_FAILURE -> {
                    loaded++;
                    mergeFallback++;
                }
                case REUSED -> {
                }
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
                "display device status resolved requested={} assumedOff={} reused={} eventMerged={} loaded={} mergeFallback={} pausedSkipped={} failed={} eventAware={}",
                targetIds.size(),
                knownOffIds.size(),
                pending.size() - loaded - merged,
                merged,
                loaded,
                mergeFallback,
                pausedSkipped,
                failed,
                freshness.eventAware());
        return results;
    }

    /**
     * 이번 요청에서 쓸 캐시 유지 시간과 기기별로 병합할 수 있는 event를 정한다. 재사용될 수 있는 캐시 값이 없으면 event를 조회하지
     * 않는다. 현황 응답에 쓰지 않는 attribute와 main 이외 component의 event는 응답을 바꾸지 않으므로 뺀다.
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
            final var eventsByDevice = new HashMap<String, List<SmartThingsDeviceEvent>>();
            for (final SmartThingsDeviceEvent event : deviceEventRepository
                    .findByCreatedAtGreaterThanAndDeviceIdIn(since, queryIds)) {
                if (event.getCreatedAt() == null || !isDisplayedAttribute(event)) {
                    continue;
                }
                eventsByDevice.computeIfAbsent(event.getDeviceId(), deviceId -> new ArrayList<>()).add(event);
            }
            return new Freshness(eventInvalidatedTtl, eventsByDevice, true);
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
     * <p>
     * 진행 중인 조회는 event보다 먼저 확인해 그대로 함께 기다린다. event 직후 요청이 몰려도 외부 호출이 한 번만 나가게 하고, 그
     * 사이에 저장된 event는 조회가 끝난 뒤 병합한다. 완료된 값은 조회 시작 이후 event를 병합해 응답하고, 병합 값을 믿을 수 없을
     * 때만 다시 조회한다.
     * </p>
     *
     * @return 기다릴 조회와 응답 출처. 호출 중단 중이라 재사용할 값도 새 조회도 없으면 null
     */
    private Lookup lookup(final String deviceId, final Instant now, final Freshness freshness, final boolean paused) {
        final var deviceEvents = freshness.events().getOrDefault(deviceId, List.of());
        final var selected = new AtomicReference<Lookup>();
        final var created = new AtomicReference<CachedStatus>();
        cache.compute(deviceId, (id, cached) -> {
            if (cached != null && !cached.future().isDone()) {
                selected.set(new Lookup(mergeOnCompletion(deviceId, cached, deviceEvents), Source.REUSED));
                return cached;
            }
            var mergeFailed = false;
            if (cached != null && cached.reusableAt(now, freshness.ttl())) {
                final var events = cached.eventsSinceLoad(deviceEvents);
                if (events.isEmpty()) {
                    selected.set(new Lookup(cached.future(), Source.REUSED));
                    return cached;
                }
                final var merged = merge(deviceId, cached.future().join(), events);
                if (merged != null) {
                    selected.set(new Lookup(CompletableFuture.completedFuture(merged), Source.MERGED));
                    return cached;
                }
                mergeFailed = true;
            }
            if (paused) {
                // 호출 중단 중에는 새 조회를 만들지 않는다. 기존 값은 중단이 끝난 뒤 판단하도록 그대로 둔다
                return cached;
            }
            final var fresh = new CachedStatus(new CompletableFuture<>(), now);
            selected.set(new Lookup(mergeOnCompletion(deviceId, fresh, deviceEvents),
                    mergeFailed ? Source.RELOADED_AFTER_MERGE_FAILURE : Source.LOADED));
            created.set(fresh);
            return fresh;
        });

        if (created.get() != null) {
            load(deviceId, created.get());
        }
        return selected.get();
    }

    /**
     * 진행 중인 조회가 끝나면 조회 시작 이후 event를 병합한다. 병합 값을 믿을 수 없으면 조회 결과를 그대로 쓰고, 다음 요청이 완료된
     * 캐시 값으로 다시 판단해 재조회한다.
     */
    private CompletableFuture<SmartThingsDeviceStatusResDto> mergeOnCompletion(final String deviceId,
            final CachedStatus entry,
            final List<SmartThingsDeviceEvent> deviceEvents) {
        final var events = entry.eventsSinceLoad(deviceEvents);
        if (events.isEmpty()) {
            return entry.future();
        }
        return entry.future().thenApply(status -> {
            final var merged = merge(deviceId, status, events);
            return merged == null ? status : merged;
        });
    }

    /**
     * 캐시 값에 event를 병합한다. 병합 결과가 attribute별 최신 event 값을 반영하지 못하면(캐시 값의 갱신 시각을 알 수
     * 없거나 event 시각이 초 단위로 잘려 캐시 값보다 늦다고 판단하지 못한 경우 등) 응답이 event보다 뒤처질 수 있으므로 실패로
     * 본다. 완료 신호 복원과 누락 후보 관측은 상태 판정용이라 쓰지 않는다.
     *
     * @return 병합한 상태. 병합할 수 없거나 결과를 믿을 수 없으면 null
     */
    private SmartThingsDeviceStatusResDto merge(final String deviceId,
            final SmartThingsDeviceStatusResDto status,
            final List<SmartThingsDeviceEvent> events) {
        try {
            final var now = LocalDateTime.ofInstant(clock.instant(), DateTimeUtil.KOREA_ZONE);
            final var merged = eventMerger.merge(status, events, List.of(), null, now, now).status();
            final var main = merged.components() == null ? null : merged.components().get(MAIN_COMPONENT);
            if (main == null || !reflectsLatestEvents(main, events)) {
                log.info("display status event merge rejected deviceId={} reason=unreflected_event events={}",
                        deviceId,
                        events.size());
                return null;
            }
            return merged;
        } catch (RuntimeException e) {
            log.warn("display status event merge failed deviceId={} errorType={}",
                    deviceId,
                    e.getClass().getSimpleName());
            return null;
        }
    }

    /** attribute마다 가장 늦은 event 값이 병합 결과에 그대로 들어갔는지 확인한다. */
    private boolean reflectsLatestEvents(final ComponentStatus main, final List<SmartThingsDeviceEvent> events) {
        final var latest = new HashMap<String, SmartThingsDeviceEvent>();
        for (final var event : events) {
            latest.merge(DeviceStatusEventMerger.key(event.getCapability(), event.getAttribute()),
                    event,
                    (current, candidate) -> DeviceStatusEventMerger.EVENT_ORDER.compare(candidate, current) > 0
                            ? candidate
                            : current);
        }
        return latest.entrySet().stream()
                .allMatch(entry -> sameValue(entry.getKey(),
                        DeviceStatusEventMerger.mergedAttributeValue(main, entry.getKey()),
                        entry.getValue().getValue()));
    }

    /** 완료 예정 시각은 표기 형식이 달라도 같은 시각이면 같은 값으로 본다. */
    private boolean sameValue(final String attributeKey, final String actual, final String expected) {
        if (Objects.equals(actual, expected)) {
            return true;
        }
        if (actual == null || expected == null || !attributeKey.endsWith(COMPLETION_TIME_SUFFIX)) {
            return false;
        }
        final var actualTime = DateTimeUtil.parseAndConvertToKoreaTime(actual);
        return actualTime != null && actualTime.equals(DateTimeUtil.parseAndConvertToKoreaTime(expected));
    }

    private boolean isDisplayedAttribute(final SmartThingsDeviceEvent event) {
        return MAIN_COMPONENT.equals(event.getComponentId()) && DeviceStatusEventMerger.MERGED_ATTRIBUTES
                .contains(DeviceStatusEventMerger.key(event.getCapability(), event.getAttribute()));
    }

    private void load(final String deviceId, final CachedStatus entry) {
        try {
            CompletableFuture
                    .supplyAsync(() -> SmartThingsCallContext.call(SmartThingsCallSource.DISPLAY,
                            () -> deviceStatusQuerySupport.queryDeviceStatus(deviceId)))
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

    /** 저장 시각은 JPA auditing이 서버 기본 시간대의 현재 시각으로 채우므로 호출 시점의 기본 시간대로 바꾼다. */
    private LocalDateTime toLocalDateTime(final Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneId.systemDefault());
    }

    private static Instant toInstant(final LocalDateTime dateTime) {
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
     * @param events
     *            기기별로 병합할 수 있는 event. 현황 응답에 쓰는 main component attribute만 담는다
     * @param eventAware
     *            event를 캐시 값에 반영하는지 여부
     */
    private record Freshness(Duration ttl, Map<String, List<SmartThingsDeviceEvent>> events, boolean eventAware) {

        private static Freshness timeOnly(final Duration ttl) {
            return new Freshness(ttl, Map.of(), false);
        }
    }

    private record Lookup(CompletableFuture<SmartThingsDeviceStatusResDto> future, Source source) {
    }

    /** 이번 요청에서 기기 상태를 어디서 얻었는지 */
    private enum Source {
        /** 캐시 값이나 진행 중인 조회를 그대로 썼다 */
        REUSED,
        /** 캐시 값에 event를 병합했다 */
        MERGED,
        /** 새로 조회했다 */
        LOADED,
        /** event를 병합할 수 없어 다시 조회했다 */
        RELOADED_AFTER_MERGE_FAILURE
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

        /** 완료된 값을 유지 시간 안에서 재사용할 수 있는지 판단한다. 진행 중인 조회는 호출 측이 먼저 걸러 낸다. */
        private boolean reusableAt(final Instant now, final Duration ttl) {
            return future.isDone() && !future.isCompletedExceptionally() && now.isBefore(loadedAt.plus(ttl));
        }

        /** 조회를 시작한 뒤에 저장됐을 수 있는 event만 고른다. 저장 시각 정밀도와 인스턴스 간 시계 차이만큼 여유를 둔다. */
        private List<SmartThingsDeviceEvent> eventsSinceLoad(final List<SmartThingsDeviceEvent> events) {
            final var from = loadedAt.minus(EVENT_LOOKUP_MARGIN);
            return events.stream().filter(event -> !toInstant(event.getCreatedAt()).isBefore(from)).toList();
        }
    }
}
