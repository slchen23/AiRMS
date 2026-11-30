package tw.org.ncree.teles.airms.query;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.WorkerExecutor;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import tw.org.ncree.teles.airms.backup.BackupService;
import tw.org.ncree.teles.airms.db.MonthlyStore;
import tw.org.ncree.teles.airms.db.Schema;
import tw.org.ncree.teles.airms.db.Series;
import tw.org.ncree.teles.airms.query.RmsExportService.InvalidRequestException;
import tw.org.ncree.teles.airms.view.NetworkConfig;

/**
 * VD／路段查詢（內部用，VD 健康檢測）：下載 VD 車道原始資料、VD 來源每期摘要、路段原始資料。
 * <p>
 * 與 RMS 下載不同：時間不對齊整 5 分，每一期（檔頭時間）一列；值全部照原值（-2 照存）；
 * 「補上缺漏期」時，該期檔案裡沒有的車道／路段也輸出一列並標「缺」，看得出缺漏。
 * 分析用格式是 .csv.gz（不受 Excel 列數限制，但單次有上限），Excel 用格式是 .csv（104 萬列內）。
 * <p>
 * 用自己的單一工作執行緒（與業主的 RMS 下載分開排隊），讀月檔用唯讀連線；SD 卡上已刪除的月份讀外接硬碟上的備份。
 * 頁面用 startVd／startSummary／startSection 在背景產生（{@link ExportJobs}）；exportVd／exportSummary／exportSection
 * 直接產生、不經背景工作（測試用），呼叫端負責刪除暫存檔。
 */
public final class VdQueryService {
  private static final Logger log = LogManager.getLogger(VdQueryService.class);

  /** 分析用 .csv.gz 單次上限（約全部車道一週多）。 */
  public static final long MAX_ROWS_GZ = 10_000_000L;
  /** Excel 用 .csv 上限（Excel 一張工作表）。 */
  public static final long MAX_ROWS_CSV = RmsExportService.MAX_ROWS;
  public static final long MAX_RANGE_MS = 366L * 24 * 3_600_000L;
  /** 選取的車道數不多時，用 IN 條件只讀這些車道；多時整期讀出再篩選。 */
  private static final int FEW_LANES = 300;
  private static final long SECTION_CHUNK_MS = 24 * 3_600_000L;
  private static final long TEMP_MAX_AGE_MS = 3_600_000L;
  private static final int SECTION_CATALOG_MONTHS = 2;
  private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final DateTimeFormatter NAME_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HH");
  private static final Pattern ROAD = Pattern.compile("([A-Z]+)(\\d+)([A-Z]*)");
  private static final Pattern SECTION_ID = Pattern.compile("[0-9A-Za-z]{1,10}\\|[0-9A-Za-z]{1,10}\\|\\d{1,8}\\|\\d{1,8}");

  /** VD 車道 14 欄的中文標題（括號內為原始欄位名稱），順序同 Schema.VD_LANE_FIELDS。 */
  private static final Map<String, String> VD_TITLES = new LinkedHashMap<>();
  /** 路段 16 欄的中文標題，順序同 Schema.SECTION_INT_FIELDS。 */
  private static final Map<String, String> SECTION_TITLES = new LinkedHashMap<>();

  static {
    String[] vd = {"小車流量", "小車平均速度", "小車平均車長", "大車流量", "大車平均速度", "大車平均車長",
        "聯結車流量", "聯結車平均速度", "聯結車平均車長", "車道總流量", "車道平均速度", "車道平均車間距",
        "車道平均佔有率", "車道使用率"};
    for (int i = 0; i < vd.length; i++) VD_TITLES.put(Schema.VD_LANE_FIELDS.get(i), vd[i]);
    String[] sec = {"上限", "下限", "總流量", "小車流量", "大車流量", "聯結車流量", "平均速度", "小車平均速度",
        "大車平均速度", "聯結車平均速度", "平均佔有率", "旅行時間", "壅塞等級", "匝道進入總量", "匝道駛出總量", "車道數"};
    for (int i = 0; i < sec.length; i++) SECTION_TITLES.put(Schema.SECTION_INT_FIELDS.get(i), sec[i]);
    if (VD_TITLES.size() != Schema.VD_LANE_FIELDS.size() || SECTION_TITLES.size() != Schema.SECTION_INT_FIELDS.size()) {
      throw new IllegalStateException("欄位標題數量不符");
    }
  }

  public enum Format { GZ, CSV }

  /** 時間區間 [fromMs, toMs)：以檔頭時間篩選，開始包含、結束不包含。 */
  public record Range(long fromMs, long toMs) { }

  public record VdRequest(List<String> ids, Range range, Format format, boolean fill) { }

  public record SectionRequest(List<String> ids, Range range, Format format, boolean fill) { }

  /**
   * file：暫存檔（背景下載由 ExportJobs 到期後刪除，直接呼叫 exportXxx 時由呼叫端刪除）；present：有資料的列數；
   * missingMonths：讀不到月檔的月份。
   */
  public record Result(Path file, long rows, long present, String fileName, List<String> missingMonths) { }

  /** 從 VD 代碼拆出的道路、方向、里程、類型，例如 VD-N1-S-109.250-M-LOOP。拆不出來的欄位為空字串。 */
  public record VdInfo(String id, String road, String roadLabel, String dir, String dirLabel, String km, String type) {
    JsonObject toJson() {
      return new JsonObject().put("id", id).put("road", road).put("roadLabel", roadLabel).put("dir", dir)
          .put("dirLabel", dirLabel).put("km", km).put("type", type);
    }
  }

  private final Vertx vertx;
  private final MonthlyStore vd;
  private final MonthlyStore section;
  private final BackupService backup;
  private final NetworkConfig network;
  private final Supplier<Future<JsonObject>> live;
  private final Path exportDir;
  private final LongSupplier clock;
  private final WorkerExecutor worker;
  private final ExportJobs jobs;
  /** 路網節點（交流道）名稱：國道|里程 → 名稱；即時資料沒有路段名稱時（剛啟動、分析模式）用這個。 */
  private final Map<String, String> nodeNames = new HashMap<>();

