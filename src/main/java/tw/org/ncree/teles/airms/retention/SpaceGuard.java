package tw.org.ncree.teles.airms.retention;

import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import tw.org.ncree.teles.airms.backup.BackupService;
import tw.org.ncree.teles.airms.db.MonthlyStore;
import tw.org.ncree.teles.airms.db.Series;
import tw.org.ncree.teles.airms.storage.DayDirs;

/**
 * 資料目錄空間保護。最高原則：硬碟滿了程式也不能掛掉。
 * <ul>
 *   <li>剩餘空間低於「提前清除門檻」：由舊到新刪除<b>已備份</b>的資料，即使還在保留期限內，
 *       直到回到門檻以上。先刪原始 XML（日期資料夾），再刪月檔（舊月份優先）。未啟用備份（測試機）時全部可刪。</li>
 *   <li>低於「緊急門檻」：上一步刪完仍不夠，連<b>未備份</b>的也由舊到新刪，直到回到緊急門檻以上。</li>
 *   <li>刪到不能再刪仍低於緊急門檻：暫停寫入歷史資料與原始 XML（{@link #paused()}），
 *       空間回到緊急門檻＋1% 以上時自動恢復。</li>
 *   <li>永遠不刪：今天與昨天的原始 XML、本月與上個月的月檔、core.db。</li>
 * </ul>
 * 執行中每 10 分鐘由 {@link RetentionVerticle} 檢查；程式啟動時另在開資料庫之前做一次緊急檢查
 * （{@link #startupCheck}），磁碟已滿時重新啟動也起得來。
 */
public final class SpaceGuard {
  private static final Logger log = LogManager.getLogger(SpaceGuard.class);

  public enum Level { OK, CLEANUP, EMERGENCY }

  public record Usage(long totalBytes, long freeBytes) {
    public double freePercent() {
      return totalBytes > 0 ? freeBytes * 100.0 / totalBytes : 0;
    }
  }

  @FunctionalInterface
  public interface Probe {
    Usage measure(Path dir) throws IOException;
  }

  /** 實際磁碟：一般使用者可用的空間（ext4 保留給 root 的部分不算）。 */
  public static final Probe FILE_STORE = dir -> {
    FileStore fs = Files.getFileStore(dir);
    return new Usage(fs.getTotalSpace(), fs.getUsableSpace());
  };

  /**
   * 一個可刪除的單位：一個來源一天的原始 XML（series 為 null），或一個月檔。
   * doneKey 為 core.db backup_done 的鍵（已備份的才有記錄）。
   */
  public record Candidate(Series series, YearMonth month, String source, LocalDate day, Path path, String doneKey) {
    boolean isMonth() {
      return series != null;
    }

    String label() {
      return isMonth() ? series.fileName(month) : "原始 XML " + source + " " + day;
    }
  }

  @FunctionalInterface
  public interface Deleter {
    void delete(Candidate c) throws Exception;
  }

  /** 一次檢查的結果。 */
  public record Result(Level level, double freePercent, List<String> deleted, boolean paused) { }

  private final Path dataRoot;
  private final Probe probe;
  private volatile boolean paused;
  private volatile Level level = Level.OK;
  private volatile long checkedAtMs;
  private volatile String lastAction;
  private volatile long lastActionAtMs;

  public SpaceGuard(Path dataRoot, Probe probe) {
    this.dataRoot = dataRoot;
    this.probe = probe;
  }

  /** 是否暫停寫入歷史資料與原始 XML（空間不足、已無可刪的資料）。 */
  public boolean paused() {
    return paused;
  }

  public static Level level(double freePercent, int cleanupPercent, int emergencyPercent) {
    if (freePercent < emergencyPercent) return Level.EMERGENCY;
    if (freePercent < cleanupPercent) return Level.CLEANUP;
    return Level.OK;
  }

  /** 目前空間（worker 執行緒）。 */
  public Usage measure() throws IOException {
    return probe.measure(dataRoot);
  }

  /** 不需要刪任何東西也不需要改變暫停狀態時為 true（呼叫端可省略讀取備份紀錄與列出候選）。 */
  public boolean quiet(Usage u, int cleanupPercent, int emergencyPercent, long nowMs) {
    Level l = level(u.freePercent(), cleanupPercent, emergencyPercent);
    if (l == Level.OK && !paused) {
      record(l, nowMs);
      return true;
    }
    return false;
  }

