package team.washer.server.v2.global.thirdparty.smartthings.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import feign.Request;
import feign.RequestTemplate;
import feign.Target;
import team.washer.server.v2.domain.machine.entity.Machine;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsApiCallCounter;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsApiCallCounter.SourceCount;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsCallContext;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsCallSource;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsQuotaGuard;
import team.washer.server.v2.global.thirdparty.smartthings.feign.SmartThingsApiException;

@DisplayName("SmartThings 호출 제한 설정은")
class SmartThingsFeignConfigTest {

    private final SmartThingsQuotaGuard quotaGuard = mock(SmartThingsQuotaGuard.class);
    private final SmartThingsApiCallCounter callCounter = new SmartThingsApiCallCounter();

    @Test
    @DisplayName("전원 차단 선점 만료 시간보다 짧다")
    void staysWithinShutdownClaimTimeout() {
        // Given & When
        final var maximumRequestLifetime = SmartThingsFeignConfig.MAX_REQUEST_LIFETIME_MILLIS;

        // Then
        assertThat(maximumRequestLifetime).isLessThan(Machine.SHUTDOWN_CLAIM_TIMEOUT.toMillis());
        assertThat(maximumRequestLifetime).isLessThan(Machine.SHUTDOWN_COMMAND_RECOVERY_TIMEOUT.toMillis());
    }

    @Test
    @DisplayName("호출이 중단된 동안 API 요청은 보내기 전에 402로 실패시킨다")
    void blocksApiRequestWhilePaused() {
        // Given
        given(quotaGuard.isPaused()).willReturn(true);
        final var interceptor = new SmartThingsFeignConfig().smartThingsQuotaGuardInterceptor(quotaGuard, callCounter);

        // When & Then
        assertThatThrownBy(() -> interceptor.apply(template(SmartThingsFeignConfig.API_CLIENT_NAME)))
                .isInstanceOf(SmartThingsApiException.class).extracting(e -> ((SmartThingsApiException) e).getStatus())
                .isEqualTo(402);
    }

    @Test
    @DisplayName("호출이 중단돼도 OAuth 토큰 요청은 막지 않는다")
    void allowsOAuthRequestWhilePaused() {
        // Given
        given(quotaGuard.isPaused()).willReturn(true);
        final var interceptor = new SmartThingsFeignConfig().smartThingsQuotaGuardInterceptor(quotaGuard, callCounter);

        // When & Then
        assertThatCode(() -> interceptor.apply(template("smartthings-oauth"))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("보낸 요청은 지정된 출처로 센다")
    void countsSentRequestWithBoundSource() {
        // Given
        final var interceptor = new SmartThingsFeignConfig().smartThingsQuotaGuardInterceptor(quotaGuard, callCounter);
        final var template = template(SmartThingsFeignConfig.API_CLIENT_NAME, "GET", "/v1/devices/device-1/status");

        // When
        SmartThingsCallContext.run(SmartThingsCallSource.DISPLAY, () -> interceptor.apply(template));

        // Then
        assertThat(countOf(SmartThingsCallSource.DISPLAY))
                .isEqualTo(new SourceCount(SmartThingsCallSource.DISPLAY, 1, 0));
    }

    @Test
    @DisplayName("출처가 지정되지 않은 기기 명령은 command, 나머지는 other로 센다")
    void countsUnboundRequestByEndpoint() {
        // Given
        final var interceptor = new SmartThingsFeignConfig().smartThingsQuotaGuardInterceptor(quotaGuard, callCounter);

        // When
        interceptor.apply(template(SmartThingsFeignConfig.API_CLIENT_NAME, "POST", "/v1/devices/device-1/commands"));
        interceptor.apply(template(SmartThingsFeignConfig.API_CLIENT_NAME, "GET", "/v1/devices/device-1/status"));
        interceptor.apply(
                template(SmartThingsFeignConfig.API_CLIENT_NAME, "POST", "/v1/installedapps/app-1/subscriptions"));

        // Then
        final var counts = callCounter.drain();
        assertThat(counts).contains(new SourceCount(SmartThingsCallSource.COMMAND, 1, 0),
                new SourceCount(SmartThingsCallSource.OTHER, 2, 0));
    }

    @Test
    @DisplayName("호출이 중단된 동안 보내지 않은 요청은 따로 센다")
    void countsBlockedRequestSeparately() {
        // Given
        given(quotaGuard.isPaused()).willReturn(true);
        final var interceptor = new SmartThingsFeignConfig().smartThingsQuotaGuardInterceptor(quotaGuard, callCounter);
        final var template = template(SmartThingsFeignConfig.API_CLIENT_NAME, "GET", "/v1/devices/device-1/status");

        // When
        assertThatThrownBy(
                () -> SmartThingsCallContext.run(SmartThingsCallSource.LIFECYCLE, () -> interceptor.apply(template)))
                .isInstanceOf(SmartThingsApiException.class);

        // Then
        assertThat(countOf(SmartThingsCallSource.LIFECYCLE))
                .isEqualTo(new SourceCount(SmartThingsCallSource.LIFECYCLE, 0, 1));
    }

    @Test
    @DisplayName("OAuth 토큰 요청은 세지 않는다")
    void doesNotCountOAuthRequest() {
        // Given
        final var interceptor = new SmartThingsFeignConfig().smartThingsQuotaGuardInterceptor(quotaGuard, callCounter);

        // When
        interceptor.apply(template("smartthings-oauth"));

        // Then
        assertThat(callCounter.drain()).allSatisfy(count -> {
            assertThat(count.sent()).isZero();
            assertThat(count.blocked()).isZero();
        });
    }

    private SourceCount countOf(final SmartThingsCallSource source) {
        return callCounter.drain().stream().filter(count -> count.source() == source).findFirst().orElseThrow();
    }

    private RequestTemplate template(final String clientName) {
        return template(clientName, "GET", "/");
    }

    private RequestTemplate template(final String clientName, final String method, final String path) {
        final var template = new RequestTemplate();
        template.method(Request.HttpMethod.valueOf(method));
        template.uri(path);
        template.feignTarget(new Target.HardCodedTarget<>(Object.class, clientName, "http://localhost"));
        return template;
    }
}