  /**
   * @param backup 備份（SD 卡上已刪除的月份從外接硬碟讀）；null 表示不使用
   * @param live 即時資料（路段起訖名稱）；null 表示沒有名稱
   * @param exportDir 下載的暫存檔（資料目錄 cache/export）；完成後保留 10 分鐘供重新下載
   */
  public VdQueryService(Vertx vertx, MonthlyStore vd, MonthlyStore section, BackupService backup, NetworkConfig network,
                        Supplier<Future<JsonObject>> live, Path exportDir, LongSupplier clock) {
    this.vertx = vertx;
    this.vd = vd;
    this.section = section;
    this.backup = backup;
    this.network = network;
    this.live = live;
    this.exportDir = exportDir;
    this.clock = clock;
    this.worker = vertx.createSharedWorkerExecutor("airms-vdexport", 1, 60, TimeUnit.MINUTES);
    this.jobs = new ExportJobs(vertx, worker, "airms-vdexport", clock);
    JsonArray nodes = network == null ? null : network.json().getJsonArray("nodes");
    if (nodes != null) {
      for (Object o : nodes) {
        if (o instanceof JsonObject n && n.getValue("milepost") != null) {
          nodeNames.put(n.getString("freeway") + "|" + n.getValue("milepost"), n.getString("name", ""));
        }
      }
    }
  }

  public Future<Void> close() {
    return jobs.close().compose(v -> worker.close());
  }

  /** 下載工作（排隊、進度、取消；頁面用）。 */
  public ExportJobs jobs() {
    return jobs;
  }

  private static ExportJobs.Output output(Result r) {
    return new ExportJobs.Output(r.file(), r.fileName(), r.rows(), r.present(), r.missingMonths());
  }

  /** 在背景產生 VD 車道資料（單位：補缺漏時為列，否則為期）。 */
  public ExportJobs.Job startVd(String owner, VdRequest req, ExportJobs.Audit audit) throws ExportJobs.BusyException {
    return jobs.submit(owner, req.fill() ? "列" : "期", audit, p -> output(writeVd(req, p)));
  }

  /** 在背景產生 VD 來源每期摘要（單位：期，不先算總數）。 */
  public ExportJobs.Job startSummary(String owner, Range r, ExportJobs.Audit audit) throws ExportJobs.BusyException {
    return jobs.submit(owner, "期", audit, p -> output(writeSummary(r, p)));
  }

  /** 在背景產生路段資料：先取路段起訖名稱，再排隊（單位同 startVd）。排隊太多時 Future 失敗為 BusyException。 */
  public Future<ExportJobs.Job> startSection(String owner, SectionRequest req, ExportJobs.Audit audit) {
    return sectionNamesNow().compose(names -> {
      try {
        return Future.succeededFuture(jobs.submit(owner, req.fill() ? "列" : "期", audit,
            p -> output(writeSection(req, names, p))));
      } catch (ExportJobs.BusyException e) {
        return Future.failedFuture(e);
      }
    });
  }

  private Future<Map<String, String[]>> sectionNamesNow() {
    Future<JsonObject> names = live == null ? Future.succeededFuture(null) : live.get().otherwise((JsonObject) null);
    return names.map(VdQueryService::sectionNames);
  }

  // ---------------------------------------------------------------- 條件

  /** 開始、結束必須是整點，結束晚於開始，開始不晚於現在，區間最長 366 天。 */
  public Range range(LocalDateTime from, LocalDateTime to) throws InvalidRequestException {
    if (from.getMinute() != 0 || from.getSecond() != 0 || from.getNano() != 0
        || to.getMinute() != 0 || to.getSecond() != 0 || to.getNano() != 0) {
      throw new InvalidRequestException("開始與結束時間必須是整點");
    }
    long fromMs = from.atZone(MonthlyStore.TAIPEI).toInstant().toEpochMilli();
    long toMs = to.atZone(MonthlyStore.TAIPEI).toInstant().toEpochMilli();
    if (toMs <= fromMs) throw new InvalidRequestException("結束時間必須晚於開始時間");
    if (fromMs > clock.getAsLong()) throw new InvalidRequestException("開始時間不可晚於現在");
    if (toMs - fromMs > MAX_RANGE_MS) throw new InvalidRequestException("時間區間最長 366 天");
    return new Range(fromMs, toMs);
  }

  /** VD 代碼去重並依道路、方向、里程排序；空清單拒絕。 */
  public List<String> vdIds(List<String> ids) throws InvalidRequestException {
    Set<String> set = new HashSet<>();
    for (String s : ids) {
      String id = s == null ? "" : s.strip();
      if (id.isEmpty() || id.length() > 100 || id.chars().anyMatch(Character::isISOControl)) {
        throw new InvalidRequestException("VD 代碼格式錯誤");
      }
      set.add(id);
    }
    if (set.isEmpty()) throw new InvalidRequestException("請選擇 VD");
    List<String> out = new ArrayList<>(set);
    out.sort(Comparator.comparing(VdQueryService::parseId, VD_ORDER));
    return out;
  }

  /** 路段代碼（國道|方向代碼|起點里程|終點里程）去重並依國道、方向、里程排序。 */
  public List<String> sectionIds(List<String> ids) throws InvalidRequestException {
    Set<String> set = new HashSet<>();
    for (String s : ids) {
      if (s == null || !SECTION_ID.matcher(s).matches()) throw new InvalidRequestException("路段代碼格式錯誤");
      set.add(s);
    }
    if (set.isEmpty()) throw new InvalidRequestException("請選擇路段");
    List<String> out = new ArrayList<>(set);
    out.sort(SECTION_ORDER);
    return out;
  }

  // ---------------------------------------------------------------- 清單

  /**
   * 選取清單：VD（所有可讀到的月檔中出現過的 VD 與車道，加上最新一期的狀態）、路段（最近兩個月出現過的路段），
   * 以及兩者可下載的資料期間。
   */
  public Future<JsonObject> catalog() {
    Future<JsonObject> names = live == null ? Future.succeededFuture(null)
        : live.get().otherwise((JsonObject) null);
    Future<Set<String>> done = backup == null || !backup.enabled() ? Future.succeededFuture(Set.of()) : backup.loadDone();
    return Future.all(names, done).compose(cf -> vertx.executeBlocking(
        () -> buildCatalog(sectionNames(names.result()), done.result()), false));
  }

