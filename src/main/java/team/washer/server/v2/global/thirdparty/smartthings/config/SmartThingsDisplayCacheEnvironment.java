package team.washer.server.v2.global.thirdparty.smartthings.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 기기 현황 화면 표시용 SmartThings 상태 캐시 설정
 *
 * <p>
 * 표시용 캐시는 기기 현황 조회에만 쓰고 예약 검증·lifecycle·전원 차단 판정에는 쓰지 않는다. 값을 벗어나면 기본값이나 허용 범위의
 * 끝값으로 맞춘다.
 * </p>
 *
 * @param ttlSeconds
 *            webhook 수신이 꺼져 있거나 event를 확인할 수 없을 때의 캐시 유지 시간(초). 기본 3초, 허용 범위
 *            1~10초
 * @param eventInvalidatedTtlSeconds
 *            webhook 수신이 켜져 있을 때의 캐시 유지 시간(초). 그 사이에 받은 event는 다시 조회하지 않고 캐시 값에
 *            병합하므로, 이 값은 event 누락에 대비한 상한이다. 기본 60초, 허용 범위 1~3600초
 */
@ConfigurationProperties(prefix = "third-party.smartthings.display-cache")
public record SmartThingsDisplayCacheEnvironment(long ttlSeconds, long eventInvalidatedTtlSeconds) {

    public static final long DEFAULT_TTL_SECONDS = 3;
    public static final long MAX_TTL_SECONDS = 10;
    public static final long DEFAULT_EVENT_INVALIDATED_TTL_SECONDS = 60;
    public static final long MAX_EVENT_INVALIDATED_TTL_SECONDS = 3600;

    public SmartThingsDisplayCacheEnvironment {
        if (ttlSeconds <= 0) {
            ttlSeconds = DEFAULT_TTL_SECONDS;
        }
        ttlSeconds = Math.min(ttlSeconds, MAX_TTL_SECONDS);
        if (eventInvalidatedTtlSeconds <= 0) {
            eventInvalidatedTtlSeconds = DEFAULT_EVENT_INVALIDATED_TTL_SECONDS;
        }
        eventInvalidatedTtlSeconds = Math.min(eventInvalidatedTtlSeconds, MAX_EVENT_INVALIDATED_TTL_SECONDS);
    }
}
