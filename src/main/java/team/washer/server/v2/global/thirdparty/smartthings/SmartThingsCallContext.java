package team.washer.server.v2.global.thirdparty.smartthings;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * 현재 실행 흐름의 SmartThings 호출 출처를 {@link ScopedValue}로 전달한다.
 *
 * <p>
 * 출처는 호출한 스레드 안에서만 보인다. {@code CompletableFuture.supplyAsync}처럼 다른 스레드로 넘기는 작업은
 * {@link #propagate(Supplier)}로 감싸야 출처가 이어진다.
 * </p>
 */
public final class SmartThingsCallContext {

    private static final ScopedValue<SmartThingsCallSource> SOURCE = ScopedValue.newInstance();

    private SmartThingsCallContext() {
        throw new UnsupportedOperationException("Utility class cannot be instantiated");
    }

    /**
     * 주어진 출처로 작업을 실행한다. 작업 안에서 보낸 SmartThings 호출은 이 출처로 집계한다.
     */
    public static void run(final SmartThingsCallSource source, final Runnable task) {
        ScopedValue.where(SOURCE, source).run(task);
    }

    /**
     * 주어진 출처로 작업을 실행하고 결과를 반환한다.
     */
    public static <T> T call(final SmartThingsCallSource source, final Supplier<T> task) {
        return ScopedValue.where(SOURCE, source).call(task::get);
    }

    /**
     * 현재 실행 흐름에 지정된 출처를 반환한다. 지정되지 않았으면 비어 있다.
     */
    public static Optional<SmartThingsCallSource> current() {
        return SOURCE.isBound() ? Optional.of(SOURCE.get()) : Optional.empty();
    }

    /**
     * 현재 출처를 다른 스레드에서도 쓰도록 작업을 감싼다. 지정된 출처가 없으면 작업을 그대로 반환한다.
     */
    public static <T> Supplier<T> propagate(final Supplier<T> task) {
        return current().<Supplier<T>>map(source -> () -> call(source, task)).orElse(task);
    }
}
