package tw.org.ncree.teles.airms.status;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import tw.org.ncree.teles.airms.backup.BackupService;
import tw.org.ncree.teles.airms.db.Db;
import tw.org.ncree.teles.airms.db.MonthlyStore;
import tw.org.ncree.teles.airms.db.Series;
import tw.org.ncree.teles.airms.feed.FeedKind;
import tw.org.ncree.teles.airms.settings.SettingsService;

/**
 * 抓取狀態（內部用）：各來源在什麼時段沒有抓到資料、為什麼。
 * <p>
 * 依據：程式啟停紀錄（core.db service_run，永久保存）、抓取紀錄月檔（feedlog 的 feed_attempt，依保留月數）、
 * 系統設定的修改紀錄（來源停用期間）。開頁時當場計算，不另外存表。
 * <p>
 * 中斷種類：
 * <ul>
 *   <li>DOWN 系統停機：兩次執行之間的空檔（全部來源）</li>
 *   <li>DISABLED 來源停用、NO_RECORD 沒有抓取紀錄：系統在跑，但超過 max(5 分鐘, 3 倍抓取間隔) 沒有抓取</li>
 *   <li>FAIL 抓取失敗（連線、逾時、HTTP 錯誤）、REJECTED 內容被拒收（XML 不完整或格式錯誤）、LOCAL 本機寫入失敗：
 *       從第一次失敗到下一次成功</li>
 *   <li>STALE 來源沒更新：抓取都成功，但檔頭時間超過門檻（系統設定，VD 15 分、路段與 RMS 5 分）沒有前進</li>
 * </ul>
 * 「有資料時間比例」＝資料時間落後不超過門檻的時間佔比（停機、抓不到、來源沒更新都算沒有）。
 */
public final class FeedHealthService {
  private static final Logger log = LogManager.getLogger(FeedHealthService.class);

  public static final long MAX_RANGE_MS = 93L * 24 * 3_600_000L;
  private static final long MIN = 60_000L;
  private static final long LOOKBACK_MS = 6 * 3_600_000L;
  /** 兩次執行之間超過這個時間才算停機（重新啟動通常幾秒）。 */
  private static final long DOWN_MIN_MS = 2 * MIN;
  private static final long MERGE_GAP_MS = 2 * MIN;
  private static final int REASON_MAX = 120;

  public enum Type { DOWN, DISABLED, NO_RECORD, FAIL, REJECTED, LOCAL, STALE }

  /** 一次抓取：開始、結束、結果、HTTP 狀態、錯誤、檔頭時間（沒有為 null）。 */
  record Attempt(long start, long finish, String outcome, Integer http, String error, Long feedMs) {
    boolean success() {
      return "OK".equals(outcome) || "PARTIAL".equals(outcome) || "UNCHANGED".equals(outcome);
    }

    Type failType() {
      return switch (outcome) {
        case "REJECTED" -> Type.REJECTED;
        case "ARCHIVE_FAILED", "DB_FAILED" -> Type.LOCAL;
        default -> Type.FAIL;
      };
    }
  }

  /** 一段中斷；kind 為 null 表示全部來源（系統停機）。 */
  record Incident(FeedKind kind, Type type, long from, long to, boolean ongoing, int count, String reason) {
    long length() {
      return to - from;
    }
  }

  private record Span(long from, long to) { }

  private final Vertx vertx;
  private final Db core;
  private final MonthlyStore feedlog;
  private final BackupService backup;
  private final SettingsService settings;
  private final Supplier<JsonObject> current;
  private final boolean live;
  private final LongSupplier clock;

