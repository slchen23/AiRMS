package tw.org.ncree.teles.airms.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import tw.org.ncree.teles.airms.db.MonthlyStore;
import tw.org.ncree.teles.airms.db.Schema;
import tw.org.ncree.teles.airms.db.Series;
import tw.org.ncree.teles.airms.view.NetworkConfig;

class RmsExportServiceTest {
  private static final String TOUFEN_N = "RMS-N1-N-110-I-SN-1-北上入口-頭份";
  private static final String TOUFEN_S = "RMS-N1-S-110-I-NS-1-南下入口-頭份";

  static <T> T await(Future<T> f) throws Exception {
    try {
      return f.toCompletionStage().toCompletableFuture().get(60, TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof Exception ex) throw ex;
      throw e;
    }
  }

  static String invalid(ThrowingSupplier s) throws Exception {
    try {
      s.get();
    } catch (RmsExportService.InvalidRequestException e) {
      return e.getMessage();
    }
    throw new AssertionError("預期失敗但成功了");
  }

  interface ThrowingSupplier {
    Object get() throws Exception;
  }

  static long taipei(int y, int mo, int d, int h, int mi, int s) {
    return LocalDateTime.of(y, mo, d, h, mi, s).atZone(MonthlyStore.TAIPEI).toInstant().toEpochMilli();
  }

  static void rec(MonthlyStore store, String rawId, long t, String rate, String bos1) throws Exception {
    await(store.tx(t, c -> {
      try (PreparedStatement ps = c.prepareStatement("INSERT INTO rms_history(eq_id, feed_time_ms, "
          + String.join(", ", Schema.RMS_FIELDS) + ", received_at_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)")) {
        ps.setString(1, rawId);
        ps.setLong(2, t);
        String[] v = {"0", "", rate, "固定時制模式", "0", "0", "0", bos1, ""};
        for (int i = 0; i < v.length; i++) ps.setString(3 + i, v[i]);
        ps.setLong(12, t);
        ps.executeUpdate();
      }
      return null;
    }));
  }