  /**
   * 可刪除的單位，依刪除順序排好：原始 XML（舊日期優先，今天與昨天除外）在前，
   * 月檔（舊月份優先，同月依 VD、路段、RMS、抓取紀錄；本月與上個月除外）在後。
   */
  public static List<Candidate> candidates(Path rawXmlRoot, Map<Series, Path> monthlyDirs, LocalDate today)
      throws IOException {
    List<Candidate> raw = new ArrayList<>();
    LocalDate keepRawFrom = today.minusDays(1);
    if (rawXmlRoot != null && Files.isDirectory(rawXmlRoot)) {
      try (var s = Files.list(rawXmlRoot)) {
        for (Path sourceDir : s.sorted().toList()) {
          if (!Files.isDirectory(sourceDir)) continue;
          String source = sourceDir.getFileName().toString();
          for (DayDirs.Day d : DayDirs.of(sourceDir)) {
            if (!d.date().isBefore(keepRawFrom)) continue;
            raw.add(new Candidate(null, null, source, d.date(), d.dir(), BackupService.xmlKind(source) + "|" + d.date()));
          }
        }
      }
    }
    raw.sort(Comparator.comparing(Candidate::day).thenComparing(Candidate::source));

    List<Candidate> months = new ArrayList<>();
    YearMonth keepMonthFrom = YearMonth.from(today).minusMonths(1);
    for (Series series : Series.values()) {
      Path dir = monthlyDirs.get(series);
      if (dir == null || !Files.isDirectory(dir)) continue;
      try (var s = Files.list(dir)) {
        for (Path f : s.toList()) {
          YearMonth m = series.monthOf(f.getFileName().toString());
          if (m == null || !Files.isRegularFile(f) || !m.isBefore(keepMonthFrom)) continue;
          months.add(new Candidate(series, m, null, null, f, BackupService.dbKind(series) + "|" + Series.unit(m)));
        }
      }
    }
    months.sort(Comparator.comparing(Candidate::month).thenComparing(c -> c.series().ordinal()));

    List<Candidate> out = new ArrayList<>(raw);
    out.addAll(months);
    return out;
  }

  /**
   * 檢查並視需要刪除、暫停或恢復（worker 執行緒，會阻塞）。
   * gated：啟用備份時，提前清除只刪 done 內有記錄（已備份）的單位。
   */
  public Result check(int cleanupPercent, int emergencyPercent, boolean gated, Set<String> done,
                      List<Candidate> candidates, Deleter deleter, long nowMs) throws IOException {
    Usage u = probe.measure(dataRoot);
    List<String> deleted = new ArrayList<>();
    Set<Candidate> gone = new HashSet<>();
    if (level(u.freePercent(), cleanupPercent, emergencyPercent) != Level.OK) {
      // 提前清除：只刪已備份的，回到提前清除門檻以上
      for (Candidate c : candidates) {
        if (u.freePercent() >= cleanupPercent) break;
        if (gated && !done.contains(c.doneKey())) continue;
        u = deleteOne(c, deleter, deleted, gone, u);
      }
      // 緊急：連未備份的也刪，回到緊急門檻以上
      for (Candidate c : candidates) {
        if (u.freePercent() >= emergencyPercent) break;
        if (gone.contains(c)) continue;
        u = deleteOne(c, deleter, deleted, gone, u);
      }
    }
    double pct = u.freePercent();
    Level l = level(pct, cleanupPercent, emergencyPercent);
    boolean wasPaused = paused;
    boolean nowPaused = wasPaused ? pct < emergencyPercent + 1 : l == Level.EMERGENCY;
    paused = nowPaused;
    record(l, nowMs);

    if (!deleted.isEmpty()) {
      int unbacked = gated ? (int) gone.stream().filter(c -> !done.contains(c.doneKey())).count() : 0;
      String msg = String.format("空間保護：剩餘空間不足，已刪除 %d 項舊資料%s，目前剩餘 %.1f%%：%s", deleted.size(),
          unbacked > 0 ? "（其中 " + unbacked + " 項未確認已備份）" : "", pct, String.join("、", deleted));
      if (unbacked > 0) log.error(msg);
      else log.warn(msg);
      action(String.format("已刪除 %d 項舊資料%s：%s", deleted.size(),
          unbacked > 0 ? "（其中 " + unbacked + " 項未確認已備份）" : "", summarize(deleted)), nowMs);
    }
    if (nowPaused && !wasPaused) {
      log.error(String.format("空間保護：剩餘空間 %.1f%% 低於緊急門檻 %d%%，已沒有可刪除的舊資料，暫停儲存歷史資料與原始 XML",
          pct, emergencyPercent));
      action(String.format("剩餘 %.1f%% 低於緊急門檻，已暫停儲存歷史資料與原始 XML", pct), nowMs);
    } else if (!nowPaused && wasPaused) {
      log.warn(String.format("空間保護：剩餘空間恢復到 %.1f%%，繼續儲存資料", pct));
      action(String.format("剩餘空間恢復到 %.1f%%，已繼續儲存資料", pct), nowMs);
    }
    return new Result(l, pct, deleted, nowPaused);
  }