  private JsonObject buildCatalog(Map<String, String[]> names, Set<String> done) throws Exception {
    Map<YearMonth, Path> vdMonths = readable(Series.VD, vd);
    Map<String, TreeSet<String>> lanes = new HashMap<>();
    JsonObject latest = null;
    Long earliest = null;
    Long latestMs = null;
    for (Map.Entry<YearMonth, Path> e : vdMonths.entrySet()) {
      try (Connection c = RmsExportService.openReadOnly(e.getValue()); Statement st = c.createStatement();
           ResultSet rs = st.executeQuery(
               "SELECT d.eq_id, l.lane_ref FROM vd_device d LEFT JOIN vd_lane l ON l.device_id = d.device_id")) {
        while (rs.next()) {
          TreeSet<String> set = lanes.computeIfAbsent(rs.getString(1), k -> new TreeSet<>(LANE_ORDER));
          if (rs.getString(2) != null) set.add(rs.getString(2));
        }
      } catch (SQLException ex) {
        log.warn("讀取 {} 的 VD 清單失敗：{}", e.getValue().getFileName(), ex.getMessage());
      }
    }
    for (Path f : vdMonths.values()) {
      earliest = bound(f, "SELECT MIN(feed_time_ms) FROM vd_snapshot");
      if (earliest != null) break;
    }
    List<Path> files = new ArrayList<>(vdMonths.values());
    for (int i = files.size() - 1; i >= 0 && latest == null; i--) latest = latestStatus(files.get(i));
    if (latest != null) latestMs = latest.getLong("feedMs");
    Map<String, JsonObject> status = new HashMap<>();
    if (latest != null) {
      JsonObject st = latest.getJsonObject("devices");
      for (String k : st.fieldNames()) status.put(k, st.getJsonObject(k));
    }
    List<String> ids = new ArrayList<>(lanes.keySet());
    ids.sort(Comparator.comparing(VdQueryService::parseId, VD_ORDER));
    JsonArray devices = new JsonArray();
    for (String id : ids) {
      JsonObject d = parseId(id).toJson().put("lanes", new JsonArray(new ArrayList<>(lanes.get(id))));
      JsonObject s = status.get(id);
      if (latest != null) {
        d.put("latest", s == null ? new JsonObject().put("present", false) : s.copy().put("present", true));
      }
      devices.add(d);
    }
    JsonObject vdOut = new JsonObject().put("devices", devices)
        .put("latestFeedMs", latestMs).put("latestReceivedMs", latest == null ? null : latest.getLong("receivedMs"))
        .put("earliestMs", earliest).put("latestMs", latestMs);
    months(vdOut, Series.VD, vd, vdMonths, done);

    Map<YearMonth, Path> secMonths = readable(Series.SECTION, section);
    Set<String> keys = new HashSet<>();
    List<Path> secFiles = new ArrayList<>(secMonths.values());
    for (int i = secFiles.size() - 1, n = 0; i >= 0 && n < SECTION_CATALOG_MONTHS; i--, n++) {
      try (Connection c = RmsExportService.openReadOnly(secFiles.get(i)); Statement st = c.createStatement();
           ResultSet rs = st.executeQuery("SELECT DISTINCT freeway_id, direction_id, from_milepost, end_milepost "
               + "FROM section_history")) {
        while (rs.next()) keys.add(rs.getString(1) + "|" + rs.getString(2) + "|" + rs.getString(3) + "|" + rs.getString(4));
      } catch (SQLException ex) {
        log.warn("讀取 {} 的路段清單失敗：{}", secFiles.get(i).getFileName(), ex.getMessage());
      }
    }
    for (String k : names.keySet()) if (SECTION_ID.matcher(k).matches()) keys.add(k);
    List<String> secIds = new ArrayList<>(keys);
    secIds.sort(SECTION_ORDER);
    JsonArray sections = new JsonArray();
    for (String k : secIds) sections.add(sectionJson(k, names.get(k)));
    Long secEarliest = null;
    Long secLatest = null;
    for (Path f : secFiles) {
      secEarliest = bound(f, "SELECT MIN(feed_time_ms) FROM section_history");
      if (secEarliest != null) break;
    }
    for (int i = secFiles.size() - 1; i >= 0 && secLatest == null; i--) {
      secLatest = bound(secFiles.get(i), "SELECT MAX(feed_time_ms) FROM section_history");
    }
    JsonObject secOut = new JsonObject().put("sections", sections).put("earliestMs", secEarliest).put("latestMs", secLatest);
    months(secOut, Series.SECTION, section, secMonths, done);
    JsonArray screenlines = new JsonArray();
    if (network != null) {
      for (NetworkConfig.ScreenlineDef d : network.screenlines()) {
        screenlines.add(new JsonObject().put("vdId", d.vdId()).put("label", d.label()));
      }
    }
    vdOut.put("screenlines", screenlines);
    return new JsonObject().put("vd", vdOut).put("section", secOut)
        .put("limits", new JsonObject().put("gz", MAX_ROWS_GZ).put("csv", MAX_ROWS_CSV));
  }