  @Test
  void cellsRequestsAndLimits() throws Exception {
    Vertx vertx = Vertx.vertx();
    try {
      NetworkConfig net = NetworkConfig.load(null);
      AtomicLong now = new AtomicLong(taipei(2026, 11, 7, 15, 42, 0));
      MonthlyStore store = new MonthlyStore(vertx, Series.RMS, Files.createTempDirectory("airms-exp-a"));
      RmsExportService svc = new RmsExportService(vertx, store, null, null, net::json, Files.createTempDirectory("airms-exp-out"),
          now::get);
      List<RmsExportService.Cell> cells = svc.cells();
      assertTrue(cells.stream().noneMatch(c -> c.rampKey().equals("n1-99400-s")));       // 「外」不能選
      assertTrue(cells.stream().noneMatch(c -> c.rampKey().equals("n1-174200-n")));      // 隱藏的匝道不能選
      RmsExportService.Cell zaoqiao = cells.stream().filter(c -> c.rampKey().equals("n1-118000-n")).findFirst().get();
      assertNull(zaoqiao.rmsId());                                                       // 造橋北上：可選，沒有 RMS
      assertEquals(3, cells.stream().filter(c -> c.rampKey().equals("n3-211300-s")).count());   // 霧峰南下 3 格
      assertEquals("n3-211300-s#2", cells.stream().filter(c -> c.rampKey().equals("n3-211300-s"))
          .reduce((a, b) -> b).get().id());
      assertEquals(cells.size(), cells.stream().map(RmsExportService.Cell::id).distinct().count());

      // 依標準順序排列，不論送來的順序
      List<RmsExportService.Cell> picked = svc.resolve(List.of("n1-110400-n#0", "n1-110400-s#0"));
      assertEquals(List.of("n1-110400-s#0", "n1-110400-n#0"), picked.stream().map(RmsExportService.Cell::id).toList());
      assertTrue(invalid(() -> svc.resolve(List.of())).contains("至少"));
      assertTrue(invalid(() -> svc.resolve(List.of("n1-110400-s#0", "n1-110400-s#0"))).contains("重複"));
      assertTrue(invalid(() -> svc.resolve(List.of("n1-99400-s#0"))).contains("找不到"));

      LocalDateTime from = LocalDateTime.of(2026, 10, 7, 15, 0);
      RmsExportService.Request r = svc.request(picked, from, LocalDateTime.of(2026, 11, 7, 15, 0), 5);
      assertEquals(31 * 288 + 1, r.slots());                      // 含開始、含結束
      assertEquals(2 * (31 * 288 + 1), r.rows());
      // 結束晚於現在：只到現在為止（15:42 → 5 分鐘間隔最後一個是 15:40）
      RmsExportService.Request clamp = svc.request(picked, LocalDateTime.of(2026, 11, 7, 15, 0),
          LocalDateTime.of(2026, 11, 8, 0, 0), 5);
      assertEquals(taipei(2026, 11, 7, 15, 40, 0), clamp.toMs());
      assertEquals("airms-rms_20261107-15_20261107-15_5min.csv", RmsExportService.fileName(clamp));
      assertTrue(invalid(() -> svc.request(picked, LocalDateTime.of(2026, 11, 7, 15, 30), from, 5)).contains("整點"));
      assertTrue(invalid(() -> svc.request(picked, from, from.minusHours(1), 5)).contains("早於"));
      assertTrue(invalid(() -> svc.request(picked, LocalDateTime.of(2026, 11, 8, 0, 0),
          LocalDateTime.of(2026, 11, 8, 1, 0), 5)).contains("晚於現在"));
      assertTrue(invalid(() -> svc.request(picked, from, from, 2)).contains("1 或 5"));
      // 全部格子 1 個月、每 1 分鐘：超過 Excel 上限
      assertTrue(invalid(() -> svc.request(cells, from, LocalDateTime.of(2026, 11, 7, 15, 0), 1)).contains("Excel"));
      // 每 5 分鐘、一個月可以
      assertTrue(svc.request(cells, from, LocalDateTime.of(2026, 11, 7, 15, 0), 5).rows() <= RmsExportService.MAX_ROWS);
      await(svc.close());
      await(store.closeAll());
    } finally {
      await(vertx.close());
    }
  }

