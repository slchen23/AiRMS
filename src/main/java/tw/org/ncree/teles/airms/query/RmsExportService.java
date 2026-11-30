package tw.org.ncree.teles.airms.query;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.WorkerExecutor;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import tw.org.ncree.teles.airms.backup.BackupService;
import tw.org.ncree.teles.airms.db.Db;
import tw.org.ncree.teles.airms.db.MonthlyStore;
import tw.org.ncree.teles.airms.db.Schema;
import tw.org.ncree.teles.airms.db.Series;
import tw.org.ncree.teles.airms.view.NetworkConfig;

/**
 * 資料下載（P5）：所選匝道在時間區間內的 RMS 運作資料，輸出成 CSV（UTF-8 含 BOM，Excel 直接開）。
 * <p>
 * 每一列是「一個匝道格（一台 RMS）的一個時間點」，時間點從開始到結束（都包含）每 1 或 5 分鐘一個；
 * 先依時間、再依國道／方向／里程排序。每個時間點取「該時間點當下最新的一筆」RMS 資料（資料時間另列一欄），
 * 超過 5 分鐘都沒有資料就留空白。RMS 欄位照開放資料原始值。最後一欄是 AI 每 5 分鐘算出的儀控時制，
 * 時制檔接收（P6）完成前一律空白。
 * <p>
 * 列數超過 Excel 上限就不產生檔案。在背景產生（{@link ExportJobs}：排隊、進度、取消、完成檔保留 10 分鐘），
 * 同一時間只產生一個檔案，其他排隊。
 */
public final class RmsExportService {
  private static final Logger log = LogManager.getLogger(RmsExportService.class);

  /** Excel 一張工作表最多 1,048,576 列，扣掉標題列。 */
  public static final long MAX_ROWS = 1_048_575L;
  /** 時間點往前找 RMS 資料的範圍：超過就視為沒有資料（同即時畫面時制 5 分鐘未更新視為過時）。 */
  public static final long STALE_MS = 5 * 60_000L;
  private static final long CHUNK_MS = 6 * 3_600_000L;
  private static final long TEMP_MAX_AGE_MS = 3_600_000L;
  private static final DateTimeFormatter SLOT_FMT = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm");
  private static final DateTimeFormatter FEED_FMT = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss");

  /** RMS 欄位的中文標題（括號內為開放資料的原始欄位名稱），順序同 Schema.RMS_FIELDS。 */
  private static final Map<String, String> FIELD_TITLES = new LinkedHashMap<>();

  static {
    FIELD_TITLES.put("eq_comm_status", "通訊狀態");
    FIELD_TITLES.put("eq_hw_status", "硬體狀態");
    FIELD_TITLES.put("rms_rate", "儀控率");
    FIELD_TITLES.put("rms_control_mode", "控制模式");
    FIELD_TITLES.put("rms_merge_mode", "合流模式");
    FIELD_TITLES.put("rms_queue_mode", "佇列模式");
    FIELD_TITLES.put("rms_checkio_mode", "檢查IO模式");
    FIELD_TITLES.put("bos1_message", "看板訊息1");
    FIELD_TITLES.put("bos2_message", "看板訊息2");
    if (!List.copyOf(FIELD_TITLES.keySet()).equals(Schema.RMS_FIELDS)) {
      throw new IllegalStateException("RMS 欄位與資料庫不一致");
    }
  }

  /** 可選的一格：匝道圈的第 index 格；rmsId 為 null 表示這個匝道目前沒有 RMS（例如造橋北上）。 */
  public record Cell(String id, String rampKey, String freewayId, String direction, String name, String km,
                     int milepost, String rmsId) {
    String norm() {
      return rmsId == null ? null : NetworkConfig.normId(rmsId);
    }
  }

  /** 下載條件：時間點從 fromMs 到 toMs（都包含），每 intervalMin 分鐘一個。 */
  public record Request(List<Cell> cells, long fromMs, long toMs, int intervalMin) {
    public long slots() {
      return toMs < fromMs ? 0 : (toMs - fromMs) / (intervalMin * 60_000L) + 1;
    }

    public long rows() {
      return slots() * cells.size();
    }
  }