  /**
   * @param backup 備份（SD 卡上已刪除的抓取紀錄月份從外接硬碟讀）；null 表示不使用
   * @param current 各來源目前狀態（首頁的資料來源狀態）
   * @param live true：這台正在抓資料，最後一次執行持續到現在；false（分析模式）：執行紀錄只到最後一次心跳
   */
  public FeedHealthService(Vertx vertx, Db core, MonthlyStore feedlog, BackupService backup, SettingsService settings,
                           Supplier<JsonObject> current, boolean live, LongSupplier clock) {
    this.vertx = vertx;
    this.core = core;
    this.feedlog = feedlog;
    this.backup = backup;
    this.settings = settings;
    this.current = current;
    this.live = live;
    this.clock = clock;
  }

  /** 每格的長度：2 天內 10 分鐘、8 天內 1 小時，再長 6 小時。 */
  public static long bucketMs(long rangeMs) {
    if (rangeMs <= 2 * 24 * 3_600_000L) return 10 * MIN;
    if (rangeMs <= 8 * 24 * 3_600_000L) return 60 * MIN;
    return 360 * MIN;
  }

  // ---------------------------------------------------------------- 讀資料

  private record Inputs(List<Span> runs, Map<FeedKind, List<long[]>> enabledChanges, Map<FeedKind, Boolean> enabledBefore) { }

