package team.washer.server.v2.global.thirdparty.smartthings.feign;

import feign.Response;
import feign.codec.ErrorDecoder;
import lombok.extern.slf4j.Slf4j;
import team.washer.server.v2.global.common.logging.SensitiveLogSanitizer;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsQuotaGuard;

/**
 * SmartThings 응답 상태를 내부 예외로 변환하는 Feign 오류 디코더이다.
 *
 * <p>
 * 반환하는 예외는 {@code RetryableException}이 아니므로 Feign이 재시도하지 않는다.
 * {@code 402 Payment
 * Required}는 월 호출 한도 초과이므로 {@link SmartThingsQuotaGuard}에 기록해 이후 호출을 일시 중단한다.
 * </p>
 */
@Slf4j
public class SmartThingsFeignErrorDecoder implements ErrorDecoder {

    private static final int PAYMENT_REQUIRED = 402;

    private final SmartThingsQuotaGuard quotaGuard;

    public SmartThingsFeignErrorDecoder(final SmartThingsQuotaGuard quotaGuard) {
        this.quotaGuard = quotaGuard;
    }

    @Override
    public Exception decode(final String methodKey, final Response response) {
        log.warn("smartthings api rejected request methodKey={} endpoint={} status={}",
                methodKey,
                SensitiveLogSanitizer.sanitizeEndpoint(response.request().url()),
                response.status());
        if (response.status() == PAYMENT_REQUIRED) {
            quotaGuard.recordPaymentRequired();
        }
        return new SmartThingsApiException(response.status());
    }
}
