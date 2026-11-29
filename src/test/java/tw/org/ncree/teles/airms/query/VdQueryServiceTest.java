package tw.org.ncree.teles.airms.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static tw.org.ncree.teles.airms.query.RmsExportServiceTest.await;
import static tw.org.ncree.teles.airms.query.RmsExportServiceTest.invalid;
import static tw.org.ncree.teles.airms.query.RmsExportServiceTest.taipei;

import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;
import tw.org.ncree.teles.airms.db.MonthlyStore;
import tw.org.ncree.teles.airms.db.Schema;
import tw.org.ncree.teles.airms.db.Series;
import tw.org.ncree.teles.airms.view.NetworkConfig;

class VdQueryServiceTest {
  private static final String A = "VD-N1-S-109.250-M-LOOP";
  private static final String B = "VD-N1-N-110.000-I-EN-1-北上入口";
  private static int sha = 0;

  /** 一條車道的樣本：車道代碼、is_data_valid、車道平均速度。 */
  private record L(String ref, String valid, int speed) { }

  private record D(String eqId, String comm, L... lanes) { }

  /** 寫入一期 VD 資料（直接寫月檔，模擬抓取的結果）。 */
  private static void snap(MonthlyStore store, long feedMs, long receivedMs, D... devices) throws Exception {
    await(store.tx(feedMs, c -> {
      long snapId;
      int laneCount = 0;
      for (D d : devices) laneCount += d.lanes().length;
      try (PreparedStatement ps = c.prepareStatement("INSERT INTO vd_snapshot(feed_time_raw, feed_time_ms, "
          + "control_center_id, file_name, received_at_ms, raw_sha256, device_count, lane_count, rows_bad) "
          + "VALUES (?,?,?,?,?,?,?,?,0) RETURNING snapshot_id")) {
        ps.setString(1, "raw");
        ps.setLong(2, feedMs);
        ps.setString(3, "20");
        ps.setString(4, "30_5min_vd_data.xml");
        ps.setLong(5, receivedMs);
        ps.setString(6, "sha" + (sha++));
        ps.setInt(7, devices.length);
        ps.setInt(8, laneCount);
        try (ResultSet rs = ps.executeQuery()) {
          rs.next();
          snapId = rs.getLong(1);
        }
      }
      for (D d : devices) {
        long dev = id(c, "INSERT OR IGNORE INTO vd_device(eq_id, first_seen_ms) VALUES (?, ?)",
            "SELECT device_id FROM vd_device WHERE eq_id = ?", d.eqId(), feedMs);
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO vd_device_sample(snapshot_id, device_id, "
            + "eq_comm_status, lanes, congestion_level) VALUES (?,?,?,?,?)")) {
          ps.setLong(1, snapId);
          ps.setLong(2, dev);
          ps.setString(3, d.comm());
          ps.setString(4, String.valueOf(d.lanes().length));
          ps.setString(5, "1");
          ps.executeUpdate();
        }
        for (L l : d.lanes()) {
          long lane;
          try (PreparedStatement ps = c.prepareStatement(
              "INSERT OR IGNORE INTO vd_lane(device_id, lane_ref, first_seen_ms) VALUES (?,?,?)")) {
            ps.setLong(1, dev);
            ps.setString(2, l.ref());
            ps.setLong(3, feedMs);
            ps.executeUpdate();
          }
          try (PreparedStatement ps = c.prepareStatement(
              "SELECT lane_key FROM vd_lane WHERE device_id = ? AND lane_ref = ?")) {
            ps.setLong(1, dev);
            ps.setString(2, l.ref());
            try (ResultSet rs = ps.executeQuery()) {
              rs.next();
              lane = rs.getLong(1);
            }
          }
          List<String> cols = Schema.VD_LANE_FIELDS;
          try (PreparedStatement ps = c.prepareStatement("INSERT INTO vd_lane_sample(snapshot_id, lane_key, is_data_valid, "
              + String.join(", ", cols) + ") VALUES (?,?,?" + ",?".repeat(cols.size()) + ")")) {
            ps.setLong(1, snapId);
            ps.setLong(2, lane);
            ps.setString(3, l.valid());
            for (int i = 0; i < cols.size(); i++) {
              ps.setInt(4 + i, "1".equals(l.valid()) ? (cols.get(i).equals("lane_average_car_speed") ? l.speed() : 1) : -2);
            }
            ps.executeUpdate();
          }
        }
      }
      return null;
    }));
  }

  private static long id(Connection c, String insert, String select, String eqId, long t) throws Exception {
    try (PreparedStatement ps = c.prepareStatement(insert)) {
      ps.setString(1, eqId);
      ps.setLong(2, t);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = c.prepareStatement(select)) {
      ps.setString(1, eqId);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static void sec(MonthlyStore store, String fw, String dir, int from, int to, long feedMs, int speed)
      throws Exception {
    await(store.tx(feedMs, c -> {
      List<String> cols = Schema.SECTION_INT_FIELDS;
      try (PreparedStatement ps = c.prepareStatement("INSERT INTO section_history(freeway_id, expressway_id, direction_id, "
          + "from_milepost, end_milepost, feed_time_ms, " + String.join(", ", cols) + ", received_at_ms) VALUES (?,?,?,?,?,?"
          + ",?".repeat(cols.size()) + ",?)")) {
        ps.setString(1, fw);
        ps.setString(2, "0");
        ps.setString(3, dir);
        ps.setString(4, String.valueOf(from));
        ps.setString(5, String.valueOf(to));
        ps.setLong(6, feedMs);
        for (int i = 0; i < cols.size(); i++) ps.setInt(7 + i, cols.get(i).equals("section_average_speed") ? speed : 0);
        ps.setLong(7 + cols.size(), feedMs + 60_000);
        ps.executeUpdate();
      }
      return null;
    }));
  }

  /** 讀下載檔：.gz 解壓；回傳 [是否有 BOM, 各列欄位]。 */
  private static List<String[]> read(Path f, boolean[] bom) throws Exception {
    byte[] bytes;
    if (f.toString().endsWith(".part") && isGzip(f)) {
      try (InputStream in = new GZIPInputStream(Files.newInputStream(f)); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
        in.transferTo(out);
        bytes = out.toByteArray();
      }
    } else {
      bytes = Files.readAllBytes(f);
    }
    String s = new String(bytes, StandardCharsets.UTF_8);
    bom[0] = s.startsWith("﻿");
    if (bom[0]) s = s.substring(1);
    List<String[]> rows = new ArrayList<>();
    for (String line : s.split("\r\n")) if (!line.isEmpty()) rows.add(line.split(",", -1));
    return rows;
  }

  private static boolean isGzip(Path f) throws Exception {
    try (InputStream in = Files.newInputStream(f)) {
      return in.read() == 0x1f && in.read() == 0x8b;
    }
  }

  @Test
  void parsesIdsAndValidatesRequests() throws Exception {
    VdQueryService.VdInfo a = VdQueryService.parseId(A);
    assertEquals("N1", a.road());
    assertEquals("國1", a.roadLabel());
    assertEquals("南下", a.dirLabel());
    assertEquals("109.250", a.km());
    assertEquals("M", a.type());
    assertEquals("台74", VdQueryService.parseId("VD-T74-E-3.100-M-LOOP").roadLabel());
    assertEquals("", VdQueryService.parseId("ABC").road());
    assertTrue(VdQueryService.LANE_ORDER.compare("2", "10") < 0);

    Vertx vertx = Vertx.vertx();
    try {
      AtomicLong now = new AtomicLong(taipei(2026, 11, 1, 1, 30, 0));
      VdQueryService svc = new VdQueryService(vertx, new MonthlyStore(vertx, Series.VD, Files.createTempDirectory("vdq")),
          new MonthlyStore(vertx, Series.SECTION, Files.createTempDirectory("vdq")), null, null, null,
          Files.createTempDirectory("vdq-out"), now::get);
      // 依國道、方向（南下在前）、里程排序，去重
      assertEquals(List.of(A, B, "VD-N3-S-100.000-M-LOOP", "VD-T74-E-3.100-M-LOOP"),
          svc.vdIds(List.of("VD-T74-E-3.100-M-LOOP", "VD-N3-S-100.000-M-LOOP", B, A, A)));
      assertTrue(invalid(() -> svc.vdIds(List.of())).contains("請選擇"));
      assertTrue(invalid(() -> svc.vdIds(List.of("VD\u0000x"))).contains("格式"));
      assertEquals(List.of("1|3|110400|126200", "1|4|99000|110400"), svc.sectionIds(List.of("1|4|99000|110400",
          "1|3|110400|126200")));
      assertTrue(invalid(() -> svc.sectionIds(List.of("1|3|x|1"))).contains("格式"));

      LocalDateTime h = LocalDateTime.of(2026, 11, 1, 0, 0);
      assertEquals(taipei(2026, 11, 1, 0, 0, 0), svc.range(h, h.plusHours(1)).fromMs());
      assertTrue(invalid(() -> svc.range(h.plusMinutes(5), h.plusHours(1))).contains("整點"));
      assertTrue(invalid(() -> svc.range(h, h)).contains("晚於開始"));
      assertTrue(invalid(() -> svc.range(h.plusHours(2), h.plusHours(3))).contains("晚於現在"));
      assertTrue(invalid(() -> svc.range(h.minusDays(367), h)).contains("366"));
      await(svc.close());
    } finally {
      await(vertx.close());
    }
  }

  @Test
  void exportsLanesSummaryAndSectionsAcrossMonths() throws Exception {
    Vertx vertx = Vertx.vertx();
    try {
      AtomicLong now = new AtomicLong(taipei(2026, 11, 1, 1, 30, 0));
      MonthlyStore vd = new MonthlyStore(vertx, Series.VD, Files.createTempDirectory("vdq-vd"));
      MonthlyStore section = new MonthlyStore(vertx, Series.SECTION, Files.createTempDirectory("vdq-sec"));
      Path out = Files.createTempDirectory("vdq-out");
      VdQueryService svc = new VdQueryService(vertx, vd, section, null, NetworkConfig.load(null), null, out, now::get);

      long t1 = taipei(2026, 10, 31, 23, 52, 0);
      long t2 = taipei(2026, 10, 31, 23, 57, 0);
      long t3 = taipei(2026, 11, 1, 0, 2, 0);
      snap(vd, t1, t1 + 200_000, new D(A, "0", new L("1", "1", 91), new L("2", "1", 88)), new D(B, "0", new L("1", "1", 60)));
      snap(vd, t2, t2 + 201_000, new D(A, "0", new L("1", "1", 92)));              // A 第 2 車道、B 整台缺
      snap(vd, t3, t3 + 202_000, new D(A, "0", new L("1", "1", 93), new L("2", "1", 87)), new D(B, "1", new L("1", "0", 0)));
      snap(vd, t3, t3 + 262_000, new D(A, "0", new L("1", "1", 94), new L("2", "1", 87)));  // 同一檔頭時間的更正版

      VdQueryService.Range range = svc.range(LocalDateTime.of(2026, 10, 31, 23, 0), LocalDateTime.of(2026, 11, 1, 1, 0));
      VdQueryService.VdRequest req = new VdQueryService.VdRequest(svc.vdIds(List.of(B, A)), range,
          VdQueryService.Format.GZ, true);
      VdQueryService.Result r = await(svc.exportVd(req));
      assertEquals("airms-vd_20261031-23_20261101-01_2vd.csv.gz", r.fileName());
      assertEquals(12, r.rows());                         // 4 期 × 3 個車道（補上缺漏期）
      assertEquals(9, r.present());
      assertTrue(r.missingMonths().isEmpty());
      boolean[] bom = new boolean[1];
      List<String[]> rows = read(r.file(), bom);
      assertFalse(bom[0]);                                // 分析用 .gz 不加 BOM
      String[] h = rows.get(0);
      assertEquals("檔頭時間", h[0]);
      int lane = Arrays.asList(h).indexOf("車道");
      int has = Arrays.asList(h).indexOf("本期有無");
      int ver = Arrays.asList(h).indexOf("版本");
      int comm = Arrays.asList(h).indexOf("通訊狀態(eq_comm_status)");
      int valid = Arrays.asList(h).indexOf("資料有效(is_data_valid)");
      int speed = Arrays.asList(h).indexOf("車道平均速度(lane_average_car_speed)");
      assertEquals(13, rows.size());
      // 第 1 期：A1、A2、B1
      assertEquals(List.of("2026-10-31 23:52:00", "2026-10-31 23:55:20", "1", A, "國1", "南下", "109.250", "M", "1", "有"),
          Arrays.asList(rows.get(1)).subList(0, 10));
      assertEquals("91", rows.get(1)[speed]);
      assertEquals(B, rows.get(3)[3]);
      // 第 2 期：A2 缺（A 的通訊狀態仍有值）、B 整台缺
      assertEquals("缺", rows.get(5)[has]);
      assertEquals("2", rows.get(5)[lane]);
      assertEquals("0", rows.get(5)[comm]);
      assertEquals("", rows.get(5)[speed]);
      assertEquals("缺", rows.get(6)[has]);
      assertEquals("", rows.get(6)[comm]);
      // 第 3 期（11 月月檔）：B 無效車道 -2 照存
      assertEquals("0", rows.get(9)[valid]);
      assertEquals("-2", rows.get(9)[speed]);
      assertEquals("1", rows.get(9)[comm]);
      // 同一檔頭時間的更正版：版本 2
      assertEquals("2", rows.get(10)[ver]);
      assertEquals("94", rows.get(10)[speed]);
      assertEquals("缺", rows.get(12)[has]);
      Files.delete(r.file());

      // 不補缺漏、Excel 用：只有實際資料，含 BOM；開始落在沒有月檔的月份
      VdQueryService.Range wide = svc.range(LocalDateTime.of(2026, 9, 30, 23, 0), LocalDateTime.of(2026, 11, 1, 1, 0));
      r = await(svc.exportVd(new VdQueryService.VdRequest(List.of(A, B), wide, VdQueryService.Format.CSV, false)));
      assertEquals(9, r.rows());
      assertEquals(List.of("202609"), r.missingMonths());
      rows = read(r.file(), bom);
      assertTrue(bom[0]);
      assertTrue(rows.stream().skip(1).allMatch(x -> x[has].equals("有")));
      Files.delete(r.file());

      // 沒選到任何車道的 VD（整段時間都沒出現）：補缺漏時每期一列「缺」
      r = await(svc.exportVd(new VdQueryService.VdRequest(List.of("VD-N3-S-1.000-M-LOOP"), range,
          VdQueryService.Format.CSV, true)));
      assertEquals(4, r.rows());
      assertEquals(0, r.present());
      Files.delete(r.file());

      // 列數上限
      assertTrue(invalid(() -> {
        VdQueryService.checkRows(VdQueryService.MAX_ROWS_CSV + 1, 1, 1, "個車道", VdQueryService.Format.CSV);
        return null;
      }).contains(".csv.gz"));

      // 來源每期摘要
      r = await(svc.exportSummary(range));
      rows = read(r.file(), bom);
      assertTrue(bom[0]);
      assertEquals(5, rows.size());
      assertEquals(List.of("2026-10-31 23:52:00", "2026-10-31 23:55:20", "200", "", "1", "2", "3", "3", "0", "0"),
          Arrays.asList(rows.get(1)).subList(0, 10));
      assertEquals("5", rows.get(2)[3]);                  // 與上一期間隔 5 分
      assertEquals("5", rows.get(3)[3]);
      assertEquals("1", rows.get(3)[4]);
      assertEquals("2", rows.get(3)[7]);                  // B 車道無效：有效 2、其他 1
      assertEquals("1", rows.get(3)[8]);
      assertEquals("", rows.get(4)[3]);                   // 更正版：沒有間隔
      assertEquals("2", rows.get(4)[4]);
      Files.delete(r.file());

      // 路段：第 2 期少一段
      sec(section, "1", "3", 110400, 126200, t1, 90);
      sec(section, "1", "4", 126200, 110400, t1, 70);
      sec(section, "1", "3", 110400, 126200, t3, 85);
      r = await(svc.exportSection(new VdQueryService.SectionRequest(
          svc.sectionIds(List.of("1|4|126200|110400", "1|3|110400|126200")), range, VdQueryService.Format.CSV, true)));
      assertEquals(4, r.rows());
      assertEquals(3, r.present());
      rows = read(r.file(), bom);
      // 起訖名稱：沒有即時資料時用路網節點（交流道）名稱
      assertEquals(List.of("2026-10-31 23:52:00", "2026-10-31 23:53:00", "國1", "南下", "110400", "126200", "頭份", "頭屋", "有"),
          Arrays.asList(rows.get(1)).subList(0, 9));
      assertEquals("北上", rows.get(2)[3]);
      assertEquals(List.of("2026-11-01 00:02:00", "", "國1", "北上", "126200", "110400", "頭屋", "頭份", "缺"),
          Arrays.asList(rows.get(4)).subList(0, 9));
      int secSpeed = Arrays.asList(rows.get(0)).indexOf("平均速度(section_average_speed)");
      assertEquals("85", rows.get(3)[secSpeed]);
      Files.delete(r.file());

      // 清單：VD 與車道、最新一期狀態、路段、資料期間
      JsonObject cat = await(svc.catalog());
      JsonArray devices = cat.getJsonObject("vd").getJsonArray("devices");
      assertEquals(2, devices.size());
      JsonObject da = devices.getJsonObject(0);
      assertEquals(A, da.getString("id"));
      assertEquals(new JsonArray().add("1").add("2"), da.getJsonArray("lanes"));
      assertEquals(2, da.getJsonObject("latest").getInteger("valid"));     // 最新一期＝更正版
      assertFalse(devices.getJsonObject(1).getJsonObject("latest").getBoolean("present"));
      assertEquals(t1, cat.getJsonObject("vd").getLong("earliestMs").longValue());
      assertEquals(t3, cat.getJsonObject("vd").getLong("latestMs").longValue());
      JsonArray secs = cat.getJsonObject("section").getJsonArray("sections");
      assertEquals(2, secs.size());                       // 最近兩個月份出現過的路段
      assertEquals("1|3|110400|126200", secs.getJsonObject(0).getString("id"));
      assertEquals("南下", secs.getJsonObject(0).getString("dirLabel"));
      assertEquals(t1, cat.getJsonObject("section").getLong("earliestMs").longValue());
      assertTrue(cat.getJsonObject("vd").getJsonArray("backupMonths").isEmpty());
      assertNull(cat.getJsonObject("vd").getValue("nothing"));
      await(svc.close());
      await(vd.closeAll());
      await(section.closeAll());
    } finally {
      await(vertx.close());
    }
  }

  // ---------------------------------------------------------------- 背景工作：進度與取消

  /**
   * 與 exportsLanesSummaryAndSectionsAcrossMonths 相同的資料：VD 4 期（跨月、含一個更正版），A 兩個車道、B 一個；
   * 路段 2 期（10 月、11 月）2 段。
   */
  private record Fixture(Vertx vertx, MonthlyStore vd, MonthlyStore section, Path out, VdQueryService svc,
                         VdQueryService.Range range) {
    VdQueryService.VdRequest vdReq(boolean fill) throws Exception {
      return new VdQueryService.VdRequest(svc.vdIds(List.of(B, A)), range, VdQueryService.Format.GZ, fill);
    }

    VdQueryService.SectionRequest secReq() throws Exception {
      return new VdQueryService.SectionRequest(svc.sectionIds(List.of("1|4|126200|110400", "1|3|110400|126200")),
          range, VdQueryService.Format.CSV, true);
    }

    void close() throws Exception {
      await(svc.close());
      await(vd.closeAll());
      await(section.closeAll());
      await(vertx.close());
    }
  }

  private static Fixture fixture() throws Exception {
    Vertx vertx = Vertx.vertx();
    AtomicLong now = new AtomicLong(taipei(2026, 11, 1, 1, 30, 0));
    MonthlyStore vd = new MonthlyStore(vertx, Series.VD, Files.createTempDirectory("vdq-vd"));
    MonthlyStore section = new MonthlyStore(vertx, Series.SECTION, Files.createTempDirectory("vdq-sec"));
    Path out = Files.createTempDirectory("vdq-out");
    VdQueryService svc = new VdQueryService(vertx, vd, section, null, NetworkConfig.load(null), null, out, now::get);
    long t1 = taipei(2026, 10, 31, 23, 52, 0);
    long t2 = taipei(2026, 10, 31, 23, 57, 0);
    long t3 = taipei(2026, 11, 1, 0, 2, 0);
    snap(vd, t1, t1 + 200_000, new D(A, "0", new L("1", "1", 91), new L("2", "1", 88)), new D(B, "0", new L("1", "1", 60)));
    snap(vd, t2, t2 + 201_000, new D(A, "0", new L("1", "1", 92)));
    snap(vd, t3, t3 + 202_000, new D(A, "0", new L("1", "1", 93), new L("2", "1", 87)), new D(B, "1", new L("1", "0", 0)));
    snap(vd, t3, t3 + 262_000, new D(A, "0", new L("1", "1", 94), new L("2", "1", 87)));
    sec(section, "1", "3", 110400, 126200, t1, 90);
    sec(section, "1", "4", 126200, 110400, t1, 70);
    sec(section, "1", "3", 110400, 126200, t3, 85);
    VdQueryService.Range range = svc.range(LocalDateTime.of(2026, 10, 31, 23, 0), LocalDateTime.of(2026, 11, 1, 1, 0));
    return new Fixture(vertx, vd, section, out, svc, range);
  }

  private static boolean noPartFiles(Path dir) throws Exception {
    try (var s = Files.list(dir)) {
      return s.noneMatch(f -> f.getFileName().toString().endsWith(".part"));
    }
  }

  private static void awaitDone(ExportJobs.Job job) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (job.state() != ExportJobs.State.DONE) {
      assertTrue(System.nanoTime() < end, "等不到完成，目前 " + job.state() + " " + job.toJson().getString("message"));
      Thread.sleep(10);
    }
  }

  @Test
  void writersReportProgress() throws Exception {
    Fixture fx = fixture();
    try {
      TestProgress fill = new TestProgress();
      VdQueryService.Result r = fx.svc().writeVd(fx.vdReq(true), fill);
      assertEquals(12, r.rows());
      assertEquals(12, fill.total);                      // 4 期 × 3 個車道
      assertEquals(12, fill.done);
      Files.delete(r.file());

      TestProgress noFill = new TestProgress();
      r = fx.svc().writeVd(fx.vdReq(false), noFill);
      assertEquals(4, noFill.total);                     // 不補缺漏：以期數計
      assertEquals(4, noFill.done);
      Files.delete(r.file());

      TestProgress summary = new TestProgress();
      r = fx.svc().writeSummary(fx.range(), summary);
      assertEquals(-1, summary.total);                   // 摘要不先算總數
      assertEquals(r.rows(), summary.done);
      Files.delete(r.file());

      TestProgress sec = new TestProgress();
      r = fx.svc().writeSection(fx.secReq(), Map.of(), sec);
      assertEquals(4, r.rows());
      assertEquals(4, sec.total);                        // 2 期 × 2 段
      assertEquals(4, sec.done);
      Files.delete(r.file());
    } finally {
      fx.close();
    }
  }

  @Test
  void writersStopWhenCancelledAndDeleteTempFile() throws Exception {
    Fixture fx = fixture();
    try {
      // 第一輪每個月份檢查一次（10、11 月），之後每期一次：第 4 次檢查時已建立暫存檔
      assertThrows(CancellationException.class, () -> fx.svc().writeVd(fx.vdReq(true), TestProgress.cancelling(3)));
      assertTrue(noPartFiles(fx.out()), "VD：取消後不能留下暫存檔");
      assertThrows(CancellationException.class, () -> fx.svc().writeSummary(fx.range(), TestProgress.cancelling(1)));
      assertTrue(noPartFiles(fx.out()), "摘要：取消後不能留下暫存檔");
      assertThrows(CancellationException.class,
          () -> fx.svc().writeSection(fx.secReq(), Map.of(), TestProgress.cancelling(3)));
      assertTrue(noPartFiles(fx.out()), "路段：取消後不能留下暫存檔");
    } finally {
      fx.close();
    }
  }

  @Test
  void startJobsRunInBackground() throws Exception {
    Fixture fx = fixture();
    try {
      ExportJobs.Audit audit = new ExportJobs.Audit("VD_QUERY", "VD", out -> new JsonObject().put("rows", out.rows()));
      ExportJobs.Job vdJob = fx.svc().startVd("s1", fx.vdReq(true), audit);
      awaitDone(vdJob);
      assertEquals("airms-vd_20261031-23_20261101-01_2vd.csv.gz", vdJob.output().fileName());
      assertEquals(12, vdJob.output().rows());
      assertEquals(9, vdJob.output().rowsWithData());
      assertEquals("列", vdJob.toJson().getString("unit"));

      ExportJobs.Job noFill = fx.svc().startVd("s2", fx.vdReq(false), audit);
      awaitDone(noFill);
      assertEquals("期", noFill.toJson().getString("unit"));

      ExportJobs.Job summary = fx.svc().startSummary("s3", fx.range(), audit);
      awaitDone(summary);
      assertEquals(4, summary.output().rows());
      assertEquals("期", summary.toJson().getString("unit"));

      ExportJobs.Job section = await(fx.svc().startSection("s4", fx.secReq(), audit));
      awaitDone(section);
      assertEquals(4, section.output().rows());
      assertEquals(3, section.output().rowsWithData());
      assertTrue(section.output().fileName().startsWith("airms-section_"));
      assertTrue(fx.svc().jobs().find(section.id(), "s4") != null);
    } finally {
      fx.close();
    }
  }
}
