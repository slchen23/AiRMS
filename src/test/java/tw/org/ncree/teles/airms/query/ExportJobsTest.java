package tw.org.ncree.teles.airms.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static tw.org.ncree.teles.airms.query.RmsExportServiceTest.await;

import io.vertx.core.Vertx;
import io.vertx.core.WorkerExecutor;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tw.org.ncree.teles.airms.query.ExportJobs.State;

class ExportJobsTest {
  private static final ExportJobs.Audit AUDIT = new ExportJobs.Audit("DATA_DOWNLOAD", "RMS",
      out -> new JsonObject().put("rows", out.rows()));

  private final AtomicLong now = new AtomicLong(1_000_000L);
  private Vertx vertx;
  private WorkerExecutor worker;
  private ExportJobs jobs;
  private Path dir;

  @BeforeEach
  void setUp() throws Exception {
    vertx = Vertx.vertx();
    worker = vertx.createSharedWorkerExecutor("test-jobs", 1);
    jobs = new ExportJobs(vertx, worker, "test", now::get);
    dir = Files.createTempDirectory("airms-jobs");
  }

  @AfterEach
  void tearDown() throws Exception {
    await(jobs.close());
    await(worker.close());
    await(vertx.close());
  }

  /** 卡住直到 release；期間每 10 ms 檢查取消；放行後寫一個檔並回傳。 */
  private static final class Gate implements ExportJobs.Task {
    final CountDownLatch started = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final AtomicBoolean ran = new AtomicBoolean();
    final Path file;

    Gate(Path file) {
      this.file = file;
    }

    @Override
    public ExportJobs.Output run(ExportProgress p) throws Exception {
      ran.set(true);
      started.countDown();
      while (!release.await(10, TimeUnit.MILLISECONDS)) p.checkCancelled();
      return output(file);
    }

    void awaitStarted() throws InterruptedException {
      assertTrue(started.await(10, TimeUnit.SECONDS), "工作沒有開始");
    }
  }

  private static ExportJobs.Output output(Path file) throws IOException {
    Files.writeString(file, "x");
    return new ExportJobs.Output(file, "a.csv", 1, 1, List.of());
  }

  private Gate gate(String name) {
    return new Gate(dir.resolve(name));
  }

