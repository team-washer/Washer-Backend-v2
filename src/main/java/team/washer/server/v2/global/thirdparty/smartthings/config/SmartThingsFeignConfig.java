package team.washer.server.v2.global.thirdparty.smartthings.config;

import org.springframework.context.annotation.Bean;

import feign.Logger;
import feign.Request;
import feign.RequestInterceptor;
import feign.RequestTemplate;
import feign.Retryer;
import feign.codec.EncodeException;
import feign.codec.Encoder;
import feign.codec.ErrorDecoder;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsApiCallCounter;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsCallContext;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsCallSource;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsQuotaGuard;
import team.washer.server.v2.global.thirdparty.smartthings.feign.SmartThingsApiException;
import team.washer.server.v2.global.thirdparty.smartthings.feign.SmartThingsFeignErrorDecoder;
import tools.jackson.databind.ObjectMapper;

/**
 * SmartThings Feign 클라이언트 전용 설정입니다.
 *
 * <p>
 * {@code @FeignClient(configuration = ...)}로 지정한 클라이언트에만 적용합니다.
 * {@code @Configuration}을 붙여 컴포넌트 스캔 대상이 되면 재시도·타임아웃 빈이 모든 Feign 클라이언트로 퍼지고, 다른
 * 클라이언트의 전용 빈과 충돌해 애플리케이션이 기동하지 못합니다.
 * </p>
 */
public class SmartThingsFeignConfig {

    public static final String API_CLIENT_NAME = "smartthings-api";
    public static final int CONNECT_TIMEOUT_MILLIS = 5000;
    public static final int READ_TIMEOUT_MILLIS = 5000;
    public static final int MAX_ATTEMPTS = 2;
    public static final int MAX_RETRY_BACKOFF_MILLIS = 1000;
    public static final long MAX_REQUEST_LIFETIME_MILLIS = (long) MAX_ATTEMPTS
            * (CONNECT_TIMEOUT_MILLIS + READ_TIMEOUT_MILLIS) + (long) (MAX_ATTEMPTS - 1) * MAX_RETRY_BACKOFF_MILLIS;
    private static final String DEVICE_COMMAND_PATH_SUFFIX = "/commands";

    @Bean
    public Request.Options smartThingsRequestOptions() {
        return new Request.Options(CONNECT_TIMEOUT_MILLIS, READ_TIMEOUT_MILLIS);
    }

    @Bean
    public Retryer smartThingsRetryer() {
        return new Retryer.Default(100, 1000, MAX_ATTEMPTS);
    }

    @Bean
    public ErrorDecoder smartThingsFeignErrorDecoder(SmartThingsQuotaGuard quotaGuard) {
        return new SmartThingsFeignErrorDecoder(quotaGuard);
    }

    /**
     * SmartThings API 요청을 출처별로 세고, 월 호출 한도 초과로 호출이 중단된 동안에는 요청을 보내지 않고 402와 같은 예외로
     * 즉시 실패시킨다. 호출 계층은 실제 402 응답과 같은 오류 코드로 처리한다. 토큰 갱신이 막혀 한도가 풀린 뒤에도 호출하지 못하는 일이
     * 없도록 OAuth 클라이언트에는 적용하지 않는다.
     *
     * <p>
     * Feign은 재시도할 때마다 인터셉터를 다시 거치므로 재시도 요청도 하나씩 센다. 출처는
     * {@link SmartThingsCallContext}에서 읽고, 지정되지 않았으면 기기 명령은 {@code command}, 나머지는
     * {@code other}로 센다.
     * </p>
     */
    @Bean
    public RequestInterceptor smartThingsQuotaGuardInterceptor(SmartThingsQuotaGuard quotaGuard,
            SmartThingsApiCallCounter callCounter) {
        return template -> {
            final var target = template.feignTarget();
            if (target == null || !API_CLIENT_NAME.equals(target.name())) {
                return;
            }
            final var source = resolveSource(template);
            if (quotaGuard.isPaused()) {
                callCounter.recordBlocked(source);
                throw new SmartThingsApiException(402);
            }
            callCounter.recordSent(source);
        };
    }

    private static SmartThingsCallSource resolveSource(final RequestTemplate template) {
        return SmartThingsCallContext.current().orElseGet(
                () -> isDeviceCommand(template) ? SmartThingsCallSource.COMMAND : SmartThingsCallSource.OTHER);
    }

    private static boolean isDeviceCommand(final RequestTemplate template) {
        final var path = template.path();
        return "POST".equals(template.method()) && path != null && path.endsWith(DEVICE_COMMAND_PATH_SUFFIX);
    }

    @Bean
    public Logger.Level smartThingsFeignLoggerLevel() {
        return Logger.Level.BASIC;
    }

    @Bean
    public Encoder smartThingsFeignEncoder(ObjectMapper objectMapper) {
        return (object, bodyType, template) -> {
            try {
                if (object instanceof String s) {
                    template.body(s);
                } else {
                    template.body(objectMapper.writeValueAsString(object));
                }
            } catch (Exception e) {
                throw new EncodeException("요청 바디 직렬화에 실패했습니다", e);
            }
        };
    }
}