  @Test
  void writesOneRowPerCellAndTimePoint() throws Exception {
    Vertx vertx = Vertx.vertx();
    try {
      NetworkConfig net = NetworkConfig.load(null);
      MonthlyStore store = new MonthlyStore(vertx, Series.RMS, Files.createTempDirectory("airms-exp-b"));
      Path out = Files.createTempDirectory("airms-exp-out");
      RmsExportService svc = new RmsExportService(vertx, store, null, null, net::json, out,
          () -> taipei(2026, 11, 7, 15, 0, 0));
      // 跨月：10/31 23:5x～11/01 00:1x；北上的代碼在資料中用相容字「北」(U+F963)
      String rawNorth = TOUFEN_N.replace("北", "北");
      rec(store, TOUFEN_S, taipei(2026, 10, 31, 23, 54, 56), "閃黃", "=1+1");
      rec(store, TOUFEN_S, taipei(2026, 10, 31, 23, 59, 56), "紅", "請小心, \"慢行\"");
      rec(store, TOUFEN_S, taipei(2026, 11, 1, 0, 3, 56), "綠", "");
      rec(store, rawNorth, taipei(2026, 10, 31, 23, 58, 0), "閃黃", "");
      rec(store, "RMS-N1-S-999-OTHER", taipei(2026, 10, 31, 23, 59, 0), "閃黃", "");   // 沒選的不輸出
      List<RmsExportService.Cell> cells = svc.resolve(List.of("n1-110400-s#0", "n1-110400-n#0", "n1-118000-n#0"));
      RmsExportService.Request req = svc.request(cells, LocalDateTime.of(2026, 11, 1, 0, 0),
          LocalDateTime.of(2026, 11, 1, 0, 0), 1);
      assertEquals(1, req.slots());
      req = new RmsExportService.Request(cells, taipei(2026, 10, 31, 23, 55, 0), taipei(2026, 11, 1, 0, 10, 0), 5);
      RmsExportService.Result res = await(svc.export(req));
      List<String> lines = Files.readAllLines(res.file(), StandardCharsets.UTF_8);
      assertTrue(lines.get(0).startsWith("﻿時間,國道,方向,匝道,里程,RMS 設備代碼,RMS 資料時間,通訊狀態(eq_comm_status)"));
      assertTrue(lines.get(0).endsWith(",AI 儀控時制"));
      assertEquals(1 + 4 * 3, lines.size());            // 23:55、00:00、00:05、00:10 × 3 格
      assertEquals(12, res.rows());
      // 23:55：南下取 23:54:56（看板訊息開頭是 = 加單引號），北上 23:58 還沒到，造橋沒有 RMS
      assertEquals("2026/10/31 23:55,國1,南下,頭份,110K," + TOUFEN_S + ",2026/10/31 23:54:56,0,,閃黃,固定時制模式,0,0,0,'=1+1,,",
          lines.get(1));
      assertEquals("2026/10/31 23:55,國1,北上,頭份,110K," + TOUFEN_N + ",,,,,,,,,,,", lines.get(2));
      assertEquals("2026/10/31 23:55,國1,北上,造橋,118K,,,,,,,,,,,,", lines.get(3));
      // 00:00：南下 23:59:56（含逗號與引號的值加引號），北上 23:58:00（相容字也對得上）
      assertTrue(lines.get(4).contains(",2026/10/31 23:59:56,0,,紅,") && lines.get(4).contains(",\"請小心, \"\"慢行\"\"\","));
      assertTrue(lines.get(5).contains(TOUFEN_N + ",2026/10/31 23:58:00,0,,閃黃"));
      // 00:05：南下 00:03:56；北上最後一筆 23:58 已超過 5 分鐘 → 空白
      assertTrue(lines.get(7).contains(",2026/11/01 00:03:56,0,,綠,"));
      assertEquals("2026/11/01 00:05,國1,北上,頭份,110K," + TOUFEN_N + ",,,,,,,,,,,", lines.get(8));
      // 00:10：南下 00:03:56 也超過 5 分鐘 → 空白
      assertTrue(lines.get(10).endsWith(TOUFEN_S + ",,,,,,,,,,,"));
      assertEquals(4, res.rowsWithData());              // 23:55 南、00:00 南北、00:05 南
      assertFalse(lines.stream().anyMatch(l -> l.contains("OTHER")));
      Files.delete(res.file());

      // 每 1 分鐘：00:00～00:04 共 5 個時間點
      RmsExportService.Result one = await(svc.export(new RmsExportService.Request(cells.subList(0, 1),
          taipei(2026, 11, 1, 0, 0, 0), taipei(2026, 11, 1, 0, 4, 0), 1)));
      List<String> l1 = Files.readAllLines(one.file(), StandardCharsets.UTF_8);
      assertEquals(6, l1.size());
      assertTrue(l1.get(4).startsWith("2026/11/01 00:03,") && l1.get(4).contains("23:59:56"));
      assertTrue(l1.get(5).startsWith("2026/11/01 00:04,") && l1.get(5).contains("00:03:56"));
      Files.delete(one.file());

      // 開始時間落在沒有月檔的月份（例如測試機 11 月才開始收資料，預設下載範圍從 10 月開始）：照常產生，沒資料的列空白
      RmsExportService.Result early = await(svc.export(new RmsExportService.Request(cells.subList(0, 1),
          taipei(2026, 9, 30, 23, 0, 0), taipei(2026, 11, 1, 0, 5, 0), 5)));
      List<String> le = Files.readAllLines(early.file(), StandardCharsets.UTF_8);
      assertEquals(early.rows() + 1, le.size());
      assertTrue(le.get(1).startsWith("2026/09/30 23:00,") && le.get(1).endsWith(TOUFEN_S + ",,,,,,,,,,,"));
      assertTrue(le.get(le.size() - 1).startsWith("2026/11/01 00:05,") && le.get(le.size() - 1).contains("00:03:56"));
      Files.delete(early.file());
      await(svc.close());
      await(store.closeAll());
    } finally {
      await(vertx.close());
    }
  }