  /**
   * file：暫存檔（背景下載由 ExportJobs 到期後刪除，直接呼叫 export 時由呼叫端刪除）；rowsWithData：有 RMS 資料的列數；
   * missingMonths：所選期間內 SD 卡與外接硬碟都讀不到月檔的月份（yyyyMM），這些月份的列 RMS 欄位空白。
   */
  public record Result(Path file, long rows, long rowsWithData, List<String> missingMonths) { }

  public static final class InvalidRequestException extends Exception {
    private static final long serialVersionUID = 1L;

    public InvalidRequestException(String message) {
      super(message);
    }
  }

  private final Vertx vertx;
  private final MonthlyStore rms;
  private final BackupService backup;
  private final Db core;
  private final Supplier<JsonObject> network;
  private final Path exportDir;
  private final LongSupplier clock;
  private final WorkerExecutor worker;
  private final ExportJobs jobs;

  /**
   * @param network 目前的路網（套用「路網匝道」修改後），用來決定可選的格子與匝道名稱
   * @param exportDir 下載的暫存檔放這裡（資料目錄 cache/export）；完成後保留 10 分鐘供重新下載
   * @param backup 備份（SD 卡上已刪除的月份從外接硬碟讀）；null 表示不使用
   * @param core core.db（程式啟停紀錄 service_run）；null 表示不提供停機期間
   */
  public RmsExportService(Vertx vertx, MonthlyStore rms, BackupService backup, Db core, Supplier<JsonObject> network,
                          Path exportDir, LongSupplier clock) {
    this.vertx = vertx;
    this.rms = rms;
    this.backup = backup;
    this.core = core;
    this.network = network;
    this.exportDir = exportDir;
    this.clock = clock;
    this.worker = vertx.createSharedWorkerExecutor("airms-export", 1, 30, TimeUnit.MINUTES);
    this.jobs = new ExportJobs(vertx, worker, "airms-export", clock);
  }

  public Future<Void> close() {
    return jobs.close().compose(v -> worker.close());
  }

  /** 目前路網上所有可選的格子（「外」與隱藏的匝道不含），依國道、方向、里程排序。 */
  public List<Cell> cells() {
    List<Cell> out = new ArrayList<>();
    for (Object o : network.get().getJsonArray("nodes")) {
      JsonObject node = (JsonObject) o;
      JsonObject ramps = node.getJsonObject("ramps");
      if (ramps == null) continue;
      for (String dir : ramps.fieldNames()) {
        JsonObject r = ramps.getJsonObject(dir);
        String kind = r.getString("kind");
        if ("outside".equals(kind) || Boolean.FALSE.equals(r.getValue("visible"))) continue;
        String key = r.getString("key");
        JsonArray ids = r.getJsonArray("rms");
        String direction = "S".equals(dir) ? "南下" : "北上";
        if ("rms".equals(kind) && ids != null && !ids.isEmpty()) {
          for (int i = 0; i < ids.size(); i++) {
            out.add(new Cell(key + "#" + i, key, node.getString("freeway"), direction, node.getString("name"),
                node.getString("km", ""), node.getInteger("milepost", 0), ids.getString(i)));
          }
        } else {
          out.add(new Cell(key + "#0", key, node.getString("freeway"), direction, node.getString("name"),
              node.getString("km", ""), node.getInteger("milepost", 0), null));
        }
      }
    }
    out.sort(Comparator.comparing(Cell::freewayId).thenComparing(c -> "南下".equals(c.direction()) ? 0 : 1)
        .thenComparingInt(Cell::milepost).thenComparing(Cell::id));
    return out;
  }

  /** 把畫面送來的格子代碼換成 Cell（依標準順序）；有不認得或重複的代碼就拒絕。 */
  public List<Cell> resolve(List<String> ids) throws InvalidRequestException {
    if (ids.isEmpty()) throw new InvalidRequestException("請至少選一個匝道");
    Set<String> wanted = new LinkedHashSet<>(ids);
    if (wanted.size() != ids.size()) throw new InvalidRequestException("匝道重複");
    List<Cell> out = new ArrayList<>();
    for (Cell c : cells()) if (wanted.remove(c.id())) out.add(c);
    if (!wanted.isEmpty()) {
      throw new InvalidRequestException("找不到匝道：" + String.join("、", wanted) + "（路網可能已修改，請重新整理頁面）");
    }
    return out;
  }