  /** 月檔中最新一期的各 VD 狀態：{feedMs, receivedMs, devices:{代碼:{comm, lanes, valid, total}}}；沒有資料回傳 null。 */
  private static JsonObject latestStatus(Path file) {
    try (Connection c = RmsExportService.openReadOnly(file)) {
      long snap;
      JsonObject out = new JsonObject();
      try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT snapshot_id, feed_time_ms, "
          + "received_at_ms FROM vd_snapshot ORDER BY feed_time_ms DESC, snapshot_id DESC LIMIT 1")) {
        if (!rs.next()) return null;
        snap = rs.getLong(1);
        out.put("feedMs", rs.getLong(2)).put("receivedMs", rs.getLong(3));
      }
      JsonObject devices = new JsonObject();
      try (PreparedStatement ps = c.prepareStatement("SELECT d.eq_id, s.eq_comm_status, s.lanes FROM vd_device_sample s "
          + "JOIN vd_device d ON d.device_id = s.device_id WHERE s.snapshot_id = ?")) {
        ps.setLong(1, snap);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            devices.put(rs.getString(1), new JsonObject().put("comm", rs.getString(2)).put("lanes", rs.getString(3))
                .put("valid", 0).put("total", 0));
          }
        }
      }
      try (PreparedStatement ps = c.prepareStatement("SELECT d.eq_id, COUNT(*), "
          + "SUM(CASE WHEN s.is_data_valid = '1' THEN 1 ELSE 0 END) FROM vd_lane_sample s "
          + "JOIN vd_lane l ON l.lane_key = s.lane_key JOIN vd_device d ON d.device_id = l.device_id "
          + "WHERE s.snapshot_id = ? GROUP BY d.eq_id")) {
        ps.setLong(1, snap);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            JsonObject d = devices.getJsonObject(rs.getString(1));
            if (d == null) {
              d = new JsonObject();
              devices.put(rs.getString(1), d);
            }
            d.put("total", rs.getInt(2)).put("valid", rs.getInt(3));
          }
        }
      }
      return out.put("devices", devices);
    } catch (SQLException e) {
      log.warn("讀取 {} 的最新一期失敗：{}", file.getFileName(), e.getMessage());
      return null;
    }
  }

  /** 外接硬碟上的月份、已備份但讀不到的月份（同 RMS 下載頁的說明）。 */
  private void months(JsonObject out, Series s, MonthlyStore store, Map<YearMonth, Path> readable, Set<String> done)
      throws IOException {
    Set<YearMonth> local = new HashSet<>(store.monthsOnDisk());
    JsonArray fromBackup = new JsonArray();
    for (YearMonth m : readable.keySet()) if (!local.contains(m)) fromBackup.add(Series.unit(m));
    List<String> offline = new ArrayList<>();
    String prefix = BackupService.dbKind(s) + "|";
    for (String key : done) {
      if (!key.startsWith(prefix)) continue;
      String unit = key.substring(prefix.length());
      if (readable.keySet().stream().noneMatch(m -> Series.unit(m).equals(unit))) offline.add(unit);
    }
    offline.sort(null);
    out.put("backupMonths", fromBackup).put("offlineMonths", new JsonArray(new ArrayList<Object>(offline)));
  }

  private static Long bound(Path file, String sql) {
    try (Connection c = RmsExportService.openReadOnly(file); Statement st = c.createStatement();
         ResultSet rs = st.executeQuery(sql)) {
      if (rs.next()) {
        long v = rs.getLong(1);
        return rs.wasNull() ? null : v;
      }
    } catch (SQLException e) {
      log.warn("讀取 {} 的資料期間失敗：{}", file.getFileName(), e.getMessage());
    }
    return null;
  }

  /** 即時資料裡的路段起訖名稱：代碼 → [起點, 終點]。 */
  private static Map<String, String[]> sectionNames(JsonObject liveJson) {
    Map<String, String[]> out = new HashMap<>();
    if (liveJson == null) return out;
    JsonObject sec = liveJson.getJsonObject("sections");
    JsonArray items = sec == null ? null : sec.getJsonArray("items");
    if (items == null) return out;
    for (Object o : items) {
      if (!(o instanceof JsonObject s)) continue;
      out.put(s.getString("freewayId") + "|" + s.getString("directionId") + "|" + s.getValue("from") + "|"
          + s.getValue("to"), new String[] {s.getString("fromName", ""), s.getString("toName", "")});
    }
    return out;
  }

  private JsonObject sectionJson(String key, String[] name) {
    String[] p = key.split("\\|");
    NetworkConfig.RouteDef route = network == null ? null : network.route(p[0], p[1]);
    return new JsonObject().put("id", key).put("freewayId", p[0]).put("directionId", p[1])
        .put("dir", route == null ? null : route.dir()).put("dirLabel", sectionDir(route, p[1]))
        .put("from", Integer.parseInt(p[2])).put("to", Integer.parseInt(p[3]))
        .put("fromName", name != null && !name[0].isEmpty() ? name[0] : nodeNames.getOrDefault(p[0] + "|" + p[2], ""))
        .put("toName", name != null && !name[1].isEmpty() ? name[1] : nodeNames.getOrDefault(p[0] + "|" + p[3], ""));
  }

  private static String sectionDir(NetworkConfig.RouteDef route, String directionId) {
    if (route == null) return "方向代碼 " + directionId;
    return "S".equals(route.dir()) ? "南下" : "北上";
  }

  // ---------------------------------------------------------------- VD 車道資料

  public Future<Result> exportVd(VdRequest req) {
    return worker.executeBlocking(() -> writeVd(req, ExportProgress.NONE), true);
  }

  private static List<String> vdHeader() {
    List<String> h = new ArrayList<>(List.of("檔頭時間", "抓到時間", "版本", "VD代碼", "道路", "方向", "里程(km)", "類型",
        "車道", "本期有無", "通訊狀態(eq_comm_status)", "VD車道數(lanes)", "壅塞等級(congestion_level)",
        "資料有效(is_data_valid)"));
    for (Map.Entry<String, String> e : VD_TITLES.entrySet()) h.add(e.getValue() + "(" + e.getKey() + ")");
    h.add("車道其他屬性");
    h.add("VD其他屬性");
    return h;
  }

  private record Snap(long id, long feedMs, long receivedMs) { }

  /** 進度：補缺漏時總數＝期數×車道數（列），否則＝期數；第一輪每個月份、之後每期檢查一次是否已取消。 */
  Result writeVd(VdRequest req, ExportProgress p) throws Exception {
    Range r = req.range();
    Map<YearMonth, Connection> conns = new HashMap<>();
    List<String> missing = new ArrayList<>();
    Set<String> wanted = new HashSet<>(req.ids());
    Map<String, TreeSet<String>> lanes = new HashMap<>();
    for (String id : req.ids()) lanes.put(id, new TreeSet<>(LANE_ORDER));
    long periods = 0;
    Path file = null;
    try {
      // 第一輪：各月份所選 VD 的車道（聯集）與期數，先算列數上限
      for (YearMonth m : monthsOf(r)) {
        p.checkCancelled();
        Connection c = connection(conns, Series.VD, vd, m);
        if (c == null) {
          missing.add(Series.unit(m));
          continue;
        }
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
            "SELECT d.eq_id, l.lane_ref FROM vd_device d LEFT JOIN vd_lane l ON l.device_id = d.device_id")) {
          while (rs.next()) {
            if (wanted.contains(rs.getString(1)) && rs.getString(2) != null) lanes.get(rs.getString(1)).add(rs.getString(2));
          }
        }
        periods += count(c, "SELECT COUNT(*) FROM vd_snapshot WHERE feed_time_ms >= ? AND feed_time_ms < ?", r, m);
      }
      long laneCount = 0;
      for (String id : req.ids()) laneCount += Math.max(1, lanes.get(id).size());
      checkRows(periods * laneCount, periods, laneCount, "個車道", req.format());
      p.total(req.fill() ? periods * laneCount : periods);

      Files.createDirectories(exportDir);
      cleanOldTemp();
      file = Files.createTempFile(exportDir, "vd-", ".part");
      long rows = 0;
      long present = 0;
      long lastFeed = Long.MIN_VALUE;
      int version = 0;
      try (BufferedWriter w = writer(file, req.format())) {
        RmsExportService.writeRow(w, vdHeader());
        for (YearMonth m : monthsOf(r)) {
          Connection c = conns.get(m);
          if (c == null) continue;
          Map<String, Long> deviceIds = new HashMap<>();
          Map<String, Long> laneKeys = new HashMap<>();
          try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT d.eq_id, d.device_id, "
              + "l.lane_ref, l.lane_key FROM vd_device d LEFT JOIN vd_lane l ON l.device_id = d.device_id")) {
            while (rs.next()) {
              if (!wanted.contains(rs.getString(1))) continue;
              deviceIds.put(rs.getString(1), rs.getLong(2));
              if (rs.getString(3) != null) laneKeys.put(rs.getString(1) + '\0' + rs.getString(3), rs.getLong(4));
            }
          }
          boolean few = laneKeys.size() <= FEW_LANES;
          String devFilter = few ? " AND device_id IN (" + joinIds(deviceIds.values()) + ")" : "";
          String laneFilter = few ? " AND lane_key IN (" + joinIds(laneKeys.values()) + ")" : "";
          List<Snap> snaps = new ArrayList<>();
          try (PreparedStatement ps = c.prepareStatement("SELECT snapshot_id, feed_time_ms, received_at_ms FROM vd_snapshot "
              + "WHERE feed_time_ms >= ? AND feed_time_ms < ? ORDER BY feed_time_ms, snapshot_id")) {
            bindMonth(ps, r, m);
            try (ResultSet rs = ps.executeQuery()) {
              while (rs.next()) snaps.add(new Snap(rs.getLong(1), rs.getLong(2), rs.getLong(3)));
            }
          }
          try (PreparedStatement devPs = c.prepareStatement("SELECT device_id, eq_comm_status, lanes, congestion_level, "
                   + "extra_json FROM vd_device_sample WHERE snapshot_id = ?" + devFilter);
               PreparedStatement lanePs = c.prepareStatement("SELECT lane_key, is_data_valid, "
                   + String.join(", ", Schema.VD_LANE_FIELDS) + ", extra_json FROM vd_lane_sample WHERE snapshot_id = ?"
                   + laneFilter)) {
            Set<Long> devWanted = new HashSet<>(deviceIds.values());
            Set<Long> laneWanted = new HashSet<>(laneKeys.values());
            for (Snap s : snaps) {
              p.checkCancelled();
              version = s.feedMs() == lastFeed ? version + 1 : 1;
              lastFeed = s.feedMs();
              Map<Long, String[]> devSamples = new HashMap<>();
              devPs.setLong(1, s.id());
              try (ResultSet rs = devPs.executeQuery()) {
                while (rs.next()) {
                  if (!devWanted.contains(rs.getLong(1))) continue;
                  devSamples.put(rs.getLong(1), new String[] {rs.getString(2), rs.getString(3), rs.getString(4),
                      rs.getString(5)});
                }
              }
              Map<Long, String[]> laneSamples = new HashMap<>();
              lanePs.setLong(1, s.id());
              try (ResultSet rs = lanePs.executeQuery()) {
                int n = Schema.VD_LANE_FIELDS.size() + 2;
                while (rs.next()) {
                  if (!laneWanted.contains(rs.getLong(1))) continue;
                  String[] v = new String[n];
                  for (int i = 0; i < n; i++) v[i] = rs.getString(2 + i);
                  laneSamples.put(rs.getLong(1), v);
                }
              }
              String feed = text(s.feedMs());
              String received = text(s.receivedMs());
              for (String id : req.ids()) {
                Long dev = deviceIds.get(id);
                String[] ds = dev == null ? null : devSamples.get(dev);
                List<String> refs = lanes.get(id).isEmpty() ? List.of("") : new ArrayList<>(lanes.get(id));
                for (String ref : refs) {
                  Long lk = laneKeys.get(id + '\0' + ref);
                  String[] ls = lk == null ? null : laneSamples.get(lk);
                  if (ls == null && !req.fill()) continue;
                  RmsExportService.writeRow(w, vdRow(feed, received, version, parseId(id), ref, ds, ls));
                  rows++;
                  if (ls != null) present++;
                }
              }
              p.advance(req.fill() ? laneCount : 1);
            }
          }
        }
      }
      log.info("產生 VD 車道資料：{} 台 VD、{} 期、{} 列（有資料 {} 列）", req.ids().size(), periods, rows, present);
      String name = "airms-vd_" + nameRange(r) + "_" + req.ids().size() + "vd" + ext(req.format());
      return new Result(file, rows, present, name, missing);
    } catch (Exception e) {
      if (file != null) Files.deleteIfExists(file);
      throw e;
    } finally {
      closeAll(conns);
    }
  }

  private static List<String> vdRow(String feed, String received, int version, VdInfo info, String lane, String[] ds,
                                    String[] ls) {
    List<String> v = new ArrayList<>(16 + Schema.VD_LANE_FIELDS.size());
    v.add(feed);
    v.add(received);
    v.add(String.valueOf(version));
    v.add(info.id());
    v.add(info.roadLabel());
    v.add(info.dirLabel());
    v.add(info.km());
    v.add(info.type());
    v.add(lane);
    v.add(ls == null ? "缺" : "有");
    v.add(ds == null ? "" : nz(ds[0]));
    v.add(ds == null ? "" : nz(ds[1]));
    v.add(ds == null ? "" : nz(ds[2]));
    int n = Schema.VD_LANE_FIELDS.size();
    for (int i = 0; i <= n; i++) v.add(ls == null ? "" : nz(ls[i]));      // is_data_valid＋14 欄
    v.add(ls == null ? "" : nz(ls[n + 1]));
    v.add(ds == null ? "" : nz(ds[3]));
    return v;
  }

  // ---------------------------------------------------------------- VD 來源每期摘要

  public Future<Result> exportSummary(Range r) {
    return worker.executeBlocking(() -> writeSummary(r, ExportProgress.NONE), true);
  }

  /** 進度：不先算總數，每一期回報一次並檢查是否已取消。 */
  Result writeSummary(Range r, ExportProgress p) throws Exception {
    Map<YearMonth, Connection> conns = new HashMap<>();
    List<String> missing = new ArrayList<>();
    Path file = null;
    try {
      Files.createDirectories(exportDir);
      cleanOldTemp();
      file = Files.createTempFile(exportDir, "vd-", ".part");
      long rows = 0;
      long prevFeed = Long.MIN_VALUE;
      int version = 0;
      try (BufferedWriter w = writer(file, Format.CSV)) {
        RmsExportService.writeRow(w, List.of("檔頭時間", "抓到時間", "延遲(秒)", "與上一期間隔(分)", "版本", "設備數", "車道數",
            "有效車道數(is_data_valid=1)", "其他車道數", "壞列數", "檔名", "控制中心(control_center_id)"));
        for (YearMonth m : monthsOf(r)) {
          Connection c = connection(conns, Series.VD, vd, m);
          if (c == null) {
            missing.add(Series.unit(m));
            continue;
          }
          try (PreparedStatement ps = c.prepareStatement("SELECT s.feed_time_ms, s.received_at_ms, s.device_count, "
              + "s.lane_count, s.rows_bad, s.file_name, s.control_center_id, (SELECT COUNT(*) FROM vd_lane_sample ls "
              + "WHERE ls.snapshot_id = s.snapshot_id AND ls.is_data_valid = '1') FROM vd_snapshot s "
              + "WHERE s.feed_time_ms >= ? AND s.feed_time_ms < ? ORDER BY s.feed_time_ms, s.snapshot_id")) {
            bindMonth(ps, r, m);
            try (ResultSet rs = ps.executeQuery()) {
              while (rs.next()) {
                p.checkCancelled();
                long feed = rs.getLong(1);
                long received = rs.getLong(2);
                String gap = "";
                if (feed == prevFeed) {
                  version++;
                } else {
                  version = 1;
                  if (prevFeed != Long.MIN_VALUE) gap = minutes(feed - prevFeed);
                  prevFeed = feed;
                }
                int laneCount = rs.getInt(4);
                int valid = rs.getInt(8);
                RmsExportService.writeRow(w, List.of(text(feed), text(received), String.valueOf((received - feed) / 1000),
                    gap, String.valueOf(version), String.valueOf(rs.getInt(3)), String.valueOf(laneCount),
                    String.valueOf(valid), String.valueOf(laneCount - valid), String.valueOf(rs.getInt(5)),
                    nz(rs.getString(6)), nz(rs.getString(7))));
                rows++;
                p.advance(1);
              }
            }
          }
        }
      }
      log.info("產生 VD 來源每期摘要：{} 期", rows);
      return new Result(file, rows, rows, "airms-vd-summary_" + nameRange(r) + ".csv", missing);
    } catch (Exception e) {
      if (file != null) Files.deleteIfExists(file);
      throw e;
    } finally {
      closeAll(conns);
    }
  }

  private static String minutes(long ms) {
    if (ms % 60_000 == 0) return String.valueOf(ms / 60_000);
    return String.format("%.2f", ms / 60_000.0);
  }

  // ---------------------------------------------------------------- 路段資料

  public Future<Result> exportSection(SectionRequest req) {
    return sectionNamesNow().compose(names -> worker.executeBlocking(
        () -> writeSection(req, names, ExportProgress.NONE), true));
  }

  private static List<String> sectionHeader() {
    List<String> h = new ArrayList<>(List.of("檔頭時間", "抓到時間", "國道", "方向", "起點里程", "終點里程", "起點", "終點",
        "本期有無"));
    for (Map.Entry<String, String> e : SECTION_TITLES.entrySet()) h.add(e.getValue() + "(" + e.getKey() + ")");
    return h;
  }

  /** 進度：補缺漏時總數＝期數×段數（列），否則＝期數；第一輪每個月份、之後每期檢查一次是否已取消。 */
  Result writeSection(SectionRequest req, Map<String, String[]> names, ExportProgress p) throws Exception {
    Range r = req.range();
    Map<YearMonth, Connection> conns = new HashMap<>();
    List<String> missing = new ArrayList<>();
    Set<String> wanted = new HashSet<>(req.ids());
    List<JsonObject> info = new ArrayList<>();
    for (String id : req.ids()) info.add(sectionJson(id, names.get(id)));
    long periods = 0;
    Path file = null;
    try {
      for (YearMonth m : monthsOf(r)) {
        p.checkCancelled();
        Connection c = connection(conns, Series.SECTION, section, m);
        if (c == null) {
          missing.add(Series.unit(m));
          continue;
        }
        periods += count(c, "SELECT COUNT(DISTINCT feed_time_ms) FROM section_history "
            + "WHERE feed_time_ms >= ? AND feed_time_ms < ?", r, m);
      }
      checkRows(periods * req.ids().size(), periods, req.ids().size(), "個路段", req.format());
      p.total(req.fill() ? periods * req.ids().size() : periods);
      long perPeriod = req.fill() ? req.ids().size() : 1;

      Files.createDirectories(exportDir);
      cleanOldTemp();
      file = Files.createTempFile(exportDir, "vd-", ".part");
      long rows = 0;
      long present = 0;
      String cols = String.join(", ", Schema.SECTION_INT_FIELDS);
      try (BufferedWriter w = writer(file, req.format())) {
        RmsExportService.writeRow(w, sectionHeader());
        for (YearMonth m : monthsOf(r)) {
          Connection c = conns.get(m);
          if (c == null) continue;
          long a = Math.max(r.fromMs(), MonthlyStore.startOf(m));
          long b = Math.min(r.toMs(), MonthlyStore.startOf(m.plusMonths(1)));
          try (PreparedStatement ps = c.prepareStatement("SELECT freeway_id, direction_id, from_milepost, end_milepost, "
              + "feed_time_ms, received_at_ms, " + cols + " FROM section_history "
              + "WHERE feed_time_ms >= ? AND feed_time_ms < ? ORDER BY feed_time_ms")) {
            for (long chunk = a; chunk < b; chunk += SECTION_CHUNK_MS) {
              ps.setLong(1, chunk);
              ps.setLong(2, Math.min(b, chunk + SECTION_CHUNK_MS));
              long current = Long.MIN_VALUE;
              Map<String, String[]> period = new HashMap<>();
              try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                  long feed = rs.getLong(5);
                  if (feed != current && current != Long.MIN_VALUE) {
                    p.checkCancelled();
                    long[] n = writePeriod(w, current, req, info, period);
                    rows += n[0];
                    present += n[1];
                    p.advance(perPeriod);
                    period.clear();
                  }
                  current = feed;
                  String key = rs.getString(1) + "|" + rs.getString(2) + "|" + rs.getString(3) + "|" + rs.getString(4);
                  if (!wanted.contains(key)) continue;
                  String[] v = new String[Schema.SECTION_INT_FIELDS.size() + 1];
                  v[0] = text(rs.getLong(6));
                  for (int i = 1; i < v.length; i++) v[i] = rs.getString(6 + i);
                  period.put(key, v);
                }
              }
              if (current != Long.MIN_VALUE) {
                p.checkCancelled();
                long[] n = writePeriod(w, current, req, info, period);
                rows += n[0];
                present += n[1];
                p.advance(perPeriod);
              }
            }
          }
        }
      }
      log.info("產生路段資料：{} 段、{} 期、{} 列（有資料 {} 列）", req.ids().size(), periods, rows, present);
      String name = "airms-section_" + nameRange(r) + "_" + req.ids().size() + "sec" + ext(req.format());
      return new Result(file, rows, present, name, missing);
    } catch (Exception e) {
      if (file != null) Files.deleteIfExists(file);
      throw e;
    } finally {
      closeAll(conns);
    }
  }

  private static long[] writePeriod(BufferedWriter w, long feedMs, SectionRequest req, List<JsonObject> info,
                                    Map<String, String[]> period) throws IOException {
    long rows = 0;
    long present = 0;
    String feed = text(feedMs);
    for (JsonObject s : info) {
      String[] v = period.get(s.getString("id"));
      if (v == null && !req.fill()) continue;
      List<String> row = new ArrayList<>(9 + Schema.SECTION_INT_FIELDS.size());
      row.add(feed);
      row.add(v == null ? "" : v[0]);
      row.add("國" + s.getString("freewayId"));
      row.add(s.getString("dirLabel"));
      row.add(String.valueOf(s.getInteger("from")));
      row.add(String.valueOf(s.getInteger("to")));
      row.add(s.getString("fromName"));
      row.add(s.getString("toName"));
      row.add(v == null ? "缺" : "有");
      for (int i = 1; i <= Schema.SECTION_INT_FIELDS.size(); i++) row.add(v == null ? "" : nz(v[i]));
      RmsExportService.writeRow(w, row);
      rows++;
      if (v != null) present++;
    }
    return new long[] {rows, present};
  }

  // ---------------------------------------------------------------- 共用

  static void checkRows(long rows, long periods, long units, String unitText, Format f)
      throws InvalidRequestException {
    long limit = f == Format.GZ ? MAX_ROWS_GZ : MAX_ROWS_CSV;
    if (rows <= limit) return;
    String hint = f == Format.GZ ? "請減少選取或縮短時間" : "請減少選取、縮短時間，或改用分析用 .csv.gz";
    throw new InvalidRequestException(String.format("共約 %,d 列（%,d 期 × %,d %s），超過%s上限 %,d 列，%s",
        rows, periods, units, unitText, f == Format.GZ ? "單次" : " Excel ", limit, hint));
  }

  private static BufferedWriter writer(Path file, Format f) throws IOException {
    if (f == Format.GZ) {
      return new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(file), 1 << 16),
          StandardCharsets.UTF_8), 1 << 16);
    }
    BufferedWriter w = Files.newBufferedWriter(file, StandardCharsets.UTF_8);
    w.write('﻿');     // Excel 開啟中文不亂碼
    return w;
  }

  private static String ext(Format f) {
    return f == Format.GZ ? ".csv.gz" : ".csv";
  }

  private static String nameRange(Range r) {
    return Instant.ofEpochMilli(r.fromMs()).atZone(MonthlyStore.TAIPEI).format(NAME_TS) + "_"
        + Instant.ofEpochMilli(r.toMs()).atZone(MonthlyStore.TAIPEI).format(NAME_TS);
  }

  private static List<YearMonth> monthsOf(Range r) {
    List<YearMonth> out = new ArrayList<>();
    for (YearMonth m = MonthlyStore.monthOf(r.fromMs()); !m.isAfter(MonthlyStore.monthOf(r.toMs() - 1)); m = m.plusMonths(1)) {
      out.add(m);
    }
    return out;
  }

  private static void bindMonth(PreparedStatement ps, Range r, YearMonth m) throws SQLException {
    ps.setLong(1, Math.max(r.fromMs(), MonthlyStore.startOf(m)));
    ps.setLong(2, Math.min(r.toMs(), MonthlyStore.startOf(m.plusMonths(1))));
  }

  private static long count(Connection c, String sql, Range r, YearMonth m) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      bindMonth(ps, r, m);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0;
      }
    }
  }

  private static String joinIds(java.util.Collection<Long> ids) {
    if (ids.isEmpty()) return "NULL";
    StringBuilder sb = new StringBuilder();
    for (Long id : ids) {
      if (!sb.isEmpty()) sb.append(',');
      sb.append(id.longValue());
    }
    return sb.toString();
  }

  /** 可讀到的月檔：資料目錄（SD 卡）上的，加上 SD 卡已刪除、外接硬碟上有備份的；依月份排序。 */
  private Map<YearMonth, Path> readable(Series s, MonthlyStore store) throws IOException {
    Map<YearMonth, Path> out = new TreeMap<>();
    for (YearMonth m : store.monthsOnDisk()) out.put(m, store.file(m));
    if (backup != null) {
      for (YearMonth m : backup.monthCopies(s)) {
        if (!out.containsKey(m)) {
          Path p = backup.monthCopy(s, m);
          if (p != null) out.put(m, p);
        }
      }
    }
    return out;
  }

  private Connection connection(Map<YearMonth, Connection> conns, Series s, MonthlyStore store, YearMonth m)
      throws SQLException {
    if (conns.containsKey(m)) return conns.get(m);
    Path file = store.exists(m) ? store.file(m) : backup == null ? null : backup.monthCopy(s, m);
    Connection c = file == null ? null : RmsExportService.openReadOnly(file);
    conns.put(m, c);
    return c;
  }

  private static void closeAll(Map<YearMonth, Connection> conns) {
    for (Connection c : conns.values()) {
      if (c == null) continue;
      try {
        c.close();
      } catch (SQLException e) {
        log.warn("關閉月檔唯讀連線失敗：{}", e.getMessage());
      }
    }
  }

  private void cleanOldTemp() {
    long cutoff = clock.getAsLong() - TEMP_MAX_AGE_MS;
    try (var s = Files.list(exportDir)) {
      for (Path f : s.toList()) {
        String n = f.getFileName().toString();
        if (n.startsWith("vd-") && n.endsWith(".part") && Files.getLastModifiedTime(f).toMillis() < cutoff) {
          Files.deleteIfExists(f);
        }
      }
    } catch (IOException e) {
      log.warn("清除下載暫存檔失敗：{}", e.getMessage());
    }
  }

  private static String text(long ms) {
    return Instant.ofEpochMilli(ms).atZone(MonthlyStore.TAIPEI).format(TS);
  }

  private static String nz(String s) {
    return s == null ? "" : s;
  }

  // ---------------------------------------------------------------- VD 代碼

  /** 拆 VD 代碼：VD-<道路>-<方向>-<里程>-<類型>-…，例如 VD-N1-S-109.250-M-LOOP。 */
  public static VdInfo parseId(String id) {
    String[] p = id.split("-");
    if (p.length < 5 || !"VD".equals(p[0])) return new VdInfo(id, "", "", "", "", "", "");
    return new VdInfo(id, p[1], roadLabel(p[1]), p[2], dirLabel(p[2]), p[3], p[4]);
  }

  private static String roadLabel(String road) {
    Matcher m = ROAD.matcher(road);
    if (!m.matches()) return road;
    if ("N".equals(m.group(1))) return "國" + m.group(2) + m.group(3);
    if ("T".equals(m.group(1))) return "台" + m.group(2) + m.group(3);
    return road;
  }

  private static String dirLabel(String dir) {
    return switch (dir) {
      case "S" -> "南下";
      case "N" -> "北上";
      case "E" -> "東向";
      case "W" -> "西向";
      default -> dir;
    };
  }

  private static final List<String> DIR_ORDER = List.of("S", "N", "E", "W");

  private static int roadRank(String road) {
    Matcher m = ROAD.matcher(road);
    if (!m.matches()) return Integer.MAX_VALUE;
    int base = "N".equals(m.group(1)) ? 0 : "T".equals(m.group(1)) ? 100_000 : 200_000;
    return base + Integer.parseInt(m.group(2)) * 10 + (m.group(3).isEmpty() ? 0 : 1 + m.group(3).charAt(0) - 'A');
  }

  private static double kmValue(String km) {
    try {
      return Double.parseDouble(km);
    } catch (NumberFormatException e) {
      return Double.MAX_VALUE;
    }
  }

  /** 道路（國道在前、依號碼）→ 方向（南、北、東、西）→ 里程 → 代碼。 */
  static final Comparator<VdInfo> VD_ORDER = Comparator.<VdInfo>comparingInt(v -> roadRank(v.road()))
      .thenComparing(VdInfo::road)
      .thenComparingInt(v -> DIR_ORDER.contains(v.dir()) ? DIR_ORDER.indexOf(v.dir()) : DIR_ORDER.size())
      .thenComparing(VdInfo::dir)
      .thenComparingDouble(v -> kmValue(v.km()))
      .thenComparing(VdInfo::id);

  /** 車道代碼：都是數字時依數值，否則依文字。 */
  static final Comparator<String> LANE_ORDER = (a, b) -> {
    try {
      int c = Integer.compare(Integer.parseInt(a), Integer.parseInt(b));
      if (c != 0) return c;
    } catch (NumberFormatException e) {
      // 不是數字：依文字
    }
    return a.compareTo(b);
  };

  /** 路段：國道 → 方向代碼 → 起點里程 → 終點里程。 */
  static final Comparator<String> SECTION_ORDER = Comparator.<String>comparingLong(k -> num(k, 0))
      .thenComparing(k -> k.split("\\|")[1])
      .thenComparingLong(k -> num(k, 2))
      .thenComparingLong(k -> num(k, 3))
      .thenComparing(k -> k);

  private static long num(String key, int i) {
    String[] p = key.split("\\|");
    try {
      return Long.parseLong(p[i]);
    } catch (NumberFormatException | ArrayIndexOutOfBoundsException e) {
      return Long.MAX_VALUE;
    }
  }
}