  @Test
  void readsDeletedMonthsFromBackupAndReportsAvailability() throws Exception {
    Vertx vertx = Vertx.vertx();
    Path data = Files.createTempDirectory("airms-exp-avail");
    Path target = Files.createTempDirectory("airms-exp-backup");
    Files.createFile(target.resolve(".airms-backup"));
    tw.org.ncree.teles.airms.db.Db core = new tw.org.ncree.teles.airms.db.Db(vertx, data.resolve("core.db"), "t-exp-core",
        tw.org.ncree.teles.airms.db.Db.Durability.NORMAL);
    try {
      NetworkConfig net = NetworkConfig.load(null);
      await(core.run(c -> {
        Schema.migrateCore(c);
        try (var st = c.createStatement()) {
          // 已備份並從 SD 卡刪除的月份：2026-09（硬碟上找不到）、2026-10（硬碟上有）
          st.execute("INSERT INTO backup_done(kind, unit, done_at_ms, files, bytes) VALUES ('db:rms','202609',0,1,1),"
              + "('db:rms','202610',0,1,1),('db:vd','202608',0,1,1)");
          // 兩次執行之間停機 30 分鐘；第一次是強制結束（沒有停止時間，以最後心跳為準）
          st.execute("INSERT INTO service_run(started_at_ms, last_heartbeat_ms, stopped_at_ms) VALUES ("
              + taipei(2026, 10, 1, 8, 0, 0) + "," + taipei(2026, 10, 20, 9, 0, 0) + ",NULL),("
              + taipei(2026, 10, 20, 9, 30, 0) + "," + taipei(2026, 11, 1, 1, 0, 0) + "," + taipei(2026, 11, 1, 1, 0, 0)
              + "),(" + taipei(2026, 11, 1, 1, 2, 0) + "," + taipei(2026, 11, 2, 0, 0, 0) + ",NULL)");
        }
        return null;
      }));
      // 外接硬碟上的 10 月 RMS 月檔（備份時的結構 db/rms/rms_202610.db）
      Files.createDirectories(target.resolve("db/rms"));
      MonthlyStore oldMonth = new MonthlyStore(vertx, Series.RMS, target.resolve("db/rms"));
      rec(oldMonth, TOUFEN_S, taipei(2026, 10, 3, 7, 0, 30), "紅", "");
      rec(oldMonth, TOUFEN_S, taipei(2026, 10, 31, 23, 59, 56), "閃黃", "");
      await(oldMonth.closeAll());
      // SD 卡上只剩 11 月
      MonthlyStore store = new MonthlyStore(vertx, Series.RMS, Files.createDirectories(data.resolve("db/rms")));
      rec(store, TOUFEN_S, taipei(2026, 11, 1, 0, 3, 56), "綠", "");
      rec(store, TOUFEN_S, taipei(2026, 11, 2, 10, 0, 0), "綠", "");
      Map<Series, MonthlyStore> stores = new java.util.EnumMap<>(Series.class);
      stores.put(Series.RMS, store);
      tw.org.ncree.teles.airms.backup.BackupService backup = new tw.org.ncree.teles.airms.backup.BackupService(vertx,
          new tw.org.ncree.teles.airms.config.AppConfig.Backup(true, target, ".airms-backup", java.time.LocalTime.of(2, 0), 30),
          data.resolve("cache/xml_raw"), core, stores, java.time.Clock.systemUTC());
      RmsExportService svc = new RmsExportService(vertx, store, backup, core, net::json,
          Files.createTempDirectory("airms-exp-out"), () -> taipei(2026, 11, 7, 12, 0, 0));

      JsonObject a = await(svc.availability());
      assertEquals(taipei(2026, 10, 3, 7, 0, 30), a.getLong("earliestMs").longValue());   // 外接硬碟上的 10 月
      assertEquals(taipei(2026, 11, 2, 10, 0, 0), a.getLong("latestMs").longValue());
      assertTrue(a.getBoolean("backupConnected"));
      assertEquals(new JsonArray().add("202610"), a.getJsonArray("backupMonths"));
      assertEquals(new JsonArray().add("202609"), a.getJsonArray("offlineMonths"));
      assertEquals(taipei(2026, 10, 1, 8, 0, 0), a.getLong("firstRunMs").longValue());
      JsonArray out = a.getJsonArray("outages");
      assertEquals(1, out.size());                                   // 11/01 01:00～01:02 只停 2 分鐘，不列
      assertEquals(taipei(2026, 10, 20, 9, 0, 0), out.getJsonObject(0).getLong("fromMs").longValue());
      assertEquals(taipei(2026, 10, 20, 9, 30, 0), out.getJsonObject(0).getLong("toMs").longValue());

      // 下載跨 10、11 月：10 月從外接硬碟讀
      List<RmsExportService.Cell> cells = svc.resolve(List.of("n1-110400-s#0"));
      RmsExportService.Request req = new RmsExportService.Request(cells, taipei(2026, 10, 31, 23, 55, 0),
          taipei(2026, 11, 1, 0, 5, 0), 5);
      RmsExportService.Result r1 = await(svc.export(req));
      List<String> l1 = Files.readAllLines(r1.file(), StandardCharsets.UTF_8);
      assertTrue(l1.get(2).startsWith("2026/11/01 00:00,") && l1.get(2).contains("2026/10/31 23:59:56,0,,閃黃"));
      assertTrue(l1.get(3).contains("2026/11/01 00:03:56,0,,綠"));
      assertEquals(List.of(), r1.missingMonths());                   // 10 月外接硬碟、11 月 SD 卡都讀得到
      Files.delete(r1.file());

      // 外接硬碟拔掉：10 月改列為「離線」，下載時 10 月的列空白
      Files.delete(target.resolve(".airms-backup"));
      JsonObject b = await(svc.availability());
      assertFalse(b.getBoolean("backupConnected"));
      assertEquals(new JsonArray().add("202609").add("202610"), b.getJsonArray("offlineMonths"));
      assertEquals(taipei(2026, 11, 1, 0, 3, 56), b.getLong("earliestMs").longValue());
      RmsExportService.Result r2 = await(svc.export(req));
      List<String> l2 = Files.readAllLines(r2.file(), StandardCharsets.UTF_8);
      assertTrue(l2.get(2).endsWith(TOUFEN_S + ",,,,,,,,,,,"));
      assertEquals(List.of("202610"), r2.missingMonths());           // 下載完成畫面會提示 10 月讀不到
      Files.delete(r2.file());

      // 9 月（有備份紀錄但硬碟上沒有）與 8 月（沒有備份紀錄，例如空間保護緊急刪除）都列為讀不到；
      // 只選到開始前的 STALE 時間所在月份不列
      RmsExportService.Request req2 = new RmsExportService.Request(cells, taipei(2026, 8, 31, 23, 0, 0),
          taipei(2026, 9, 1, 1, 0, 0), 60);
      RmsExportService.Result r3 = await(svc.export(req2));
      assertEquals(List.of("202608", "202609"), r3.missingMonths());
      Files.delete(r3.file());
      RmsExportService.Request req3 = new RmsExportService.Request(cells, taipei(2026, 11, 1, 0, 0, 0),
          taipei(2026, 11, 1, 1, 0, 0), 60);
      RmsExportService.Result r4 = await(svc.export(req3));
      assertEquals(List.of(), r4.missingMonths());                   // 往前多讀的 10/31 不算
      Files.delete(r4.file());
      await(svc.close());
      await(store.closeAll());
    } finally {
      await(core.close());
      await(vertx.close());
    }
  }