  /**
   * 檢查並整理下載條件：開始、結束必須是整點（台北時間），結束不早於開始；
   * 結束晚於現在時只到現在為止；列數不可超過 Excel 上限。
   */
  public Request request(List<Cell> cells, LocalDateTime from, LocalDateTime to, int intervalMin)
      throws InvalidRequestException {
    if (intervalMin != 1 && intervalMin != 5) throw new InvalidRequestException("間隔只能是 1 或 5 分鐘");
    if (from.getMinute() != 0 || from.getSecond() != 0 || to.getMinute() != 0 || to.getSecond() != 0) {
      throw new InvalidRequestException("開始與結束時間必須是整點");
    }
    if (to.isBefore(from)) throw new InvalidRequestException("結束時間不可早於開始時間");
    long fromMs = from.atZone(MonthlyStore.TAIPEI).toInstant().toEpochMilli();
    long toMs = to.atZone(MonthlyStore.TAIPEI).toInstant().toEpochMilli();
    long now = clock.getAsLong();
    if (fromMs > now) throw new InvalidRequestException("開始時間不可晚於現在");
    long step = intervalMin * 60_000L;
    if (toMs > now) toMs = fromMs + (now - fromMs) / step * step;   // 只到現在為止的最後一個時間點
    Request r = new Request(List.copyOf(cells), fromMs, toMs, intervalMin);
    if (r.rows() > MAX_ROWS) {
      throw new InvalidRequestException(String.format("資料共 %,d 列，超過 Excel 上限 %,d 列，請減少匝道或縮短時間",
          r.rows(), MAX_ROWS));
    }
    return r;
  }

  /** 直接產生 CSV 暫存檔，不經背景工作（測試用；頁面用 {@link #startExport}），呼叫端負責刪除。 */
  public Future<Result> export(Request req) {
    return worker.executeBlocking(() -> write(req, ExportProgress.NONE), true);
  }

  /** 下載工作（排隊、進度、取消；頁面用）。 */
  public ExportJobs jobs() {
    return jobs;
  }

  /** 在背景產生下載檔：馬上回傳工作，頁面查詢進度、完成後取檔（單位：列）。 */
  public ExportJobs.Job startExport(String owner, Request req, ExportJobs.Audit audit) throws ExportJobs.BusyException {
    String name = fileName(req);
    return jobs.submit(owner, "列", audit, p -> {
      Result r = write(req, p);
      return new ExportJobs.Output(r.file(), name, r.rows(), r.rowsWithData(), r.missingMonths());
    });
  }

  // ---------------------------------------------------------------- 產生檔案

  private record Rec(long timeMs, String[] values) { }

