package tw.org.ncree.teles.airms.retention;

import io.vertx.core.Future;
import io.vertx.core.VerticleBase;
import java.time.Duration;
import java.util.function.Supplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * 定時執行資料保留：啟動後 10 分鐘第一次，之後每 runEveryHours 小時（config.json）。
 * 空間保護：啟動後 1 分鐘第一次，之後每 10 分鐘。兩種工作排隊依序執行，不會同時刪檔。
 */
public final class RetentionVerticle extends VerticleBase {
  private static final Logger log = LogManager.getLogger(RetentionVerticle.class);
  private static final long FIRST_RUN_DELAY_MS = Duration.ofMinutes(10).toMillis();
  private static final long GUARD_FIRST_DELAY_MS = Duration.ofMinutes(1).toMillis();
  static final long GUARD_INTERVAL_MS = Duration.ofMinutes(10).toMillis();

  private final RetentionService service;
  private final long intervalMs;
  private long timerId = -1;
  private long guardTimerId = -1;
  private boolean stopping;
  /** 目前排隊中的最後一個工作；一定是成功的 Future（失敗已轉成成功）。 */
  private Future<Void> inFlight = Future.succeededFuture();

  public RetentionVerticle(RetentionService service, int runEveryHours) {
    this.service = service;
    this.intervalMs = Duration.ofHours(runEveryHours).toMillis();
  }

  @Override
  public Future<?> start() {
    schedule(FIRST_RUN_DELAY_MS);
    scheduleGuard(GUARD_FIRST_DELAY_MS);
    return Future.succeededFuture();
  }

  @Override
  public Future<?> stop() {
    stopping = true;
    vertx.cancelTimer(timerId);
    vertx.cancelTimer(guardTimerId);
    return inFlight.eventually(service::close);
  }

  private void schedule(long delay) {
    if (stopping) return;
    timerId = vertx.setTimer(delay, id -> enqueue(service::runOnce, "資料保留清除失敗", () -> schedule(intervalMs)));
  }

  private void scheduleGuard(long delay) {
    if (stopping) return;
    guardTimerId = vertx.setTimer(delay, id -> enqueue(service::guardSpace, "空間保護檢查失敗",
        () -> scheduleGuard(GUARD_INTERVAL_MS)));
  }

  /** 排在目前工作之後執行；失敗只記 log，之後照常排下一次。 */
  private void enqueue(Supplier<Future<?>> work, String errorText, Runnable next) {
    inFlight = inFlight
        .compose(v -> stopping ? Future.<Void>succeededFuture() : work.get().<Void>mapEmpty())
        .onFailure(e -> log.error(errorText, e))
        .recover(e -> Future.<Void>succeededFuture())
        .onComplete(v -> next.run());
  }
}
