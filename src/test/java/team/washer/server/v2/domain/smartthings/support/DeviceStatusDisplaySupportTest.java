package team.washer.server.v2.domain.smartthings.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.AttributeState;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.ComponentStatus;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.SwitchCapability;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.WasherOperatingState;
import team.washer.server.v2.domain.smartthings.entity.SmartThingsDeviceEvent;
import team.washer.server.v2.domain.smartthings.enums.MachineOperatingState;
import team.washer.server.v2.domain.smartthings.repository.SmartThingsDeviceEventRepository;
import team.washer.server.v2.global.common.error.code.ErrorCode;
import team.washer.server.v2.global.common.error.exception.ErrorCodeException;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsQuotaGuard;
import team.washer.server.v2.global.thirdparty.smartthings.config.SmartThingsDisplayCacheEnvironment;
import team.washer.server.v2.global.thirdparty.smartthings.config.SmartThingsWebhookEnvironment;
import team.washer.server.v2.global.util.DateTimeUtil;

@DisplayName("DeviceStatusDisplaySupport 클래스의")
class DeviceStatusDisplaySupportTest {

    private static final Instant START = Instant.parse("2026-12-15T12:00:00Z");
    private static final String DEVICE_ID = "device-1";
    private static final Duration SHORT_TTL = Duration.ofSeconds(3);
    private static final Duration EVENT_INVALIDATED_TTL = Duration.ofSeconds(60);

    private DeviceStatusQuerySupport deviceStatusQuerySupport;
    private IdleShutdownTargetSelector idleShutdownTargetSelector;
    private SmartThingsDeviceEventRepository deviceEventRepository;
    private DeviceStatusEventMerger eventMerger;
    private SmartThingsQuotaGuard quotaGuard;
    private MutableClock clock;

    @BeforeEach
    void setUp() {
        deviceStatusQuerySupport = mock(DeviceStatusQuerySupport.class);
        idleShutdownTargetSelector = mock(IdleShutdownTargetSelector.class);
        deviceEventRepository = mock(SmartThingsDeviceEventRepository.class);
        eventMerger = spy(new DeviceStatusEventMerger());
        quotaGuard = mock(SmartThingsQuotaGuard.class);
        clock = new MutableClock(START);
        given(idleShutdownTargetSelector.findKnownOffDeviceIds(anyCollection())).willReturn(Set.of());
        given(deviceEventRepository.findByCreatedAtGreaterThanAndDeviceIdIn(any(), anyCollection()))
                .willReturn(List.of());
    }

    private DeviceStatusDisplaySupport support(final boolean webhookEnabled) {
        final var webhookEnvironment = new SmartThingsWebhookEnvironment(webhookEnabled, "app-id", null, 0, 0, 0, 0);
        final var displayCacheEnvironment = new SmartThingsDisplayCacheEnvironment(SHORT_TTL.toSeconds(),
                EVENT_INVALIDATED_TTL.toSeconds());
        return new DeviceStatusDisplaySupport(deviceStatusQuerySupport,
                idleShutdownTargetSelector,
                deviceEventRepository,
                eventMerger,
                webhookEnvironment,
                quotaGuard,
                displayCacheEnvironment,
                clock);
    }

    private static SmartThingsDeviceStatusResDto runningStatus(final String jobState) {
        final var washer = new WasherOperatingState(new AttributeState("run", null, null),
                new AttributeState(jobState, null, null),
                new AttributeState("2026-12-15T13:00:00Z", null, null));
        final var component = new ComponentStatus(washer,
                null,
                new SwitchCapability(new AttributeState("on", null, null)),
                null);
        return new SmartThingsDeviceStatusResDto(Map.of("main", component));
    }

