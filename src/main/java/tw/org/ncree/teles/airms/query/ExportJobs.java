package tw.org.ncree.teles.airms.query;

import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.WorkerExecutor;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * 背景產生下載檔的工作。送出後馬上拿到工作編號，頁面每秒查詢排隊位置與進度、可以取消，完成後再取檔；
 * 每個 HTTP 請求都很短，等多久都不會因為連線閒置被中間的網路設備切斷。
 * <ul>
 *   <li>每個實例有自己的排隊（呼叫端單一執行緒的 worker，先進先出）與自己的工作清單</li>
 *   <li>工作只給建立它的登入（owner）看；同一個登入送出新的工作時，舊的自動取消</li>
 *   <li>頁面停止查詢超過 {@link #HEARTBEAT_MS} 視為已離開而取消，不讓 worker 白跑</li>
 *   <li>完成的檔案保留 {@link #FILE_KEEP_MS} 讓使用者重新下載，之後刪除；紀錄再多留 {@link #RECORD_KEEP_MS}</li>
 * </ul>
 */
public final class ExportJobs {
  private static final Logger log = LogManager.getLogger(ExportJobs.class);
  private static final SecureRandom RANDOM = new SecureRandom();

  public static final long HEARTBEAT_MS = 5 * 60_000L;
  public static final long FILE_KEEP_MS = 10 * 60_000L;
  public static final long RECORD_KEEP_MS = 10 * 60_000L;
  public static final long SWEEP_MS = 30_000L;
  public static final int MAX_QUEUED = 10;

  static final String MSG_CANCELLED = "已取消";
  static final String MSG_SUPERSEDED = "已被新的下載取代";
  static final String MSG_HEARTBEAT = "頁面停止回應超過 5 分鐘（例如鎖螢幕或切換 App），下載已取消，請重新下載";
  static final String MSG_CLOSED = "伺服器停止，下載已取消";
  static final String MSG_ERROR = "系統錯誤";

  public enum State { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

  /** 產生的結果：檔案（暫存檔）、下載時的檔名、列數、有資料的列數、讀不到月檔的月份（yyyyMM）。 */
  public record Output(Path file, String fileName, long rows, long rowsWithData, List<String> missingMonths) { }

  /** 第一次取得檔案時寫的操作紀錄：動作、對象、內容（由產生結果組成）。 */
  public record Audit(String action, String target, Function<Output, JsonObject> detail) { }

  /** 產生檔案（在 worker 執行緒上執行）。 */
  @FunctionalInterface
  public interface Task {
    Output run(ExportProgress p) throws Exception;
  }

  public static final class BusyException extends Exception {
    private static final long serialVersionUID = 1L;

    BusyException() {
      super("目前排隊的下載太多，請稍後再試");
    }
  }

  private final WorkerExecutor worker;
  private final String name;
  private final LongSupplier clock;
  private final Vertx vertx;
  private final long timerId;
  /** 依建立順序（排隊位置依此計算）。 */
  private final Map<String, Job> jobs = new LinkedHashMap<>();
  private boolean closed;

  /**
   * @param worker 執行產生檔案的 worker（單一執行緒、依序執行）
   * @param name 只用在 log
   */
  public ExportJobs(Vertx vertx, WorkerExecutor worker, String name, LongSupplier clock) {
    this.vertx = vertx;
    this.worker = worker;
    this.name = name;
    this.clock = clock;
    this.timerId = vertx.setPeriodic(SWEEP_MS, id -> sweep());
  }

  /** 建立工作並排隊；同一個 owner 進行中的工作先取消。排隊中的工作已達上限時丟 BusyException。 */
  public Job submit(String owner, String unit, Audit audit, Task task) throws BusyException {
    Job job;
    synchronized (this) {
      if (closed) throw new BusyException();
      for (Job j : jobs.values()) {
        if (j.owner.equals(owner) && j.active()) cancelLocked(j, MSG_SUPERSEDED);
      }
      long queued = jobs.values().stream().filter(j -> j.state == State.QUEUED).count();
      if (queued >= MAX_QUEUED) throw new BusyException();
      job = new Job(newId(), owner, unit, audit, clock.getAsLong());
      jobs.put(job.id, job);
    }
    log.info("下載工作 {} {} 排隊（前面 {} 個）", name, job.shortId(), job.toJson().getInteger("position"));
    worker.<Output>executeBlocking(() -> run(job, task), true).onComplete(ar -> finish(job, ar));
    return job;
  }

  /** 找 owner 自己的工作，並記下這次查詢（心跳）；不存在或不是 owner 的回傳 null。 */
  public Job find(String id, String owner) {
    synchronized (this) {
      Job j = id == null ? null : jobs.get(id);
      if (j == null || !j.owner.equals(owner)) return null;
      j.lastSeenMs = clock.getAsLong();
      return j;
    }
  }

  /** 使用者取消；不存在或不是 owner 的回傳 false。 */
  public boolean cancel(String id, String owner) {
    synchronized (this) {
      Job j = id == null ? null : jobs.get(id);
      if (j == null || !j.owner.equals(owner)) return false;
      if (j.active()) {
        cancelLocked(j, MSG_CANCELLED);
        log.info("下載工作 {} {} 使用者取消", name, j.shortId());
      }
      return true;
    }
  }

  /** 心跳逾時取消、完成檔到期刪除、移除過期紀錄（計時器每 SWEEP_MS 呼叫）。 */
  void sweep() {
    long now = clock.getAsLong();
    List<Job> expire = new ArrayList<>();
    synchronized (this) {
      for (Job j : jobs.values()) {
        if (j.active() && now - j.lastSeenMs > HEARTBEAT_MS) {
          cancelLocked(j, MSG_HEARTBEAT);
          log.info("下載工作 {} {} 頁面超過 {} 分鐘沒有查詢，取消", name, j.shortId(), HEARTBEAT_MS / 60_000);
        } else if (j.state == State.DONE && !j.fileExpired && now - j.endMs > FILE_KEEP_MS) {
          expire.add(j);
        }
      }
    }
    for (Job j : expire) {
      if (deleteFile(j.output.file())) {
        synchronized (this) {
          j.fileExpired = true;
        }
      }
    }
    synchronized (this) {
      jobs.values().removeIf(j -> j.state == State.DONE
          ? j.fileExpired && now - j.endMs > FILE_KEEP_MS + RECORD_KEEP_MS
          : !j.active() && now - j.endMs > RECORD_KEEP_MS);
    }
  }

  /** 程式停止：停計時器、取消進行中的工作、刪除完成的檔案。可重複呼叫。 */
  public Future<Void> close() {
    List<Path> files = new ArrayList<>();
    synchronized (this) {
      if (!closed) {
        closed = true;
        vertx.cancelTimer(timerId);
      }
      for (Job j : jobs.values()) {
        if (j.active()) {
          cancelLocked(j, MSG_CLOSED);
        } else if (j.state == State.DONE && !j.fileExpired) {
          files.add(j.output.file());
          j.fileExpired = true;
        }
      }
    }
    files.forEach(ExportJobs::deleteFile);
    return Future.succeededFuture();
  }

  // ---------------------------------------------------------------- 內部

  /** worker 執行緒：輪到時已取消就不做。 */
  private Output run(Job job, Task task) throws Exception {
    synchronized (this) {
      if (job.state != State.QUEUED) return null;
      job.state = State.RUNNING;
    }
    return task.run(job.progress);
  }

  private void finish(Job job, AsyncResult<Output> ar) {
    Path orphan = null;
    synchronized (this) {
      if (job.state == State.CANCELLED) {
        if (ar.succeeded() && ar.result() != null) orphan = ar.result().file();
      } else if (ar.succeeded()) {
        job.output = ar.result();
        job.state = State.DONE;
        job.endMs = clock.getAsLong();
      } else {
        Throwable e = ar.cause();
        job.state = State.FAILED;
        job.endMs = clock.getAsLong();
        job.message = e instanceof RmsExportService.InvalidRequestException ? e.getMessage() : MSG_ERROR;
      }
    }
    if (orphan != null) deleteFile(orphan);
    switch (job.state()) {
      case DONE -> log.info("下載工作 {} {} 完成：{} 列，{} 毫秒", name, job.shortId(), job.output.rows(),
          job.endMs - job.createdMs);
      case FAILED -> {
        if (ar.cause() instanceof RmsExportService.InvalidRequestException) {
          log.info("下載工作 {} {} 條件不符：{}", name, job.shortId(), ar.cause().getMessage());
        } else {
          log.error("下載工作 {} {} 失敗", name, job.shortId(), ar.cause());
        }
      }
      case CANCELLED -> {
        if (ar.failed() && !(ar.cause() instanceof CancellationException)) {
          log.warn("下載工作 {} {} 取消後結束時出錯：{}", name, job.shortId(), ar.cause().toString());
        }
      }
      default -> { }
    }
  }

  private void cancelLocked(Job j, String message) {
    j.state = State.CANCELLED;
    j.message = message;
    j.endMs = clock.getAsLong();
    j.progress.cancelled = true;
  }

  private static boolean deleteFile(Path f) {
    try {
      Files.deleteIfExists(f);
      return true;
    } catch (IOException e) {
      log.warn("刪除下載檔失敗（下一輪再試）：{} {}", f, e.toString());
      return false;
    }
  }

  private static String newId() {
    byte[] b = new byte[16];
    RANDOM.nextBytes(b);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
  }

  private static final class Progress implements ExportProgress {
    final AtomicLong done = new AtomicLong();
    volatile long total = -1;
    volatile boolean cancelled;

    @Override
    public void total(long total) {
      this.total = total;
    }

    @Override
    public void advance(long n) {
      done.addAndGet(n);
    }

    @Override
    public void checkCancelled() {
      if (cancelled) throw new CancellationException("下載已取消");
    }
  }

  /** 一個下載工作；狀態由 ExportJobs 的鎖保護。 */
  public final class Job {
    private final String id;
    private final String owner;
    private final String unit;
    private final Audit audit;
    private final long createdMs;
    private final Progress progress = new Progress();
    private State state = State.QUEUED;
    private long lastSeenMs;
    private long endMs;
    private String message;
    private Output output;
    private boolean fileExpired;
    private boolean fetched;

    private Job(String id, String owner, String unit, Audit audit, long nowMs) {
      this.id = id;
      this.owner = owner;
      this.unit = unit;
      this.audit = audit;
      this.createdMs = nowMs;
      this.lastSeenMs = nowMs;
    }

    public String id() {
      return id;
    }

    public Audit audit() {
      return audit;
    }

    public State state() {
      synchronized (ExportJobs.this) {
        return state;
      }
    }

    /** 完成（DONE）才有。 */
    public Output output() {
      synchronized (ExportJobs.this) {
        return output;
      }
    }

    /** 完成，但檔案已到期刪除。 */
    public boolean fileExpired() {
      synchronized (ExportJobs.this) {
        return fileExpired;
      }
    }

    /** 第一次呼叫回傳 true（寫操作紀錄用）。 */
    public boolean markFetched() {
      synchronized (ExportJobs.this) {
        if (fetched) return false;
        fetched = true;
        return true;
      }
    }

    /**
     * 給頁面的狀態：id、state、position（前面還有幾個排隊或執行中的工作）、done、total（未知為 -1）、unit、
     * elapsedMs（從建立起算，結束後固定）、message（失敗或取消的原因）；完成時另有 fileName、rows、rowsWithData、
     * missingMonths、expired。
     */
    public JsonObject toJson() {
      synchronized (ExportJobs.this) {
        long now = clock.getAsLong();
        JsonObject o = new JsonObject().put("id", id).put("state", state.name()).put("position", position())
            .put("done", progress.done.get()).put("total", progress.total).put("unit", unit)
            .put("elapsedMs", (active() ? now : endMs) - createdMs);
        if (message != null) o.put("message", message);
        if (state == State.DONE) {
          o.put("fileName", output.fileName()).put("rows", output.rows()).put("rowsWithData", output.rowsWithData())
              .put("missingMonths", new JsonArray(new ArrayList<Object>(output.missingMonths())))
              .put("expired", fileExpired);
        }
        return o;
      }
    }

    private boolean active() {
      return state == State.QUEUED || state == State.RUNNING;
    }

    private int position() {
      if (!active()) return 0;
      int n = 0;
      for (Job j : jobs.values()) {
        if (j == this) break;
        if (j.active()) n++;
      }
      return n;
    }

    private String shortId() {
      return id.substring(0, 6);
    }
  }
}
