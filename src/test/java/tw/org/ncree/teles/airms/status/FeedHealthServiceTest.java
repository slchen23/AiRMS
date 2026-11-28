package tw.org.ncree.teles.airms.status;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import tw.org.ncree.teles.airms.config.AppConfig;
import tw.org.ncree.teles.airms.db.Db;
import tw.org.ncree.teles.airms.db.MonthlyStore;
import tw.org.ncree.teles.airms.db.Schema;
import tw.org.ncree.teles.airms.db.Series;
import tw.org.ncree.teles.airms.feed.FeedKind;
import tw.org.ncree.teles.airms.settings.SettingsService;

class FeedHealthServiceTest {

  static <T> T await(Future<T> f) throws Exception {
    try {
      return f.toCompletionStage().toCompletableFuture().get(60, TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof Exception ex) throw ex;
      throw e;
    }
  }

  static long t(int h, int mi, int s) {
    return ZonedDateTime.of(2026, 11, 10, h, mi, s, 0, MonthlyStore.TAIPEI).toInstant().toEpochMilli();
  }

  /** 一次抓取：開始時間、結果、檔頭時間（null 表示沒有）、錯誤。 */
  private record A(long start, String outcome, Long feed, String error) { }

  @Test
  void findsDowntimeFailuresRejectionsStaleDisabledAndMissingRecords() throws Exception {
    Vertx vertx = Vertx.vertx();
    Path data = Files.createTempDirectory("airms-fh");
    Db core = new Db(vertx, data.resolve("core.db"), "t-core-fh", Db.Durability.NORMAL);
    MonthlyStore feedlog = new MonthlyStore(vertx, Series.FEEDLOG, Files.createDirectories(data.resolve("feedlog")));
    try {
      await(core.run(c -> {
        Schema.migrateCore(c);
        try (var st = c.createStatement()) {
          // 00:00～03:00 執行（強制結束，沒有停止時間，以最後心跳為準）、停機 30 分鐘、03:30 起執行到現在
          st.execute("INSERT INTO service_run(started_at_ms, last_heartbeat_ms, stopped_at_ms) VALUES ("
              + t(0, 0, 0) + "," + t(3, 0, 0) + ",NULL),(" + t(3, 30, 0) + "," + t(11, 59, 0) + ",NULL)");
          // 09:00 停用 RMS、09:30 再啟用
          st.execute("INSERT INTO audit_log(at_ms, actor, action, target, detail_json, ip) VALUES ("
              + t(9, 0, 0) + ",'admin','SETTING_UPDATE','feeds.rms.enabled','{\"from\":true,\"to\":false}','x'),("
              + t(9, 30, 0) + ",'admin','SETTING_UPDATE','feeds.rms.enabled','{\"from\":false,\"to\":true}','x')");
        }
        return null;
      }));
      AppConfig config = AppConfig.parse(new JsonObject(Files.readString(Path.of("config.example.json"),
          StandardCharsets.UTF_8)));
      SettingsService settings = new SettingsService(core, config);
      await(settings.load());

      List<A> rms = new ArrayList<>();
      for (long m = t(0, 0, 0); m < t(12, 0, 0); m += 60_000) {
        if (m >= t(3, 0, 0) && m < t(3, 30, 0)) continue;              // 停機
        if (m >= t(9, 0, 0) && m < t(9, 30, 0)) continue;              // 停用
        if (m >= t(10, 0, 0) && m < t(10, 15, 0)) continue;            // 沒有抓取紀錄
        if (m >= t(5, 0, 0) && m < t(5, 10, 0)) {
          rms.add(new A(m, "FETCH_FAILED", null, "Failed to resolve 'tisv'"));
        } else if (m == t(6, 0, 0)) {
          rms.add(new A(m, "REJECTED", null, "XML 格式錯誤"));
        } else if (m > t(7, 0, 0) && m < t(7, 20, 0)) {
          rms.add(new A(m, "UNCHANGED", null, null));                  // 來源停住：檔頭時間停在 06:59:40
        } else {
          rms.add(new A(m, "OK", m - 20_000, null));
        }
      }
      await(feedlog.tx(t(1, 0, 0), c -> {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO feed_attempt(source, started_at_ms, finished_at_ms, "
            + "http_status, outcome, error, feed_time_ms) VALUES ('rms',?,?,200,?,?,?)")) {
          for (A a : rms) {
            ps.setLong(1, a.start());
            ps.setLong(2, a.start() + 2_000);
            ps.setString(3, a.outcome());
            ps.setString(4, a.error());
            if (a.feed() == null) ps.setNull(5, java.sql.Types.INTEGER);
            else ps.setLong(5, a.feed());
            ps.addBatch();
          }
          ps.executeBatch();
        }
        return null;
      }));

      long now = t(12, 0, 0);
      FeedHealthService svc = new FeedHealthService(vertx, core, feedlog, null, settings, () -> new JsonObject(), true,
          () -> now);
      JsonObject r = await(svc.report(t(0, 0, 0), t(12, 0, 0)));
      assertEquals(600_000L, r.getLong("bucketMs").longValue());

      List<String> rmsInc = new ArrayList<>();
      for (Object o : r.getJsonArray("incidents")) {
        JsonObject i = (JsonObject) o;
        if (i.getString("source").equals("system")) {
          assertEquals("DOWN", i.getString("type"));
          assertEquals(t(3, 0, 0), i.getLong("fromMs").longValue());
          assertEquals(t(3, 30, 0), i.getLong("toMs").longValue());
          assertEquals(false, i.getBoolean("ongoing"));
        }
        if (i.getString("source").equals("rms")) rmsInc.add(i.getString("type") + "@" + hhmm(i.getLong("fromMs")));
      }
      // 新的在前
      assertEquals(List.of("NO_RECORD@09:59", "DISABLED@08:59", "STALE@07:04", "REJECTED@06:00", "FAIL@05:00"), rmsInc);
      JsonObject fail = find(r.getJsonArray("incidents"), "FAIL");
      assertEquals(10, fail.getInteger("count"));
      assertEquals(t(5, 10, 0), fail.getLong("toMs").longValue());
      assertTrue(fail.getString("reason").contains("Failed to resolve"));
      assertEquals(t(7, 20, 0), find(r.getJsonArray("incidents"), "STALE").getLong("toMs").longValue());

      // 時間軸（每格 10 分鐘）
      JsonArray sys = r.getJsonObject("timeline").getJsonArray("system");
      JsonArray cells = r.getJsonObject("timeline").getJsonArray("rms");
      assertEquals(72, cells.size());
      assertEquals("down", sys.getString(18));                            // 03:00
      assertEquals("down", cells.getJsonObject(18).getString("s"));
      assertEquals("fail", cells.getJsonObject(30).getString("s"));       // 05:00
      assertEquals("warn", cells.getJsonObject(36).getString("s"));       // 06:00 拒收一次
      assertEquals("stale", cells.getJsonObject(43).getString("s"));      // 07:10
      assertEquals("disabled", cells.getJsonObject(55).getString("s"));   // 09:10
      assertEquals("none", cells.getJsonObject(60).getString("s"));      // 10:00
      assertEquals("ok", cells.getJsonObject(66).getString("s"));        // 11:00
      assertEquals(10, cells.getJsonObject(66).getInteger("OK").intValue());
      // VD 整段沒有抓取紀錄
      assertEquals("down", r.getJsonObject("timeline").getJsonArray("vd").getJsonObject(18).getString("s"));
      assertEquals("none", r.getJsonObject("timeline").getJsonArray("vd").getJsonObject(0).getString("s"));
      for (Object o : r.getJsonArray("days")) {
        double p = ((JsonObject) o).getDouble("freshPct");
        assertTrue(p >= 0 && p <= 100, "freshPct " + p);
      }

      // 每日統計：有資料時間比例
      JsonObject day = null;
      for (Object o : r.getJsonArray("days")) if (((JsonObject) o).getString("source").equals("rms")) day = (JsonObject) o;
      assertEquals("2026-11-10", day.getString("date"));
      assertEquals(rms.size(), day.getInteger("attempts").intValue());
      assertEquals(1, day.getInteger("REJECTED").intValue());
      double fresh = day.getDouble("freshPct");
      assertTrue(fresh > 80 && fresh < 90, "freshPct " + fresh);

      // RMS 下載頁：10 分鐘以上的來源中斷（不含停機、拒收 1 分鐘）
      List<FeedHealthService.Gap> gaps = await(svc.sourceGaps(FeedKind.RMS, 24 * 3_600_000L, 10 * 60_000L));
      assertEquals(List.of("沒有抓取紀錄", "來源停用", "來源沒更新", "抓取失敗"), gaps.stream().map(FeedHealthService.Gap::label).toList());

      // 首頁：最近 24 小時
      JsonObject sum = await(svc.summary24h());
      assertEquals(5, sum.getJsonObject("rms").getInteger("count").intValue());
      assertEquals(1, sum.getJsonObject("system").getInteger("count").intValue());
      await(feedlog.closeAll());
    } finally {
      await(vertx.close());
    }
  }

  /** 停機前最後幾次抓取失敗、重新啟動後成功：失敗只算到停機前，不把停機的時間算成抓取失敗；整段在未來的查詢不出錯。 */
  @Test
  void failuresStopAtDowntimeAndFutureRangeIsEmpty() throws Exception {
    Vertx vertx = Vertx.vertx();
    Path data = Files.createTempDirectory("airms-fh2");
    Db core = new Db(vertx, data.resolve("core.db"), "t-core-fh2", Db.Durability.NORMAL);
    MonthlyStore feedlog = new MonthlyStore(vertx, Series.FEEDLOG, Files.createDirectories(data.resolve("feedlog")));
    try {
      await(core.run(c -> {
        Schema.migrateCore(c);
        try (var st = c.createStatement()) {
          st.execute("INSERT INTO service_run(started_at_ms, last_heartbeat_ms, stopped_at_ms) VALUES ("
              + t(0, 0, 0) + "," + t(3, 0, 0) + "," + t(3, 0, 0) + "),(" + t(3, 30, 0) + "," + t(11, 59, 0) + ",NULL)");
        }
        return null;
      }));
      SettingsService settings = new SettingsService(core, AppConfig.parse(new JsonObject(
          Files.readString(Path.of("config.example.json"), StandardCharsets.UTF_8))));
      await(settings.load());
      await(feedlog.tx(t(1, 0, 0), c -> {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO feed_attempt(source, started_at_ms, finished_at_ms, "
            + "http_status, outcome, error, feed_time_ms) VALUES ('rms',?,?,NULL,?,?,?)")) {
          for (long m = t(0, 0, 0); m < t(12, 0, 0); m += 60_000) {
            if (m >= t(3, 0, 0) && m < t(3, 30, 0)) continue;
            boolean failed = m == t(2, 58, 0) || m == t(2, 59, 0);
            ps.setLong(1, m);
            ps.setLong(2, m + 2_000);
            ps.setString(3, failed ? "FETCH_FAILED" : "OK");
            ps.setString(4, failed ? "Failed to resolve 'tisv'" : null);
            if (failed) ps.setNull(5, java.sql.Types.INTEGER);
            else ps.setLong(5, m - 20_000);
            ps.addBatch();
          }
          ps.executeBatch();
        }
        return null;
      }));
      long now = t(12, 0, 0);
      FeedHealthService svc = new FeedHealthService(vertx, core, feedlog, null, settings, () -> new JsonObject(), true,
          () -> now);
      JsonObject r = await(svc.report(t(0, 0, 0), t(12, 0, 0)));
      JsonObject fail = find(r.getJsonArray("incidents"), "FAIL");
      assertEquals(t(2, 58, 0), fail.getLong("fromMs").longValue());
      assertEquals(t(2, 59, 2), fail.getLong("toMs").longValue());       // 停機前最後一次抓取結束，不是 03:30
      assertEquals(2, fail.getInteger("count").intValue());
      assertEquals(false, fail.getBoolean("ongoing"));
      JsonObject down = find(r.getJsonArray("incidents"), "DOWN");
      assertEquals(t(3, 0, 0), down.getLong("fromMs").longValue());
      int rmsIncidents = 0;
      for (Object o : r.getJsonArray("incidents")) if (((JsonObject) o).getString("source").equals("rms")) rmsIncidents++;
      assertEquals(1, rmsIncidents);

      // 分析模式（執行紀錄是複製過來的，最後心跳 11:59）：之後的時間標為不明，不算停機
      FeedHealthService analysis = new FeedHealthService(vertx, core, feedlog, null, settings, () -> new JsonObject(),
          false, () -> t(18, 0, 0));
      JsonObject later = await(analysis.report(t(0, 0, 0), t(18, 0, 0)));
      int downs = 0;
      for (Object o : later.getJsonArray("incidents")) if (((JsonObject) o).getString("type").equals("DOWN")) downs++;
      assertEquals(1, downs);                                             // 只有 03:00～03:30
      JsonArray cells = later.getJsonObject("timeline").getJsonArray("rms");
      assertEquals("unknown", cells.getJsonObject(cells.size() - 1).getString("s"));
      assertEquals("ok", cells.getJsonObject(10).getString("s"));

      // 整段在未來：不出錯，格子都是 future、沒有中斷
      JsonObject future = await(svc.report(t(13, 0, 0), t(14, 0, 0)));
      assertEquals(0, future.getJsonArray("incidents").size());
      assertEquals("future", future.getJsonObject("timeline").getJsonArray("rms").getJsonObject(0).getString("s"));
      assertEquals(0, future.getJsonArray("days").size());
      await(feedlog.closeAll());
    } finally {
      await(vertx.close());
    }
  }

  private static JsonObject find(JsonArray arr, String type) {
    for (Object o : arr) if (((JsonObject) o).getString("type").equals(type)) return (JsonObject) o;
    throw new AssertionError("找不到 " + type);
  }

  private static String hhmm(long ms) {
    return java.time.Instant.ofEpochMilli(ms).atZone(MonthlyStore.TAIPEI)
        .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
  }

  @Test
  void spanHelpers() {
    assertEquals(600_000L, FeedHealthService.bucketMs(24 * 3_600_000L));
    assertEquals(3_600_000L, FeedHealthService.bucketMs(7 * 24 * 3_600_000L));
    assertEquals(21_600_000L, FeedHealthService.bucketMs(31L * 24 * 3_600_000L));
  }
}