  /** 產生 CSV 暫存檔；p 回報進度（總數＝列數），每個時間點檢查一次是否已取消（取消時刪除暫存檔）。 */
  Result write(Request req, ExportProgress p) throws Exception {
    p.total(req.rows());
    Files.createDirectories(exportDir);
    cleanOldTemp();
    Path file = Files.createTempFile(exportDir, "rms-", ".csv.part");
    long started = System.nanoTime();
    long rows = 0;
    long withData = 0;
    Set<String> wanted = new LinkedHashSet<>();
    for (Cell c : req.cells()) if (c.norm() != null) wanted.add(c.norm());
    Map<String, Rec> latest = new HashMap<>();
    long step = req.intervalMin() * 60_000L;
    Map<YearMonth, Connection> conns = new HashMap<>();
    try (BufferedWriter w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
      w.write('﻿');
      writeRow(w, header());
      long readFrom = req.fromMs() - STALE_MS;
      for (long chunk = req.fromMs(); chunk <= req.toMs(); chunk += CHUNK_MS) {
        long chunkEnd = Math.min(chunk + CHUNK_MS, req.toMs() + 1);    // 這一段的時間點 [chunk, chunkEnd)
        p.checkCancelled();
        List<Rec> recs = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        read(conns, readFrom, chunkEnd, wanted, recs, ids);
        readFrom = chunkEnd;
        int at = 0;
        for (long slot = chunk; slot < chunkEnd; slot += step) {
          p.checkCancelled();
          while (at < recs.size() && recs.get(at).timeMs() <= slot) {
            latest.put(ids.get(at), recs.get(at));
            at++;
          }
          String slotText = text(slot, SLOT_FMT);
          for (Cell c : req.cells()) {
            Rec r = c.norm() == null ? null : latest.get(c.norm());
            boolean fresh = r != null && slot - r.timeMs() < STALE_MS;
            writeRow(w, row(slotText, c, fresh ? r : null, aiTiming(c, slot)));
            rows++;
            if (fresh) withData++;
          }
          p.advance(req.cells().size());
        }
        for (; at < recs.size(); at++) latest.put(ids.get(at), recs.get(at));   // 留給下一段的時間點
      }
    } catch (Exception e) {
      Files.deleteIfExists(file);
      throw e;
    } finally {
      for (Connection c : conns.values()) {
        if (c == null) continue;           // 該月沒有月檔（例如測試機開始收資料以前的月份）
        try {
          c.close();
        } catch (SQLException e) {
          log.warn("關閉月檔唯讀連線失敗：{}", e.getMessage());
        }
      }
    }
    // 所選期間內讀不到月檔的月份（往前多讀的 STALE_MS 不算）；沒有選到任何 RMS 時不會讀月檔，也就不列
    List<String> missing = new ArrayList<>();
    for (YearMonth m = MonthlyStore.monthOf(req.fromMs()); !m.isAfter(MonthlyStore.monthOf(req.toMs())); m = m.plusMonths(1)) {
      if (conns.containsKey(m) && conns.get(m) == null) missing.add(Series.unit(m));
    }
    log.info("產生 RMS 下載檔：{} 格、{} 個時間點、{} 列（有資料 {} 列）{}，{} 毫秒", req.cells().size(), req.slots(), rows,
        withData, missing.isEmpty() ? "" : "，讀不到月檔：" + String.join("、", missing),
        (System.nanoTime() - started) / 1_000_000);
    return new Result(file, rows, withData, List.copyOf(missing));
  }