  private Future<Inputs> loadCore() {
    return core.run(c -> {
      List<long[]> raw = new ArrayList<>();
      try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
          "SELECT started_at_ms, last_heartbeat_ms, stopped_at_ms FROM service_run ORDER BY started_at_ms")) {
        while (rs.next()) {
          long started = rs.getLong(1);
          long heartbeat = rs.getLong(2);
          long stopped = rs.getLong(3);
          boolean noStop = rs.wasNull();         // 強制結束、當機、斷電：以最後心跳為準
          raw.add(new long[] {started, noStop ? heartbeat : stopped});
        }
      }
      List<Span> runs = new ArrayList<>();
      for (int i = 0; i < raw.size(); i++) {
        long end = raw.get(i)[1];
        if (live && i == raw.size() - 1) end = Math.max(end, clock.getAsLong());
        runs.add(new Span(raw.get(i)[0], end));
      }
      Map<FeedKind, List<long[]>> changes = new EnumMap<>(FeedKind.class);
      Map<FeedKind, Boolean> before = new EnumMap<>(FeedKind.class);
      try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT at_ms, target, detail_json "
          + "FROM audit_log WHERE action IN ('SETTING_UPDATE', 'SETTING_RESET') AND target LIKE 'feeds.%.enabled' "
          + "ORDER BY at_ms")) {
        while (rs.next()) {
          for (FeedKind k : FeedKind.values()) {
            if (!SettingsService.feedKey(k, "enabled").equals(rs.getString(2))) continue;
            JsonObject d;
            try {
              d = new JsonObject(rs.getString(3));
            } catch (RuntimeException e) {
              continue;
            }
            before.putIfAbsent(k, !"false".equals(String.valueOf(d.getValue("from"))));
            changes.computeIfAbsent(k, x -> new ArrayList<>())
                .add(new long[] {rs.getLong(1), "false".equals(String.valueOf(d.getValue("to"))) ? 0 : 1});
          }
        }
      }
      return new Inputs(runs, changes, before);
    });
  }

  private static Connection openReadOnly(Path file) throws SQLException {
    Properties p = new Properties();
    p.setProperty("open_mode", "1");
    Connection c = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath(), p);
    try (Statement st = c.createStatement()) {
      st.execute("PRAGMA busy_timeout=10000");
      st.execute(Db.TEMP_STORE_MEMORY);
    } catch (SQLException | RuntimeException e) {
      c.close();
      throw e;
    }
    return c;
  }

  private Path monthFile(YearMonth m) {
    if (feedlog.exists(m)) return feedlog.file(m);
    return backup == null ? null : backup.monthCopy(Series.FEEDLOG, m);
  }

  /** 讀 [from, to) 的抓取紀錄；沒有月檔的時段放進 unknown。 */
  private Map<FeedKind, List<Attempt>> attempts(long from, long to, Set<FeedKind> only, List<Span> unknown)
      throws SQLException {
    Map<FeedKind, List<Attempt>> out = new EnumMap<>(FeedKind.class);
    for (FeedKind k : FeedKind.values()) out.put(k, new ArrayList<>());
    if (only.isEmpty()) return out;
    // 只讀要的來源（用得到 (source, started_at_ms) 索引），不把三種來源全讀出來再丟掉
    List<FeedKind> kinds = new ArrayList<>(only);
    String inList = String.join(",", java.util.Collections.nCopies(kinds.size(), "?"));
    for (YearMonth m = MonthlyStore.monthOf(from); !m.isAfter(MonthlyStore.monthOf(to - 1)); m = m.plusMonths(1)) {
      long a = Math.max(from, MonthlyStore.startOf(m));
      long b = Math.min(to, MonthlyStore.startOf(m.plusMonths(1)));
      Path file = monthFile(m);
      if (file == null) {
        unknown.add(new Span(a, b));
        continue;
      }
      try (Connection c = openReadOnly(file); PreparedStatement ps = c.prepareStatement("SELECT source, started_at_ms, "
          + "finished_at_ms, outcome, http_status, error, feed_time_ms FROM feed_attempt "
          + "WHERE source IN (" + inList + ") AND started_at_ms >= ? AND started_at_ms < ? ORDER BY started_at_ms")) {
        int i = 1;
        for (FeedKind k : kinds) ps.setString(i++, k.key());
        ps.setLong(i++, a);
        ps.setLong(i, b);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            FeedKind k = kind(rs.getString(1));
            if (k == null || !only.contains(k)) continue;
            int http = rs.getInt(5);
            Integer httpOrNull = rs.wasNull() ? null : http;
            long feed = rs.getLong(7);
            Long feedOrNull = rs.wasNull() ? null : feed;
            out.get(k).add(new Attempt(rs.getLong(2), rs.getLong(3), rs.getString(4), httpOrNull, rs.getString(6),
                feedOrNull));
          }
        }
      }
    }
    return out;
  }

  private static FeedKind kind(String key) {
    for (FeedKind k : FeedKind.values()) if (k.key().equals(key)) return k;
    return null;
  }

  // ---------------------------------------------------------------- 報表

  /** 抓取狀態頁：[fromMs, toMs) 的目前狀態、時間軸、中斷清單、每日統計。 */
  public Future<JsonObject> report(long fromMs, long toMs) {
    Set<FeedKind> all = Set.of(FeedKind.values());
    return loadCore().compose(in -> vertx.executeBlocking(() -> build(in, fromMs, toMs, all), false));
  }

  /** 最近 [now - rangeMs, now) 的中斷（首頁提醒、RMS 下載頁用）。 */
  public Future<List<Incident>> incidents(long rangeMs, Set<FeedKind> only) {
    long now = clock.getAsLong();
    return loadCore().compose(in -> vertx.executeBlocking(() -> compute(in, now - rangeMs, now, only).incidents, false));
  }

  /** 來源中斷（不含系統停機）：開始、結束、中文種類。 */
  public record Gap(long fromMs, long toMs, String label) { }

  /** 某來源最近 rangeMs 內、至少 minMs 的中斷（不含系統停機，停機另由啟停紀錄列出），最新的在前、最多 5 段。 */
  public Future<List<Gap>> sourceGaps(FeedKind k, long rangeMs, long minMs) {
    return incidents(rangeMs, Set.of(k)).map(list -> {
      List<Gap> out = new ArrayList<>();
      for (Incident i : list) {
        if (i.kind() != k || i.length() < minMs) continue;
        out.add(new Gap(i.from(), i.to(), label(i.type())));
        if (out.size() == 5) break;
      }
      return out;
    });
  }

  public static String label(Type t) {
    return switch (t) {
      case DOWN -> "系統停機";
      case DISABLED -> "來源停用";
      case NO_RECORD -> "沒有抓取紀錄";
      case FAIL -> "抓取失敗";
      case REJECTED -> "內容被拒收";
      case LOCAL -> "本機寫入失敗";
      case STALE -> "來源沒更新";
    };
  }

  /** 首頁提醒：最近 24 小時各來源的中斷次數與時間（系統停機另計）。 */
  public Future<JsonObject> summary24h() {
    return incidents(24 * 3_600_000L, Set.of(FeedKind.values())).map(list -> {
      JsonObject out = new JsonObject();
      for (Incident i : list) {
        String key = i.kind() == null ? "system" : i.kind().key();
        JsonObject o = out.getJsonObject(key);
        if (o == null) {
          o = new JsonObject().put("label", i.kind() == null ? "系統停機" : i.kind().label()).put("count", 0)
              .put("minutes", 0L);
          out.put(key, o);
        }
        o.put("count", o.getInteger("count") + 1).put("minutes", o.getLong("minutes") + Math.round(i.length() / 60000.0));
      }
      return out;
    });
  }

  private static final class Computed {
    final List<Incident> incidents = new ArrayList<>();
    final List<Span> down = new ArrayList<>();
    final List<Span> unknown = new ArrayList<>();
    final Map<FeedKind, List<Attempt>> attempts = new EnumMap<>(FeedKind.class);
    final Map<FeedKind, List<Span>> rawStale = new EnumMap<>(FeedKind.class);
    final Map<FeedKind, List<Incident>> bySource = new EnumMap<>(FeedKind.class);
    long end;
  }

  private Computed compute(Inputs in, long from, long to, Set<FeedKind> only) throws SQLException {
    Computed r = new Computed();
    long now = clock.getAsLong();
    long end = Math.min(to, now);
    r.end = end;
    for (FeedKind k : only) {
      r.attempts.put(k, new ArrayList<>());
      r.rawStale.put(k, new ArrayList<>());
      r.bySource.put(k, new ArrayList<>());
    }
    if (end <= from) return r;        // 整段都在未來：沒有可判斷的時間
    // 系統第一次啟動以前：還沒開始收集，不算停機（和沒有抓取紀錄月檔一樣標為不明）
    long cursor = from;
    if (in.runs().isEmpty()) {
      r.unknown.add(new Span(from, end));
      cursor = end;
    } else if (in.runs().get(0).from() > from) {
      cursor = Math.min(end, in.runs().get(0).from());
      r.unknown.add(new Span(from, cursor));
    }
    // 系統停機：執行期間的補集
    for (Span s : in.runs()) {
      if (s.to() <= cursor) continue;
      if (s.from() >= end) break;
      if (s.from() - cursor >= DOWN_MIN_MS) r.down.add(new Span(cursor, Math.min(s.from(), end)));
      cursor = Math.max(cursor, s.to());
    }
    boolean tailDown = live && end - cursor >= DOWN_MIN_MS;
    if (tailDown) {
      r.down.add(new Span(cursor, end));
    } else if (!live && end > cursor) {
      // 分析模式：這台不抓資料，執行紀錄是複製過來的；最後一次執行之後不是「停機」，是沒有紀錄
      r.unknown.add(new Span(cursor, end));
    }
    for (int i = 0; i < r.down.size(); i++) {
      Span d = r.down.get(i);
      // 持續中：最後一段一直到查詢結束都沒有執行紀錄（分析模式下停機後就沒有紀錄，不標持續中）
      boolean ongoing = live && tailDown && i == r.down.size() - 1 && end >= now;
      r.incidents.add(new Incident(null, Type.DOWN, d.from(), d.to(), ongoing, 0, null));
    }

    List<Span> noFile = new ArrayList<>();
    Map<FeedKind, List<Attempt>> att = attempts(from - LOOKBACK_MS, end, only, noFile);
    r.unknown.addAll(clip(noFile, from, end));
    for (FeedKind k : only) {
      List<Attempt> list = att.get(k);
      List<Incident> inc = new ArrayList<>();
      long staleMs = settings.feedStaleMinutes(k) * MIN;
      long gapMs = Math.max(5 * MIN, 3L * settings.feedIntervalSeconds(k) * 1000);

      // 沒有抓取紀錄（扣掉停機與沒有抓取紀錄月檔的時段）
      long prev = from;
      for (Attempt a : list) {
        if (a.start() < from) {
          prev = Math.max(prev, a.finish());
          continue;
        }
        if (a.start() - prev > gapMs) addNoRecord(inc, k, in, prev, a.start(), r, false);
        prev = Math.max(prev, a.finish());
      }
      if (end - prev > gapMs) addNoRecord(inc, k, in, prev, end, r, true);

      // 抓取失敗、拒收、本機寫入失敗：從第一次失敗到下一次成功；中間遇到停機（或沒有抓取紀錄月檔）就在最後一次抓取結束，
      // 停機的時間由「系統停機」那一筆表示，不重複算成抓取失敗
      List<Span> breaks = new ArrayList<>(r.down);
      breaks.addAll(r.unknown);
      Attempt first = null;
      Attempt lastSeen = null;
      int n = 0;
      Map<String, Integer> reasons = new HashMap<>();
      Map<Type, Integer> types = new EnumMap<>(Type.class);
      for (Attempt a : list) {
        if (a.start() < from) continue;
        if (first != null && lastSeen != null && overlap(breaks, lastSeen.finish(), a.start()) > 0) {
          inc.add(new Incident(k, majority(types), first.start(), Math.max(lastSeen.finish(), first.start() + 1000),
              false, n, majority(reasons)));
          first = null;
          n = 0;
          reasons.clear();
          types.clear();
        }
        lastSeen = a;
        if (!a.success()) {
          if (first == null) first = a;
          n++;
          types.merge(a.failType(), 1, Integer::sum);
          reasons.merge(reason(a), 1, Integer::sum);
        } else if (first != null) {
          inc.add(new Incident(k, majority(types), first.start(), a.start(), false, n, majority(reasons)));
          first = null;
          n = 0;
          reasons.clear();
          types.clear();
        }
      }
      if (first != null) {
        Attempt last = list.get(list.size() - 1);
        // 持續中：最後一次抓取仍失敗，而且之後沒有停機、也還在正常的抓取間隔內
        boolean ongoing = overlap(breaks, last.finish(), end) == 0 && end - last.finish() <= gapMs;
        inc.add(new Incident(k, majority(types), first.start(), Math.max(last.finish(), first.start() + 1000), ongoing, n,
            majority(reasons)));
      }

      // 來源沒更新：檔頭時間超過門檻沒前進（只列抓取正常的時段）
      List<Span> stale = new ArrayList<>();
      Long lastFeed = null;
      for (Attempt a : list) {
        if (!a.success() || a.feedMs() == null) continue;
        if (lastFeed == null) {
          if (a.start() >= from && a.start() - from > staleMs) stale.add(new Span(from, a.start()));
          lastFeed = a.feedMs();
          continue;
        }
        if (a.feedMs() > lastFeed) {
          if (a.start() > lastFeed + staleMs) stale.add(new Span(lastFeed + staleMs, a.start()));
          lastFeed = a.feedMs();
        }
      }
      if (lastFeed == null) {
        stale.add(new Span(from, end));
      } else if (end > lastFeed + staleMs) {
        stale.add(new Span(lastFeed + staleMs, end));
      }
      List<Span> rawStale = union(clip(stale, from, end));
      r.rawStale.put(k, rawStale);
      List<Span> covered = new ArrayList<>(r.down);
      covered.addAll(r.unknown);
      for (Incident i : inc) covered.add(new Span(i.from(), i.to()));
      for (Span s : subtract(rawStale, covered)) {
        if (s.to() - s.from() < 2 * MIN) continue;     // 重新啟動後第一輪抓到以前的幾十秒不列
        inc.add(new Incident(k, Type.STALE, s.from(), s.to(), s.to() >= end, 0, "資料時間超過 "
            + settings.feedStaleMinutes(k) + " 分鐘沒有前進"));
      }

      List<Incident> merged = merge(inc);
      r.bySource.put(k, merged);
      r.incidents.addAll(merged);
      List<Attempt> inRange = new ArrayList<>();
      for (Attempt a : list) if (a.start() >= from) inRange.add(a);
      r.attempts.put(k, inRange);
    }
    r.incidents.sort(Comparator.comparingLong(Incident::from).reversed());
    return r;
  }

  /** 沒有抓取紀錄的時段：扣掉停機與沒有月檔的時段；依設定修改紀錄判斷是不是來源停用。 */
  private void addNoRecord(List<Incident> inc, FeedKind k, Inputs in, long a, long b, Computed r, boolean ongoing) {
    List<Span> covered = new ArrayList<>(r.down);
    covered.addAll(r.unknown);
    for (Span s : subtract(List.of(new Span(a, b)), covered)) {
      if (s.to() - s.from() < MIN) continue;
      boolean enabled = enabledAt(in, k, (s.from() + s.to()) / 2);
      inc.add(new Incident(k, enabled ? Type.NO_RECORD : Type.DISABLED, s.from(), s.to(), ongoing && s.to() >= b,
          0, enabled ? "系統在執行但沒有抓取（可能剛停用又啟用，或排程異常）" : "系統設定停用這個來源"));
    }
  }

  private boolean enabledAt(Inputs in, FeedKind k, long t) {
    List<long[]> ch = in.enabledChanges().get(k);
    if (ch == null || ch.isEmpty()) return settings.feedEnabled(k);
    Boolean state = in.enabledBefore().get(k);
    boolean v = state == null || state;
    for (long[] c : ch) {
      if (c[0] > t) break;
      v = c[1] == 1;
    }
    return v;
  }

  private static String reason(Attempt a) {
    String e = a.error() == null || a.error().isBlank() ? (a.http() == null ? a.outcome() : "HTTP " + a.http()) : a.error();
    e = e.replaceAll("\\s+", " ").strip();
    return e.length() > REASON_MAX ? e.substring(0, REASON_MAX) + "…" : e;
  }

  private static <T> T majority(Map<T, Integer> counts) {
    T best = null;
    int n = -1;
    for (Map.Entry<T, Integer> e : counts.entrySet()) {
      if (e.getValue() > n) {
        best = e.getKey();
        n = e.getValue();
      }
    }
    return best;
  }

  /** 同一來源、同一種類、相隔 2 分鐘內的合成一筆（次數相加）。 */
  static List<Incident> merge(List<Incident> list) {
    List<Incident> sorted = new ArrayList<>(list);
    sorted.sort(Comparator.comparingLong(Incident::from));
    List<Incident> out = new ArrayList<>();
    for (Incident i : sorted) {
      Incident last = null;
      for (int j = out.size() - 1; j >= 0; j--) {
        if (out.get(j).type() == i.type()) {
          last = out.get(j);
          break;
        }
      }
      if (last != null && i.from() - last.to() <= MERGE_GAP_MS) {
        out.set(out.indexOf(last), new Incident(last.kind(), last.type(), last.from(), Math.max(last.to(), i.to()),
            i.ongoing() || last.ongoing(), last.count() + i.count(), last.reason() != null ? last.reason() : i.reason()));
      } else {
        out.add(i);
      }
    }
    return out;
  }

  /** 合併重疊或相連的片段（依開始時間排序）。 */
  static List<Span> union(List<Span> list) {
    List<Span> sorted = new ArrayList<>(list);
    sorted.sort(Comparator.comparingLong(Span::from));
    List<Span> out = new ArrayList<>();
    for (Span s : sorted) {
      if (!out.isEmpty() && s.from() <= out.get(out.size() - 1).to()) {
        Span last = out.remove(out.size() - 1);
        out.add(new Span(last.from(), Math.max(last.to(), s.to())));
      } else {
        out.add(s);
      }
    }
    return out;
  }

  static List<Span> clip(List<Span> list, long from, long to) {
    List<Span> out = new ArrayList<>();
    for (Span s : list) {
      long a = Math.max(s.from(), from);
      long b = Math.min(s.to(), to);
      if (b > a) out.add(new Span(a, b));
    }
    return out;
  }

  /** list 扣掉 cut 之後剩下的片段。 */
  static List<Span> subtract(List<Span> list, List<Span> cut) {
    List<Span> cur = new ArrayList<>(list);
    for (Span c : cut) {
      List<Span> next = new ArrayList<>();
      for (Span s : cur) {
        if (c.to() <= s.from() || c.from() >= s.to()) {
          next.add(s);
          continue;
        }
        if (c.from() > s.from()) next.add(new Span(s.from(), c.from()));
        if (c.to() < s.to()) next.add(new Span(c.to(), s.to()));
      }
      cur = next;
    }
    return cur;
  }

  static long overlap(List<Span> list, long a, long b) {
    long sum = 0;
    for (Span s : list) sum += Math.max(0, Math.min(s.to(), b) - Math.max(s.from(), a));
    return sum;
  }

  private JsonObject build(Inputs in, long from, long to, Set<FeedKind> only) throws SQLException {
    Computed r = compute(in, from, to, only);
    long now = clock.getAsLong();
    long bucket = bucketMs(to - from);
    JsonObject out = new JsonObject().put("fromMs", from).put("toMs", to).put("nowMs", now).put("bucketMs", bucket)
        .put("current", current == null ? null : current.get());
    out.put("firstRunMs", in.runs().isEmpty() ? null : in.runs().get(0).from());
    JsonArray unknown = new JsonArray();
    for (Span s : r.unknown) unknown.add(new JsonObject().put("fromMs", s.from()).put("toMs", s.to()));
    out.put("unknown", unknown);
    JsonObject thresholds = new JsonObject();
    for (FeedKind k : only) thresholds.put(k.key(), settings.feedStaleMinutes(k));
    out.put("staleMinutes", thresholds);

    // 時間軸
    JsonObject timeline = new JsonObject();
    JsonArray sys = new JsonArray();
    List<Span> runsClip = clip(in.runs(), from, to);
    for (long b = from; b < to; b += bucket) {
      long e = Math.min(b + bucket, to);
      if (b >= now) {
        sys.add("future");
        continue;
      }
      long len = Math.min(e, now) - b;
      long downMs = overlap(r.down, b, Math.min(e, now));
      sys.add(downMs == 0 ? "up" : downMs * 2 >= len ? "down" : "partial");
    }
    timeline.put("system", sys);
    for (FeedKind k : only) {
      JsonArray cells = new JsonArray();
      List<Attempt> list = r.attempts.get(k);
      List<Incident> inc = r.bySource.get(k);
      int p = 0;
      for (long b = from; b < to; b += bucket) {
        long e = Math.min(b + bucket, to);
        if (b >= now) {
          cells.add(new JsonObject().put("s", "future"));
          continue;
        }
        long len = Math.min(e, now) - b;
        Map<String, Integer> counts = new LinkedHashMap<>();
        while (p < list.size() && list.get(p).start() < e) {
          if (list.get(p).start() >= b) counts.merge(list.get(p).outcome(), 1, Integer::sum);
          p++;
        }
        int total = counts.values().stream().mapToInt(Integer::intValue).sum();
        int ok = counts.getOrDefault("OK", 0) + counts.getOrDefault("PARTIAL", 0) + counts.getOrDefault("UNCHANGED", 0);
        long downMs = overlap(r.down, b, b + len);
        long unknownMs = overlap(r.unknown, b, b + len);
        String s;
        if (unknownMs * 2 >= len) s = "unknown";
        else if (downMs * 2 >= len) s = "down";
        else if (typeOverlap(inc, Type.DISABLED, b, b + len) * 2 >= len) s = "disabled";
        else if (typeOverlap(inc, Type.NO_RECORD, b, b + len) * 2 >= len) s = "none";
        else if (total > 0 && ok == 0) s = "fail";
        else if (typeOverlap(inc, Type.STALE, b, b + len) > 0) s = "stale";
        else if (total > ok || counts.containsKey("PARTIAL") || downMs > 0) s = "warn";
        else s = "ok";
        JsonObject cell = new JsonObject().put("s", s).put("n", total);
        for (Map.Entry<String, Integer> c : counts.entrySet()) cell.put(c.getKey(), c.getValue());
        long staleMin = typeOverlap(inc, Type.STALE, b, b + len) / MIN;
        if (staleMin > 0) cell.put("staleMin", staleMin);
        cells.add(cell);
      }
      timeline.put(k.key(), cells);
    }
    out.put("timeline", timeline);
    if (runsClip.isEmpty()) out.put("noRuns", true);

    // 中斷清單
    JsonArray incidents = new JsonArray();
    for (Incident i : r.incidents) {
      incidents.add(new JsonObject().put("source", i.kind() == null ? "system" : i.kind().key())
          .put("type", i.type().name()).put("fromMs", i.from()).put("toMs", i.to()).put("ongoing", i.ongoing())
          .put("count", i.count()).put("reason", i.reason()));
    }
    out.put("incidents", incidents);

    // 每日統計
    JsonArray days = new JsonArray();
    LocalDate d0 = Instant.ofEpochMilli(from).atZone(MonthlyStore.TAIPEI).toLocalDate();
    for (LocalDate d = d0; ; d = d.plusDays(1)) {
      long a = Math.max(from, d.atStartOfDay(MonthlyStore.TAIPEI).toInstant().toEpochMilli());
      ZonedDateTime next = d.plusDays(1).atStartOfDay(MonthlyStore.TAIPEI);
      long b = Math.min(r.end, next.toInstant().toEpochMilli());
      if (a >= r.end || a >= to) break;
      for (FeedKind k : only) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        Set<Long> feeds = new HashSet<>();
        for (Attempt t : r.attempts.get(k)) {
          if (t.start() < a || t.start() >= b) continue;
          counts.merge(t.outcome(), 1, Integer::sum);
          if (t.feedMs() != null && ("OK".equals(t.outcome()) || "PARTIAL".equals(t.outcome()))) feeds.add(t.feedMs());
        }
        long unknownMs = overlap(union(r.unknown), a, b);
        long known = b - a - unknownMs;
        long staleMs = overlap(subtract(r.rawStale.get(k), r.unknown), a, b);
        int incidentsN = 0;
        for (Incident i : r.bySource.get(k)) if (i.from() < b && i.to() > a) incidentsN++;
        for (Incident i : r.incidents) if (i.kind() == null && i.from() < b && i.to() > a) incidentsN++;
        JsonObject o = new JsonObject().put("date", d.toString()).put("source", k.key())
            .put("attempts", counts.values().stream().mapToInt(Integer::intValue).sum())
            .put("newPeriods", feeds.size()).put("incidents", incidentsN)
            .put("freshPct", known <= 0 ? null : Math.round(1000.0 * Math.max(0, known - Math.min(known, staleMs)) / known) / 10.0);
        for (Map.Entry<String, Integer> c : counts.entrySet()) o.put(c.getKey(), c.getValue());
        days.add(o);
      }
    }
    out.put("days", days);
    return out;
  }

  private static long typeOverlap(List<Incident> inc, Type t, long a, long b) {
    long sum = 0;
    for (Incident i : inc) if (i.type() == t) sum += Math.max(0, Math.min(i.to(), b) - Math.max(i.from(), a));
    return sum;
  }
}