  @Test
  void csvEscaping() {
    assertEquals("", RmsExportService.csv(null));
    assertEquals("abc", RmsExportService.csv("abc"));
    assertEquals("-2", RmsExportService.csv("-2"));
    assertEquals("'-x", RmsExportService.csv("-x"));
    assertEquals("'@sum", RmsExportService.csv("@sum"));
    assertEquals("'+1", RmsExportService.csv("+1"));
    assertEquals("\"a,b\"", RmsExportService.csv("a,b"));
    assertEquals("\"'=HYPERLINK(\"\"x\"\")\"", RmsExportService.csv("=HYPERLINK(\"x\")"));
  }

  // ---------------------------------------------------------------- 背景工作：進度與取消

  /** 頭份南北、造橋北上 3 格，10/31 23:55～11/01 00:10 每 5 分鐘：12 列，其中 4 列有資料。 */
  private record Fixture(Vertx vertx, MonthlyStore store, Path out, RmsExportService svc,
                         RmsExportService.Request req) {
    void close() throws Exception {
      await(svc.close());
      await(store.closeAll());
      await(vertx.close());
    }
  }

  private static Fixture fixture() throws Exception {
    Vertx vertx = Vertx.vertx();
    NetworkConfig net = NetworkConfig.load(null);
    MonthlyStore store = new MonthlyStore(vertx, Series.RMS, Files.createTempDirectory("airms-exp-p"));
    Path out = Files.createTempDirectory("airms-exp-out");
    RmsExportService svc = new RmsExportService(vertx, store, null, null, net::json, out,
        () -> taipei(2026, 11, 7, 15, 0, 0));
    rec(store, TOUFEN_S, taipei(2026, 10, 31, 23, 54, 56), "閃黃", "");
    rec(store, TOUFEN_S, taipei(2026, 10, 31, 23, 59, 56), "紅", "");
    rec(store, TOUFEN_S, taipei(2026, 11, 1, 0, 3, 56), "綠", "");
    rec(store, TOUFEN_N, taipei(2026, 10, 31, 23, 58, 0), "閃黃", "");
    List<RmsExportService.Cell> cells = svc.resolve(List.of("n1-110400-s#0", "n1-110400-n#0", "n1-118000-n#0"));
    RmsExportService.Request req = new RmsExportService.Request(cells, taipei(2026, 10, 31, 23, 55, 0),
        taipei(2026, 11, 1, 0, 10, 0), 5);
    return new Fixture(vertx, store, out, svc, req);
  }