  private Usage deleteOne(Candidate c, Deleter deleter, List<String> deleted, Set<Candidate> gone, Usage u)
      throws IOException {
    try {
      deleter.delete(c);
      deleted.add(c.label());
      gone.add(c);
    } catch (Exception e) {
      log.warn("空間保護：刪除 {} 失敗：{}", c.label(), e.getMessage());
      gone.add(c);   // 這一輪不再試
      return u;
    }
    return probe.measure(dataRoot);
  }

  /**
   * 啟動時、開資料庫之前的緊急檢查（worker 執行緒）：低於緊急門檻就由舊到新刪除（不論是否已備份），
   * 刪到回到緊急門檻以上為止；仍不足則先暫停寫入，等執行中的檢查再判斷。
   * 系統設定還沒讀取，門檻用 config.json 的預設值；高於緊急門檻時不刪，提前清除交給執行中的檢查。
   */
  public void startupCheck(int cleanupPercent, int emergencyPercent, Path rawXmlRoot, Map<Series, Path> monthlyDirs,
                           long nowMs) {
    try {
      Usage u = probe.measure(dataRoot);
      if (u.freePercent() >= emergencyPercent) {
        record(level(u.freePercent(), cleanupPercent, emergencyPercent), nowMs);
        return;
      }
      log.error(String.format("空間保護：啟動時剩餘空間只有 %.1f%%（緊急門檻 %d%%），先刪除最舊的資料", u.freePercent(),
          emergencyPercent));
      LocalDate today = Instant.ofEpochMilli(nowMs).atZone(MonthlyStore.TAIPEI).toLocalDate();
      // 還沒讀備份紀錄：全部當作未確認備份，只做緊急那一段（刪到回到緊急門檻以上為止）
      check(cleanupPercent, emergencyPercent, true, Set.of(), candidates(rawXmlRoot, monthlyDirs, today),
          SpaceGuard::deleteClosed, nowMs);
    } catch (IOException | RuntimeException e) {
      // 量不到空間也不能讓程式起不來；執行中的檢查會再試
      log.warn("空間保護：啟動時檢查失敗：{}", e.getMessage());
    }
  }

  /** 沒有開著連線時的刪除（啟動時）。 */
  static void deleteClosed(Candidate c) throws IOException {
    if (c.isMonth()) {
      RetentionService.deleteDbFile(c.path());
    } else {
      RetentionService.deleteDayDir(c.path());
    }
  }

  private static String summarize(List<String> deleted) {
    if (deleted.size() <= 4) return String.join("、", deleted);
    return String.join("、", deleted.subList(0, 3)) + " … " + deleted.get(deleted.size() - 1);
  }

  private void record(Level l, long nowMs) {
    level = l;
    checkedAtMs = nowMs;
  }

  private void action(String text, long nowMs) {
    lastAction = text;
    lastActionAtMs = nowMs;
  }

  /** 首頁用的狀態。 */
  public JsonObject toJson() {
    JsonObject o = new JsonObject().put("level", level.name()).put("paused", paused);
    if (checkedAtMs > 0) o.put("checkedAt", Instant.ofEpochMilli(checkedAtMs).toString());
    if (lastAction != null) {
      o.put("lastAction", lastAction).put("lastActionAt", Instant.ofEpochMilli(lastActionAtMs).toString());
    }
    return o;
  }
}
