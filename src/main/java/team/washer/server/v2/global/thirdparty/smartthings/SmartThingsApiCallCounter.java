package team.washer.server.v2.global.thirdparty.smartthings;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

import org.springframework.stereotype.Component;

/**
 * SmartThings API 호출 수를 출처별로 센다.
 *
 * <p>
 * 실제로 보낸 요청과, 호출 한도 초과({@code 402})로 중단된 동안 보내지 않고 실패시킨 요청을 따로 센다. Feign 재시도도
 * SmartThings에는 별도 요청으로 잡히므로 시도마다 하나씩 센다. 값은 인스턴스 메모리에만 두며 {@link #drain()}을 부를
 * 때마다 0으로 돌아간다.
 * </p>
 */
@Component
public class SmartThingsApiCallCounter {

    private final Map<SmartThingsCallSource, LongAdder> sent = newCounters();
    private final Map<SmartThingsCallSource, LongAdder> blocked = newCounters();

    /**
     * SmartThings로 보낸 요청 하나를 센다.
     */
    public void recordSent(final SmartThingsCallSource source) {
        sent.get(source).increment();
    }

    /**
     * 호출 중단 중이라 보내지 않은 요청 하나를 센다.
     */
    public void recordBlocked(final SmartThingsCallSource source) {
        blocked.get(source).increment();
    }

    /**
     * 출처별 누적 값을 꺼내고 0으로 되돌린다. 모든 출처를 정의 순서대로 반환한다.
     */
    public List<SourceCount> drain() {
        return Arrays.stream(SmartThingsCallSource.values()).map(
                source -> new SourceCount(source, sent.get(source).sumThenReset(), blocked.get(source).sumThenReset()))
                .toList();
    }

    private static Map<SmartThingsCallSource, LongAdder> newCounters() {
        final var counters = new EnumMap<SmartThingsCallSource, LongAdder>(SmartThingsCallSource.class);
        Arrays.stream(SmartThingsCallSource.values()).forEach(source -> counters.put(source, new LongAdder()));
        return counters;
    }

    /**
     * 한 출처의 집계 값.
     *
     * @param source
     *            호출 출처
     * @param sent
     *            SmartThings로 보낸 요청 수
     * @param blocked
     *            호출 중단 중이라 보내지 않은 요청 수
     */
    public record SourceCount(SmartThingsCallSource source, long sent, long blocked) {
    }
}
