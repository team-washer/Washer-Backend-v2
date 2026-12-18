package team.washer.server.v2.domain.smartthings.scheduler;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsApiCallCounter;

/**
 * SmartThings API 호출 수를 1시간마다 출처별 로그로 남긴다.
 *
 * <p>
 * 출처마다 한 줄씩, 호출이 없던 출처도 0으로 남긴다. 로그를 남긴 뒤 값을 0으로 되돌리므로 여러 줄을 더하면 그 기간의 합계가 된다.
 * 종료할 때도 남은 값을 남겨 배포로 집계가 빠지지 않게 한다. 집계는 인스턴스별이다.
 * </p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SmartThingsApiCallStatsScheduler {

    private final SmartThingsApiCallCounter callCounter;

    @Scheduled(cron = "0 0 * * * *", zone = "Asia/Seoul")
    public void report() {
        callCounter.drain()
                .forEach(count -> log.info("smartthings api calls source={} count={} blocked={}",
                        count.source().getLabel(),
                        count.sent(),
                        count.blocked()));
    }

    @PreDestroy
    public void reportOnShutdown() {
        report();
    }
}