  private static void awaitTrue(BooleanSupplier cond, String what) throws InterruptedException {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > end) throw new AssertionError("等不到：" + what);
      Thread.sleep(10);
    }
  }

  private static void awaitState(ExportJobs.Job job, State state) throws InterruptedException {
    awaitTrue(() -> job.state() == state, "狀態 " + state + "（目前 " + job.state() + "）");
  }

  private static int pos(ExportJobs.Job job) {
    return job.toJson().getInteger("position");
  }

  private static String msg(ExportJobs.Job job) {
    return job.toJson().getString("message");
  }

  @Test
  void runsJobAndReportsProgress() throws Exception {
    Path f = dir.resolve("a.part");
    ExportJobs.Job job = jobs.submit("a", "列", AUDIT, p -> {
      p.total(10);
      p.advance(4);
      Files.writeString(f, "x");
      return new ExportJobs.Output(f, "a.csv", 4, 3, List.of("202610"));
    });
    assertTrue(job.id().length() >= 22, "工作編號太短：" + job.id());
    awaitState(job, State.DONE);
    JsonObject j = jobs.find(job.id(), "a").toJson();
    assertEquals(job.id(), j.getString("id"));
    assertEquals("DONE", j.getString("state"));
    assertEquals(0, j.getInteger("position"));
    assertEquals(4, j.getLong("done"));
    assertEquals(10, j.getLong("total"));
    assertEquals("列", j.getString("unit"));
    assertEquals("a.csv", j.getString("fileName"));
    assertEquals(4, j.getLong("rows"));
    assertEquals(3, j.getLong("rowsWithData"));
    assertEquals(new JsonArray().add("202610"), j.getJsonArray("missingMonths"));
    assertFalse(j.getBoolean("expired"));
    assertNull(j.getString("message"));
    assertEquals(f, job.output().file());
    assertEquals(4, job.audit().detail().apply(job.output()).getLong("rows"));
  }

  @Test
  void totalIsMinusOneUntilKnownAndElapsedFreezesAtEnd() throws Exception {
    Path f = dir.resolve("b.part");
    CountDownLatch advanced = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExportJobs.Job job = jobs.submit("a", "期", AUDIT, p -> {
      p.advance(5);
      advanced.countDown();
      assertTrue(release.await(10, TimeUnit.SECONDS));
      return output(f);
    });
    assertTrue(advanced.await(10, TimeUnit.SECONDS));
    now.addAndGet(2500);
    JsonObject j = job.toJson();
    assertEquals("RUNNING", j.getString("state"));
    assertEquals(-1, j.getLong("total"));
    assertEquals(5, j.getLong("done"));
    assertEquals("期", j.getString("unit"));
    assertEquals(2500, j.getLong("elapsedMs"));
    release.countDown();
    awaitState(job, State.DONE);
    now.addAndGet(1000);
    assertEquals(2500, job.toJson().getLong("elapsedMs"));
  }

  @Test
  void queuePositionCountsEarlierActiveJobs() throws Exception {
    Gate a = gate("a");
    ExportJobs.Job ja = jobs.submit("a", "列", AUDIT, a);
    a.awaitStarted();
    Gate b = gate("b");
    ExportJobs.Job jb = jobs.submit("b", "列", AUDIT, b);
    Gate c = gate("c");
    ExportJobs.Job jc = jobs.submit("c", "列", AUDIT, c);
    assertEquals(0, pos(ja));
    assertEquals(1, pos(jb));
    assertEquals(2, pos(jc));
    assertTrue(jobs.cancel(jb.id(), "b"));
    assertEquals(0, pos(jb));
    assertEquals(1, pos(jc));
    a.release.countDown();
    c.release.countDown();
    awaitState(jc, State.DONE);
    assertEquals(State.DONE, ja.state());
    assertFalse(b.ran.get(), "已取消的排隊工作不應執行");
  }

  @Test
  void cancelRunningJobStopsAtCheckpoint() throws Exception {
    Gate a = gate("a");
    ExportJobs.Job ja = jobs.submit("a", "列", AUDIT, a);
    a.awaitStarted();
    assertTrue(jobs.cancel(ja.id(), "a"));
    assertEquals(State.CANCELLED, ja.state());
    assertEquals("已取消", msg(ja));
    // 執行中的工作在檢查點停下，worker 才能接著做下一個
    Gate d = gate("d");
    ExportJobs.Job jd = jobs.submit("d", "列", AUDIT, d);
    d.release.countDown();
    awaitState(jd, State.DONE);
    assertEquals(State.CANCELLED, ja.state());
  }

  @Test
  void cancelJustAsTaskFinishesDeletesFile() throws Exception {
    Path f = dir.resolve("race.part");
    CountDownLatch written = new CountDownLatch(1);
    CountDownLatch proceed = new CountDownLatch(1);
    ExportJobs.Job job = jobs.submit("a", "列", AUDIT, p -> {
      Files.writeString(f, "x");
      written.countDown();
      assertTrue(proceed.await(10, TimeUnit.SECONDS));
      return new ExportJobs.Output(f, "a.csv", 1, 1, List.of());
    });
    assertTrue(written.await(10, TimeUnit.SECONDS));
    assertTrue(jobs.cancel(job.id(), "a"));
    proceed.countDown();
    awaitTrue(() -> !Files.exists(f), "取消後刪除剛寫好的檔");
    assertEquals(State.CANCELLED, job.state());
    assertEquals("已取消", msg(job));
  }

  @Test
  void sameOwnerSupersedesOlderJob() throws Exception {
    Gate a = gate("a");
    ExportJobs.Job ja = jobs.submit("s1", "列", AUDIT, a);
    a.awaitStarted();
    Gate x = gate("x");
    ExportJobs.Job jx = jobs.submit("s2", "列", AUDIT, x);
    Gate b = gate("b");
    ExportJobs.Job jb = jobs.submit("s1", "列", AUDIT, b);
    assertEquals(State.CANCELLED, ja.state());
    assertEquals("已被新的下載取代", msg(ja));
    assertNotEquals(State.CANCELLED, jx.state());
    assertEquals(State.QUEUED, jb.state());
    x.release.countDown();
    b.release.countDown();
    awaitState(jb, State.DONE);
    assertEquals(State.DONE, jx.state());
  }

  @Test
  void othersCannotSeeOrCancel() throws Exception {
    Gate a = gate("a");
    ExportJobs.Job ja = jobs.submit("a", "列", AUDIT, a);
    assertNull(jobs.find(ja.id(), "other"));
    assertFalse(jobs.cancel(ja.id(), "other"));
    assertNull(jobs.find("no-such-job", "a"));
    assertNotEquals(State.CANCELLED, ja.state());
    a.release.countDown();
    awaitState(ja, State.DONE);
  }

  @Test
  void heartbeatTimeoutCancels() throws Exception {
    Gate a = gate("a");
    ExportJobs.Job ja = jobs.submit("a", "列", AUDIT, a);
    a.awaitStarted();
    now.addAndGet(ExportJobs.HEARTBEAT_MS - 1);
    jobs.sweep();
    assertEquals(State.RUNNING, ja.state());
    jobs.find(ja.id(), "a");                       // 頁面查詢＝心跳
    now.addAndGet(ExportJobs.HEARTBEAT_MS - 1);
    jobs.sweep();
    assertEquals(State.RUNNING, ja.state());
    now.addAndGet(2);
    jobs.sweep();
    assertEquals(State.CANCELLED, ja.state());
    assertEquals("頁面停止回應超過 5 分鐘（例如鎖螢幕或切換 App），下載已取消，請重新下載", msg(ja));
  }

  @Test
  void doneFileExpiresThenRecordRemoved() throws Exception {
    Gate a = gate("a");
    ExportJobs.Job ja = jobs.submit("a", "列", AUDIT, a);
    a.release.countDown();
    awaitState(ja, State.DONE);
    assertTrue(Files.exists(a.file));
    now.addAndGet(ExportJobs.FILE_KEEP_MS);
    jobs.sweep();
    assertTrue(Files.exists(a.file), "還沒到期");
    now.addAndGet(1);
    jobs.sweep();
    assertFalse(Files.exists(a.file));
    assertTrue(ja.fileExpired());
    assertTrue(jobs.find(ja.id(), "a").toJson().getBoolean("expired"));
    now.addAndGet(ExportJobs.RECORD_KEEP_MS + 1);
    jobs.sweep();
    assertNull(jobs.find(ja.id(), "a"));
  }

  @Test
  void cancelledRecordRemovedAfterKeepTime() throws Exception {
    Gate a = gate("a");
    ExportJobs.Job ja = jobs.submit("a", "列", AUDIT, a);
    assertTrue(jobs.cancel(ja.id(), "a"));
    now.addAndGet(ExportJobs.RECORD_KEEP_MS);
    jobs.sweep();
    assertEquals("已取消", msg(jobs.find(ja.id(), "a")));
    now.addAndGet(1);
    jobs.sweep();
    assertNull(jobs.find(ja.id(), "a"));
  }

  @Test
  void expiredFileDeleteFailureRetriesNextSweep() throws Exception {
    Path d = dir.resolve("busy");
    Path inner = d.resolve("inner");
    ExportJobs.Job job = jobs.submit("a", "列", AUDIT, p -> {
      Files.createDirectories(d);
      Files.writeString(inner, "x");
      return new ExportJobs.Output(d, "a.csv", 1, 1, List.of());
    });
    awaitState(job, State.DONE);
    now.addAndGet(ExportJobs.FILE_KEEP_MS + 1);
    jobs.sweep();                                  // 刪不掉（資料夾不是空的）：不丟例外，下一輪再試
    assertFalse(job.fileExpired());
    assertTrue(Files.exists(d));
    Files.delete(inner);
    jobs.sweep();
    assertTrue(job.fileExpired());
    assertFalse(Files.exists(d));
  }

  @Test
  void queueLimitRejectsWhenTenQueued() throws Exception {
    Gate r = gate("r");
    jobs.submit("r", "列", AUDIT, r);
    r.awaitStarted();
    for (int i = 0; i < ExportJobs.MAX_QUEUED; i++) jobs.submit("q" + i, "列", AUDIT, gate("q" + i));
    ExportJobs.BusyException e = assertThrows(ExportJobs.BusyException.class,
        () -> jobs.submit("z", "列", AUDIT, gate("z")));
    assertEquals("目前排隊的下載太多，請稍後再試", e.getMessage());
  }

  @Test
  void failedJobShowsReason() throws Exception {
    ExportJobs.Job invalid = jobs.submit("a", "列", AUDIT, p -> {
      throw new RmsExportService.InvalidRequestException("共約 12 列，超過上限");
    });
    awaitState(invalid, State.FAILED);
    assertEquals("共約 12 列，超過上限", msg(invalid));
    ExportJobs.Job broken = jobs.submit("b", "列", AUDIT, p -> {
      throw new IOException("disk");
    });
    awaitState(broken, State.FAILED);
    assertEquals("系統錯誤", msg(broken));
  }

  @Test
  void markFetchedOnlyOnce() throws Exception {
    Gate a = gate("a");
    ExportJobs.Job ja = jobs.submit("a", "列", AUDIT, a);
    a.release.countDown();
    awaitState(ja, State.DONE);
    assertTrue(ja.markFetched());
    assertFalse(ja.markFetched());
  }

  @Test
  void closeCancelsActiveAndDeletesDoneFiles() throws Exception {
    Gate done = gate("done");
    ExportJobs.Job jd = jobs.submit("a", "列", AUDIT, done);
    done.release.countDown();
    awaitState(jd, State.DONE);
    Gate running = gate("running");
    ExportJobs.Job jr = jobs.submit("b", "列", AUDIT, running);
    running.awaitStarted();
    await(jobs.close());
    assertFalse(Files.exists(done.file));
    assertEquals(State.CANCELLED, jr.state());
    assertEquals("伺服器停止，下載已取消", msg(jr));
  }
}