  /**
   * 讀 [fromMs, toMs) 之間所選 RMS 的資料，依時間排序；跨月時讀各月檔。設備代碼一律 NFKC 比對。
   * 用自己的唯讀連線讀月檔（WAL 模式下與抓取的寫入互不阻擋），不佔用寫入用的資料庫執行緒。
   */
  private void read(Map<YearMonth, Connection> conns, long fromMs, long toMs, Set<String> wanted, List<Rec> recs,
                    List<String> ids) throws SQLException {
    if (wanted.isEmpty() || toMs <= fromMs) return;
    String sql = "SELECT eq_id, feed_time_ms, " + String.join(", ", Schema.RMS_FIELDS)
        + " FROM rms_history WHERE feed_time_ms >= ? AND feed_time_ms < ? ORDER BY feed_time_ms";
    for (YearMonth m = MonthlyStore.monthOf(fromMs); !m.isAfter(MonthlyStore.monthOf(toMs - 1)); m = m.plusMonths(1)) {
      long a = Math.max(fromMs, MonthlyStore.startOf(m));
      long b = Math.min(toMs, MonthlyStore.startOf(m.plusMonths(1)));
      Connection c = connection(conns, m);
      if (c == null) continue;
      try (PreparedStatement ps = c.prepareStatement(sql)) {
        ps.setLong(1, a);
        ps.setLong(2, b);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String id = NetworkConfig.normId(rs.getString(1));
            if (!wanted.contains(id)) continue;
            String[] v = new String[Schema.RMS_FIELDS.size()];
            for (int i = 0; i < v.length; i++) v[i] = rs.getString(3 + i);
            recs.add(new Rec(rs.getLong(2), v));
            ids.add(id);
          }
        }
      }
    }
  }

  /**
   * 某月的唯讀連線（同一次下載重複使用）：先找資料目錄（SD 卡）的月檔，已刪除的月份再找外接硬碟上的備份；
   * 都沒有回傳 null（該月的列 RMS 欄位空白）。
   */
  private Connection connection(Map<YearMonth, Connection> conns, YearMonth m) throws SQLException {
    if (conns.containsKey(m)) return conns.get(m);
    Path file = monthFile(m);
    Connection c = file == null ? null : openReadOnly(file);
    conns.put(m, c);
    return c;
  }

  private Path monthFile(YearMonth m) {
    if (rms.exists(m)) return rms.file(m);
    return backup == null ? null : backup.monthCopy(Series.RMS, m);
  }

  static Connection openReadOnly(Path file) throws SQLException {
    Properties p = new Properties();
    p.setProperty("open_mode", "1");   // SQLITE_OPEN_READONLY
    Connection c = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath(), p);
    try (Statement st = c.createStatement()) {
      st.execute("PRAGMA busy_timeout=10000");
      st.execute(Db.TEMP_STORE_MEMORY);
    } catch (SQLException e) {
      c.close();
      throw e;
    }
    return c;
  }

  // ---------------------------------------------------------------- 可下載的資料期間

  /**
   * 告訴使用者哪段時間有資料可下載：
   * <ul>
   *   <li>earliestMs／latestMs：可讀到的 RMS 資料最早、最晚的時間（資料目錄＋已接上的外接硬碟）</li>
   *   <li>backupMonths：從外接硬碟讀的月份；offlineMonths：已備份並從 SD 卡刪除、但外接硬碟目前沒接上的月份</li>
   *   <li>firstRunMs：系統第一次啟動（開始收集）的時間；outages：系統停機（沒有收集）的期間</li>
   * </ul>
   */
  public Future<JsonObject> availability() {
    Future<Set<String>> done = backup == null || !backup.enabled() ? Future.succeededFuture(Set.of()) : backup.loadDone();
    Future<List<long[]>> runs = core == null ? Future.succeededFuture(List.of()) : core.run(RmsExportService::runs);
    return Future.all(done, runs).compose(cf -> vertx.executeBlocking(() -> {
      List<YearMonth> local = rms.monthsOnDisk();
      local.sort(null);
      List<YearMonth> onBackup = backup == null ? List.of() : backup.monthCopies(Series.RMS);
      List<YearMonth> readable = new ArrayList<>(local);
      JsonArray fromBackup = new JsonArray();
      for (YearMonth m : onBackup) {
        if (!readable.contains(m)) {
          readable.add(m);
          fromBackup.add(Series.unit(m));
        }
      }
      readable.sort(null);
      JsonArray offline = new JsonArray();
      for (String key : done.result()) {
        if (!key.startsWith(BackupService.dbKind(Series.RMS) + "|")) continue;
        String unit = key.substring(key.indexOf('|') + 1);
        if (readable.stream().noneMatch(m -> Series.unit(m).equals(unit))) offline.add(unit);
      }
      Long earliest = null;
      Long latest = null;
      for (YearMonth m : readable) {
        earliest = bound(monthFile(m), "MIN");
        if (earliest != null) break;
      }
      for (int i = readable.size() - 1; i >= 0 && latest == null; i--) latest = bound(monthFile(readable.get(i)), "MAX");
      List<long[]> r = runs.result();
      JsonArray outages = new JsonArray();
      for (int i = 1; i < r.size(); i++) {
        long end = r.get(i - 1)[2] > 0 ? r.get(i - 1)[2] : r.get(i - 1)[1];
        long start = r.get(i)[0];
        if (start - end > STALE_MS) outages.add(new JsonObject().put("fromMs", end).put("toMs", start));
      }
      List<Object> sortedOffline = new ArrayList<>(offline.getList());
      sortedOffline.sort(null);
      return new JsonObject().put("earliestMs", earliest).put("latestMs", latest)
          .put("backupEnabled", backup != null && backup.enabled())
          .put("backupConnected", backup != null && backup.targetReadable())
          .put("backupMonths", fromBackup).put("offlineMonths", new JsonArray(sortedOffline))
          .put("firstRunMs", r.isEmpty() ? null : r.get(0)[0]).put("outages", outages);
    }, false));
  }

  /** service_run：[啟動, 最後心跳, 正常停止（沒有為 0）]，依啟動時間排序。 */
  private static List<long[]> runs(Connection c) throws SQLException {
    List<long[]> out = new ArrayList<>();
    try (Statement st = c.createStatement();
         ResultSet rs = st.executeQuery("SELECT started_at_ms, last_heartbeat_ms, COALESCE(stopped_at_ms, 0) "
             + "FROM service_run ORDER BY started_at_ms")) {
      while (rs.next()) out.add(new long[] {rs.getLong(1), rs.getLong(2), rs.getLong(3)});
    }
    return out;
  }

  /** 月檔中 RMS 資料最早（MIN）或最晚（MAX）的時間；沒有資料或讀不到回傳 null。 */
  private static Long bound(Path file, String fn) {
    if (file == null) return null;
    try (Connection c = openReadOnly(file); Statement st = c.createStatement();
         ResultSet rs = st.executeQuery("SELECT " + fn + "(feed_time_ms) FROM rms_history")) {
      if (rs.next()) {
        long v = rs.getLong(1);
        return rs.wasNull() ? null : v;
      }
    } catch (SQLException e) {
      log.warn("讀取 {} 的資料期間失敗：{}", file.getFileName(), e.getMessage());
    }
    return null;
  }

  /** AI 儀控時制：時制檔接收（P6）完成後由這裡取該匝道、該時間點的時制原內容；目前一律空白。 */
  private static String aiTiming(Cell cell, long slotMs) {
    return "";
  }

  private static final List<String> HEADER = buildHeader();

  static List<String> header() {
    return HEADER;
  }

  private static List<String> buildHeader() {
    List<String> h = new ArrayList<>(List.of("時間", "國道", "方向", "匝道", "里程", "RMS 設備代碼", "RMS 資料時間"));
    for (Map.Entry<String, String> e : FIELD_TITLES.entrySet()) h.add(e.getValue() + "(" + e.getKey() + ")");
    h.add("AI 儀控時制");
    return List.copyOf(h);
  }

  private static List<String> row(String slot, Cell c, Rec r, String ai) {
    List<String> v = new ArrayList<>(HEADER.size());
    v.add(slot);
    v.add("國" + c.freewayId());
    v.add(c.direction());
    v.add(c.name());
    v.add(c.km());
    v.add(c.rmsId() == null ? "" : c.rmsId());
    v.add(r == null ? "" : text(r.timeMs(), FEED_FMT));
    for (int i = 0; i < Schema.RMS_FIELDS.size(); i++) v.add(r == null || r.values()[i] == null ? "" : r.values()[i]);
    v.add(ai);
    return v;
  }

  private static String text(long ms, DateTimeFormatter f) {
    return Instant.ofEpochMilli(ms).atZone(MonthlyStore.TAIPEI).format(f);
  }

  /** 寫一列 CSV（CRLF）。含逗號、引號、換行的值加引號；可能被 Excel 當成公式的值前面加單引號。 */
  static void writeRow(BufferedWriter w, List<String> values) throws IOException {
    for (int i = 0; i < values.size(); i++) {
      if (i > 0) w.write(',');
      w.write(csv(values.get(i)));
    }
    w.write("\r\n");
  }

  static String csv(String v) {
    if (v == null || v.isEmpty()) return "";
    String s = v;
    char first = s.charAt(0);
    boolean formula = first == '=' || first == '+' || first == '@' || first == '\t' || first == '\r'
        || (first == '-' && !s.matches("-\\d+(\\.\\d+)?"));
    if (formula) s = "'" + s;
    if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
      s = "\"" + s.replace("\"", "\"\"") + "\"";
    }
    return s;
  }

  /** 清掉一小時前留下的暫存檔（例如下載途中程式被關掉）。 */
  private void cleanOldTemp() {
    long cutoff = clock.getAsLong() - TEMP_MAX_AGE_MS;
    try (var s = Files.list(exportDir)) {
      for (Path f : s.toList()) {
        String n = f.getFileName().toString();
        if (n.startsWith("rms-") && n.endsWith(".csv.part") && Files.getLastModifiedTime(f).toMillis() < cutoff) {
          Files.deleteIfExists(f);
        }
      }
    } catch (IOException e) {
      log.warn("清除下載暫存檔失敗：{}", e.getMessage());
    }
  }

  /** 下載檔名，例如 airms-rms_20261007-10_20261107-10_5min.csv。 */
  public static String fileName(Request r) {
    DateTimeFormatter f = DateTimeFormatter.ofPattern("yyyyMMdd-HH");
    return "airms-rms_" + text(r.fromMs(), f) + "_" + text(r.toMs(), f) + "_" + r.intervalMin() + "min.csv";
  }
}