    /**
     * SmartThings가 {@link #START} 1분 전에 갱신했다고 알려 준 실행 중 상태. 실제 조회 응답처럼 attribute마다
     * 갱신 시각이 있다.
     */
    private static SmartThingsDeviceStatusResDto timestampedRunningStatus(final String jobState) {
        final var updatedAt = START.minusSeconds(60).toString();
        final var washer = new WasherOperatingState(new AttributeState("run", updatedAt, null),
                new AttributeState(jobState, updatedAt, null),
                new AttributeState("2026-12-15T13:00:00Z", updatedAt, null));
        final var component = new ComponentStatus(washer,
                null,
                new SwitchCapability(new AttributeState("on", updatedAt, null)),
                null);
        return new SmartThingsDeviceStatusResDto(Map.of("main", component));
    }

    /** 서버가 지금으로부터 {@code offset}만큼 지난 시각에 저장한 washerJobState=rinse event를 만든다. */
    private SmartThingsDeviceEvent receivedEvent(final String deviceId, final Duration offset) {
        return attributeEvent(deviceId, "main", "washerOperatingState", "washerJobState", "rinse", offset);
    }

    /**
     * 서버가 지금으로부터 {@code offset}만큼 지난 시각에 저장한 event를 만든다. 저장 시각은 서버 기본 시간대, 발생 시각은
     * 한국 시간대 기준이며 둘 다 같은 순간을 가리킨다.
     */
    private SmartThingsDeviceEvent attributeEvent(final String deviceId,
            final String componentId,
            final String capability,
            final String attribute,
            final String value,
            final Duration offset) {
        final var at = clock.instant().plus(offset);
        final var receivedAt = LocalDateTime.ofInstant(at, ZoneId.systemDefault());
        final var event = SmartThingsDeviceEvent.builder()
                .eventId(deviceId + "-" + componentId + "-" + attribute + "-" + offset).deviceId(deviceId)
                .componentId(componentId).capability(capability).attribute(attribute).value(value)
                .eventTime(LocalDateTime.ofInstant(at, DateTimeUtil.KOREA_ZONE)).build();
        ReflectionTestUtils.setField(event, "createdAt", receivedAt);
        return event;
    }

    private void givenEvents(final SmartThingsDeviceEvent... events) {
        given(deviceEventRepository.findByCreatedAtGreaterThanAndDeviceIdIn(any(), anyCollection()))
                .willReturn(List.of(events));
    }

    @Nested
    @DisplayName("queryAllDevicesStatusForDisplay 메서드는")
    class Describe_queryAllDevicesStatusForDisplay {

        @Test
        @DisplayName("기기 목록이 비어 있으면 아무것도 조회하지 않는다")
        void it_returns_empty_for_empty_input() {
            // Given
            final var support = support(true);

            // When
            final var result = support.queryAllDevicesStatusForDisplay(List.of());

            // Then
            assertThat(result).isEmpty();
            then(deviceStatusQuerySupport).shouldHaveNoInteractions();
        }

        @Nested
        @DisplayName("webhook 수신이 꺼져 있으면")
        class Context_with_webhook_disabled {

            @Test
            @DisplayName("짧은 유지 시간 안의 재요청은 SmartThings를 다시 호출하지 않는다")
            void it_reuses_within_short_ttl() {
                // Given
                final var support = support(false);
                final var status = runningStatus("wash");
                given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID)).willReturn(status);

