package team.washer.server.v2.global.thirdparty.smartthings.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import feign.RequestTemplate;
import feign.Target;
import team.washer.server.v2.domain.machine.entity.Machine;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsQuotaGuard;
import team.washer.server.v2.global.thirdparty.smartthings.feign.SmartThingsApiException;

@DisplayName("SmartThings 호출 제한 설정은")
class SmartThingsFeignConfigTest {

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
        final var quotaGuard = mock(SmartThingsQuotaGuard.class);
        given(quotaGuard.isPaused()).willReturn(true);
        final var interceptor = new SmartThingsFeignConfig().smartThingsQuotaGuardInterceptor(quotaGuard);

        // When & Then
        assertThatThrownBy(() -> interceptor.apply(template(SmartThingsFeignConfig.API_CLIENT_NAME)))
                .isInstanceOf(SmartThingsApiException.class).extracting(e -> ((SmartThingsApiException) e).getStatus())
                .isEqualTo(402);
    }

    @Test
    @DisplayName("호출이 중단돼도 OAuth 토큰 요청은 막지 않는다")
    void allowsOAuthRequestWhilePaused() {
        // Given
        final var quotaGuard = mock(SmartThingsQuotaGuard.class);
        given(quotaGuard.isPaused()).willReturn(true);
        final var interceptor = new SmartThingsFeignConfig().smartThingsQuotaGuardInterceptor(quotaGuard);

        // When & Then
        assertThatCode(() -> interceptor.apply(template("smartthings-oauth"))).doesNotThrowAnyException();
    }

    private RequestTemplate template(final String clientName) {
        final var template = new RequestTemplate();
        template.feignTarget(new Target.HardCodedTarget<>(Object.class, clientName, "http://localhost"));
        return template;
    }
}