  private static boolean noPartFiles(Path dir) throws Exception {
    try (var s = Files.list(dir)) {
      return s.noneMatch(f -> f.getFileName().toString().endsWith(".part"));
    }
  }

  @Test
  void writeReportsProgress() throws Exception {
    Fixture fx = fixture();
    try {
      TestProgress tp = new TestProgress();
      RmsExportService.Result r = fx.svc().write(fx.req(), tp);
      assertEquals(12, r.rows());
      assertEquals(12, tp.total);
      assertEquals(12, tp.done);
      assertTrue(tp.checks >= 4, "每個時間點都要檢查取消");
      Files.delete(r.file());
    } finally {
      fx.close();
    }
  }

  @Test
  void writeStopsWhenCancelledAndDeletesTempFile() throws Exception {
    Fixture fx = fixture();
    try {
      assertThrows(CancellationException.class, () -> fx.svc().write(fx.req(), TestProgress.cancelling(2)));
      assertTrue(noPartFiles(fx.out()), "取消後不能留下暫存檔");
    } finally {
      fx.close();
    }
  }

  @Test
  void startExportRunsInBackground() throws Exception {
    Fixture fx = fixture();
    try {
      ExportJobs.Audit audit = new ExportJobs.Audit("DATA_DOWNLOAD", "RMS",
          out -> new JsonObject().put("rows", out.rows()));
      ExportJobs.Job job = fx.svc().startExport("s1", fx.req(), audit);
      long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      while (job.state() != ExportJobs.State.DONE) {
        assertTrue(System.nanoTime() < end, "等不到完成，目前 " + job.state());
        Thread.sleep(10);
      }
      ExportJobs.Output out = job.output();
      assertEquals(RmsExportService.fileName(fx.req()), out.fileName());
      assertEquals(12, out.rows());
      assertEquals(4, out.rowsWithData());
      assertEquals(13, Files.readAllLines(out.file(), StandardCharsets.UTF_8).size());
      assertEquals(12, job.audit().detail().apply(out).getLong("rows"));
      assertEquals("列", job.toJson().getString("unit"));
      assertEquals(12, job.toJson().getLong("total"));
      assertEquals(12, job.toJson().getLong("done"));
      assertTrue(fx.svc().jobs().find(job.id(), "s1") != null);
    } finally {
      fx.close();
    }
  }
}