                // When
                final var first = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                clock.advance(SHORT_TTL.minusMillis(1));
                final var second = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));

                // Then
                assertThat(first).containsEntry(DEVICE_ID, status);
                assertThat(second).containsEntry(DEVICE_ID, status);
                then(deviceStatusQuerySupport).should(times(1)).queryDeviceStatus(DEVICE_ID);
            }

            @Test
            @DisplayName("짧은 유지 시간이 지나면 다시 조회한다")
            void it_reloads_after_short_ttl() {
                // Given
                final var support = support(false);
                final var before = runningStatus("wash");
                final var after = runningStatus("rinse");
                given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID)).willReturn(before, after);

                // When
                support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                clock.advance(SHORT_TTL);
                final var result = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));

                // Then
                assertThat(result).containsEntry(DEVICE_ID, after);
                then(deviceStatusQuerySupport).should(times(2)).queryDeviceStatus(DEVICE_ID);
            }

            @Test
            @DisplayName("webhook event를 조회하지 않는다")
            void it_does_not_read_events() {
                // Given
                final var support = support(false);
                given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID)).willReturn(runningStatus("wash"));

                // When
                support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));

                // Then
                then(deviceEventRepository).shouldHaveNoInteractions();
            }
        }

        @Nested
        @DisplayName("같은 기기를 동시에 요청하면")
        class Context_with_concurrent_requests {

            @Test
            @DisplayName("SmartThings를 한 번만 호출하고 모든 요청이 그 결과를 함께 쓴다")
            void it_coalesces_concurrent_requests() throws Exception {
                // Given
                final var support = support(false);
                final var status = runningStatus("wash");
                final var entered = new CountDownLatch(1);
                final var release = new CountDownLatch(1);
                given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID)).willAnswer(invocation -> {
                    entered.countDown();
                    release.await(5, TimeUnit.SECONDS);
                    return status;
                });
                final var callers = 8;
                final var executor = Executors.newFixedThreadPool(callers);
                final var callerThreads = ConcurrentHashMap.<Thread>newKeySet();

                try {
                    // When
                    final var futures = IntStream.range(0, callers).mapToObj(i -> CompletableFuture.supplyAsync(() -> {
                        callerThreads.add(Thread.currentThread());
                        return support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                    }, executor)).toList();
                    assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                    awaitAllWaiting(callerThreads, callers);
                    release.countDown();
                    final var results = futures.stream().map(CompletableFuture::join).toList();

                    // Then
                    assertThat(results).hasSize(callers)
                            .allSatisfy(result -> assertThat(result).containsEntry(DEVICE_ID, status));
                    then(deviceStatusQuerySupport).should(times(1)).queryDeviceStatus(DEVICE_ID);
                } finally {
                    release.countDown();
                    executor.shutdownNow();
                }
            }

            @Test
            @DisplayName("조회 중에 event가 저장돼도 진행 중인 조회를 함께 기다리고, 조회가 끝나면 event 값을 병합한다")
            void it_reuses_in_flight_lookup_after_event() throws Exception {
                // Given
                final var support = support(true);
                final var status = timestampedRunningStatus("wash");
                final var entered = new CountDownLatch(1);
                final var release = new CountDownLatch(1);
                given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID)).willAnswer(invocation -> {
                    entered.countDown();
                    release.await(5, TimeUnit.SECONDS);
                    return status;
                });
                final var executor = Executors.newFixedThreadPool(2);
                final var firstThread = ConcurrentHashMap.<Thread>newKeySet();
                final var secondThread = ConcurrentHashMap.<Thread>newKeySet();

                try {
                    // When
                    final var first = CompletableFuture.supplyAsync(() -> {
                        firstThread.add(Thread.currentThread());
                        return support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                    }, executor);
                    assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                    // 조회를 시작한 직후에 저장된 event
                    givenEvents(receivedEvent(DEVICE_ID, Duration.ofMillis(500)));
                    final var second = CompletableFuture.supplyAsync(() -> {
                        secondThread.add(Thread.currentThread());
                        return support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                    }, executor);
                    awaitAllWaiting(secondThread, 1);
                    release.countDown();

                    // Then
                    assertThat(first.join()).containsEntry(DEVICE_ID, status);
                    assertThat(second.join().get(DEVICE_ID).getJobState(true)).isEqualTo("rinse");
                    then(deviceStatusQuerySupport).should(times(1)).queryDeviceStatus(DEVICE_ID);
                } finally {
                    release.countDown();
                    executor.shutdownNow();
                }
            }

            /** 모든 호출자가 진행 중인 조회 결과를 기다리는 상태가 될 때까지 기다린다. */
            private void awaitAllWaiting(final Set<Thread> threads, final int expected) throws InterruptedException {
                final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < deadline) {
                    if (threads.size() == expected
                            && threads.stream().allMatch(thread -> thread.getState() == Thread.State.WAITING)) {
                        return;
                    }
                    Thread.sleep(10);
                }
                throw new AssertionError("호출자가 제한 시간 안에 조회 결과를 기다리지 않았습니다");
            }
        }

        @Nested
        @DisplayName("조회에 실패하면")
        class Context_with_failed_query {

            @Test
            @DisplayName("실패한 결과를 캐시에 남기지 않고 다음 요청에서 바로 다시 조회한다")
            void it_does_not_cache_failure() {
                // Given
                final var support = support(false);
                final var status = runningStatus("wash");
                given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID))
                        .willThrow(new ErrorCodeException(ErrorCode.SMARTTHINGS_RATE_LIMITED)).willReturn(status);

                // When
                final var failed = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                final var retried = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));

                // Then
                assertThat(failed).isEmpty();
                assertThat(retried).containsEntry(DEVICE_ID, status);
                then(deviceStatusQuerySupport).should(times(2)).queryDeviceStatus(DEVICE_ID);
            }

            @Test
            @DisplayName("실패한 기기만 결과에서 빼고 나머지 기기 상태는 반환한다")
            void it_omits_only_failed_device() {
                // Given
                final var support = support(false);
                final var status = runningStatus("wash");
                given(deviceStatusQuerySupport.queryDeviceStatus("device-ok")).willReturn(status);
                given(deviceStatusQuerySupport.queryDeviceStatus("device-fail"))
                        .willThrow(new ErrorCodeException(ErrorCode.SMARTTHINGS_STATUS_UNAVAILABLE));

                // When
                final var result = support.queryAllDevicesStatusForDisplay(List.of("device-ok", "device-fail"));

                // Then
                assertThat(result).containsOnlyKeys("device-ok").containsEntry("device-ok", status);
            }
        }

        @Nested
        @DisplayName("webhook 수신이 켜져 있으면")
        class Context_with_webhook_enabled {

            @Test
            @DisplayName("꺼져 있다고 알려진 기기는 SmartThings를 호출하지 않고 꺼짐 상태를 반환한다")
            void it_serves_known_off_device_without_call() {
                // Given
                final var support = support(true);
                given(idleShutdownTargetSelector.findKnownOffDeviceIds(anyCollection())).willReturn(Set.of(DEVICE_ID));

                // When
                final var result = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));

                // Then
                final var status = result.get(DEVICE_ID);
                assertThat(status).isNotNull();
                assertThat(status.getSwitchStatus()).isEqualTo("off");
                assertThat(status.getOperatingState(true)).isEqualTo(MachineOperatingState.STOP);
                assertThat(status.getOperatingState(false)).isEqualTo(MachineOperatingState.STOP);
                assertThat(status.getJobState(true)).isEqualTo("none");
                assertThat(status.getJobState(false)).isEqualTo("none");
                assertThat(status.getCompletionTime(true)).isNull();
                then(deviceStatusQuerySupport).should(never()).queryDeviceStatus(anyString());
            }

            @Test
            @DisplayName("새 event가 없으면 짧은 유지 시간이 지나도 캐시 값을 재사용한다")
            void it_reuses_beyond_short_ttl_without_events() {
                // Given
                final var support = support(true);
                final var status = runningStatus("wash");
                given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID)).willReturn(status);

                // When
                support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                clock.advance(EVENT_INVALIDATED_TTL.minusSeconds(1));
                final var result = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));

                // Then
                assertThat(result).containsEntry(DEVICE_ID, status);
                then(deviceStatusQuerySupport).should(times(1)).queryDeviceStatus(DEVICE_ID);
            }

            @Test
            @DisplayName("긴 유지 시간이 지나면 새 event가 없어도 다시 조회한다")
            void it_reloads_after_event_invalidated_ttl() {
                // Given
                final var support = support(true);
                given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID)).willReturn(runningStatus("wash"));

                // When
                support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                clock.advance(EVENT_INVALIDATED_TTL);
                support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));

                // Then
                then(deviceStatusQuerySupport).should(times(2)).queryDeviceStatus(DEVICE_ID);
            }

            @Nested
            @DisplayName("캐시 값의 조회를 시작한 뒤에 저장된 event가 있으면")
            class Context_with_newer_event {

                @Test
                @DisplayName("다시 조회하지 않고 event 값을 병합해 응답한다")
                void it_merges_event_without_reload() {
                    // Given
                    final var support = support(true);
                    given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID))
                            .willReturn(timestampedRunningStatus("wash"));
                    support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                    clock.advance(Duration.ofSeconds(10));
                    givenEvents(receivedEvent(DEVICE_ID, Duration.ofSeconds(-5)));

                    // When
                    final var first = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                    clock.advance(Duration.ofSeconds(10));
                    final var second = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));

                    // Then
                    assertThat(first.get(DEVICE_ID).getJobState(true)).isEqualTo("rinse");
                    assertThat(first.get(DEVICE_ID).getOperatingState(true)).isEqualTo(MachineOperatingState.RUN);
                    assertThat(second.get(DEVICE_ID).getJobState(true)).isEqualTo("rinse");
                    then(deviceStatusQuerySupport).should(times(1)).queryDeviceStatus(DEVICE_ID);
                }

                @Test
                @DisplayName("여러 attribute의 event를 각각 병합한다")
                void it_merges_each_attribute() {
                    // Given
                    final var support = support(true);
                    given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID))
                            .willReturn(timestampedRunningStatus("rinse"));
                    support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                    clock.advance(Duration.ofSeconds(10));
                    givenEvents(
                            attributeEvent(DEVICE_ID,
                                    "main",
                                    "washerOperatingState",
                                    "machineState",
                                    "stop",
                                    Duration.ofSeconds(-3)),
                            attributeEvent(DEVICE_ID,
                                    "main",
                                    "washerOperatingState",
                                    "washerJobState",
                                    "finish",
                                    Duration.ofSeconds(-3)),
                            attributeEvent(DEVICE_ID,
                                    "main",
                                    "washerOperatingState",
                                    "completionTime",
                                    "2026-12-15T12:00:07.000Z",
                                    Duration.ofSeconds(-3)),
                            attributeEvent(DEVICE_ID, "main", "switch", "switch", "off", Duration.ofSeconds(-2)));

                    // When
                    final var result = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID)).get(DEVICE_ID);

                    // Then
                    assertThat(result.getOperatingState(true)).isEqualTo(MachineOperatingState.STOP);
                    assertThat(result.getJobState(true)).isEqualTo("finish");
                    assertThat(result.getCompletionTime(true)).isEqualTo("2026-12-15T12:00:07.000Z");
                    assertThat(result.getSwitchStatus()).isEqualTo("off");
                    then(deviceStatusQuerySupport).should(times(1)).queryDeviceStatus(DEVICE_ID);
                }

                @Test
                @DisplayName("저장 시각이 잘려 조회 시작 직전으로 보이는 event도 병합한다")
                void it_merges_truncated_event() {
                    // Given
                    final var support = support(true);
                    given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID))
                            .willReturn(timestampedRunningStatus("wash"));
                    // 조회 시작 직후에 저장됐지만 DB 정밀도로 잘려 조회 시작보다 앞선 시각으로 읽힌 event
                    final var truncatedEvent = receivedEvent(DEVICE_ID, Duration.ofMillis(-500));
                    support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                    clock.advance(Duration.ofSeconds(10));
                    givenEvents(truncatedEvent);

                    // When
                    final var result = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));

                    // Then
                    assertThat(result.get(DEVICE_ID).getJobState(true)).isEqualTo("rinse");
                    then(deviceStatusQuerySupport).should(times(1)).queryDeviceStatus(DEVICE_ID);
                }

                @Test
                @DisplayName("현황에 쓰지 않는 attribute나 main 이외 component의 event로는 캐시 값을 바꾸지 않는다")
                void it_ignores_events_not_displayed() {
                    // Given
                    final var support = support(true);
                    final var status = timestampedRunningStatus("wash");
                    given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID)).willReturn(status);
                    support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                    clock.advance(Duration.ofSeconds(10));
                    givenEvents(
                            attributeEvent(DEVICE_ID,
                                    "main",
                                    "washerOperatingState",
                                    "supportedMachineStates",
                                    "[]",
                                    Duration.ofSeconds(-5)),
                            attributeEvent(DEVICE_ID,
                                    "sub",
                                    "washerOperatingState",
                                    "washerJobState",
                                    "rinse",
                                    Duration.ofSeconds(-5)));

                    // When
                    final var result = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));

                    // Then
                    assertThat(result).containsEntry(DEVICE_ID, status);
                    then(deviceStatusQuerySupport).should(times(1)).queryDeviceStatus(DEVICE_ID);
                }

                @Test
                @DisplayName("유지 시간 상한이 지나면 병합할 event가 있어도 다시 조회한다")
                void it_reloads_after_event_invalidated_ttl_even_with_events() {
                    // Given
                    final var support = support(true);
                    final var after = timestampedRunningStatus("spin");
                    given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID))
                            .willReturn(timestampedRunningStatus("wash"), after);
                    support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                    clock.advance(Duration.ofSeconds(10));
                    givenEvents(receivedEvent(DEVICE_ID, Duration.ofSeconds(-5)));
                    support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                    clock.advance(EVENT_INVALIDATED_TTL);

                    // When
                    final var result = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));

                    // Then
                    assertThat(result).containsEntry(DEVICE_ID, after);
                    then(deviceStatusQuerySupport).should(times(2)).queryDeviceStatus(DEVICE_ID);
                }

                @Test
                @DisplayName("캐시 값의 갱신 시각을 알 수 없어 event 값을 반영하지 못하면 다시 조회한다")
                void it_reloads_when_event_is_not_reflected() {
                    // Given
                    final var support = support(true);
                    final var before = runningStatus("wash");
                    final var after = runningStatus("rinse");
                    given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID)).willReturn(before, after);
                    support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                    clock.advance(Duration.ofSeconds(10));
                    givenEvents(receivedEvent(DEVICE_ID, Duration.ofSeconds(-5)));

                    // When
                    final var result = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                    clock.advance(Duration.ofSeconds(10));
                    final var next = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));

                    // Then
                    assertThat(result).containsEntry(DEVICE_ID, after);
                    assertThat(next).containsEntry(DEVICE_ID, after);
                    then(deviceStatusQuerySupport).should(times(2)).queryDeviceStatus(DEVICE_ID);
                }

                @Test
                @DisplayName("병합 중 오류가 나면 다시 조회한다")
                void it_reloads_when_merge_fails() {
                    // Given
                    final var support = support(true);
                    final var after = timestampedRunningStatus("rinse");
                    given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID))
                            .willReturn(timestampedRunningStatus("wash"), after);
                    support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                    clock.advance(Duration.ofSeconds(10));
                    givenEvents(receivedEvent(DEVICE_ID, Duration.ofSeconds(-5)));
                    willThrow(new IllegalStateException("merge failed")).given(eventMerger)
                            .merge(any(), anyList(), anyList(), any(), any(), any());

                    // When
                    final var result = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));

                    // Then
                    assertThat(result).containsEntry(DEVICE_ID, after);
                    then(deviceStatusQuerySupport).should(times(2)).queryDeviceStatus(DEVICE_ID);
                }
            }

            @Test
            @DisplayName("비교 여유보다 먼저 저장된 event로는 캐시 값을 버리지 않는다")
            void it_keeps_cache_for_older_event() {
                // Given
                final var support = support(true);
                final var status = runningStatus("wash");
                given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID)).willReturn(status);
                final var olderEvent = receivedEvent(DEVICE_ID, Duration.ofSeconds(-2));
                support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                clock.advance(Duration.ofSeconds(10));
                given(deviceEventRepository.findByCreatedAtGreaterThanAndDeviceIdIn(any(), anyCollection()))
                        .willReturn(List.of(olderEvent));

                // When
                final var result = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));

                // Then
                assertThat(result).containsEntry(DEVICE_ID, status);
                then(deviceStatusQuerySupport).should(times(1)).queryDeviceStatus(DEVICE_ID);
            }

            @Test
            @DisplayName("다른 기기의 event로는 캐시 값을 버리지 않는다")
            void it_ignores_other_device_event() {
                // Given
                final var support = support(true);
                given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID)).willReturn(runningStatus("wash"));
                support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                clock.advance(Duration.ofSeconds(10));
                given(deviceEventRepository.findByCreatedAtGreaterThanAndDeviceIdIn(any(), anyCollection()))
                        .willReturn(List.of(receivedEvent("device-other", Duration.ofSeconds(-5))));

                // When
                support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));

                // Then
                then(deviceStatusQuerySupport).should(times(1)).queryDeviceStatus(DEVICE_ID);
            }

            @Test
            @DisplayName("재사용할 캐시 값이 없으면 event를 조회하지 않는다")
            void it_skips_event_lookup_without_cache() {
                // Given
                final var support = support(true);
                given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID)).willReturn(runningStatus("wash"));

                // When
                support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));

                // Then
                then(deviceEventRepository).shouldHaveNoInteractions();
            }

            @Test
            @DisplayName("event 조회에 실패하면 짧은 유지 시간으로 판단한다")
            void it_falls_back_to_short_ttl_when_event_lookup_fails() {
                // Given
                final var support = support(true);
                given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID)).willReturn(runningStatus("wash"));
                support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                clock.advance(SHORT_TTL);
                given(deviceEventRepository.findByCreatedAtGreaterThanAndDeviceIdIn(any(), anyCollection()))
                        .willThrow(new IllegalStateException("db down"));

                // When
                support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));

                // Then
                then(deviceStatusQuerySupport).should(times(2)).queryDeviceStatus(DEVICE_ID);
            }
        }

        @Nested
        @DisplayName("SmartThings 호출이 중단된 동안에는")
        class Context_with_quota_paused {

            @Test
            @DisplayName("캐시 값이 없는 기기는 호출하지 않고 결과에서 뺀다")
            void it_omits_device_without_cache() {
                // Given
                final var support = support(false);
                given(quotaGuard.isPaused()).willReturn(true);

                // When
                final var result = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));

                // Then
                assertThat(result).isEmpty();
                then(deviceStatusQuerySupport).should(never()).queryDeviceStatus(anyString());
            }

            @Test
            @DisplayName("유지 시간 안의 캐시 값과 꺼진 기기 상태는 그대로 반환한다")
            void it_serves_cached_and_known_off_devices() {
                // Given
                final var support = support(true);
                final var status = runningStatus("wash");
                given(deviceStatusQuerySupport.queryDeviceStatus(DEVICE_ID)).willReturn(status);
                support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID));
                given(quotaGuard.isPaused()).willReturn(true);
                given(idleShutdownTargetSelector.findKnownOffDeviceIds(anyCollection()))
                        .willReturn(Set.of("device-off"));

                // When
                final var result = support.queryAllDevicesStatusForDisplay(List.of(DEVICE_ID, "device-off"));

                // Then
                assertThat(result).containsEntry(DEVICE_ID, status).containsKey("device-off");
                then(deviceStatusQuerySupport).should(times(1)).queryDeviceStatus(DEVICE_ID);
            }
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
