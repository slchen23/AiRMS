package tw.org.ncree.teles.airms.retention;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import tw.org.ncree.teles.airms.backup.BackupService;
import tw.org.ncree.teles.airms.db.Series;

class SpaceGuardTest {
  static final LocalDate TODAY = LocalDate.of(2026, 11, 28);
  static final long NOW = 1_795_870_000_000L;

  /** 假磁碟：容量可調，剩餘＝容量－資料目錄內所有檔案大小。 */
  static final class Env {
    final Path data = Files.createTempDirectory("airms-guard");
    final Path raw = data.resolve("cache").resolve("xml_raw");
    final Map<Series, Path> dirs = new EnumMap<>(Series.class);
    final AtomicLong capacity = new AtomicLong();
    final SpaceGuard guard = new SpaceGuard(data, dir -> new SpaceGuard.Usage(capacity.get(), capacity.get() - used()));

    Env() throws IOException {
      for (Series s : Series.values()) {
        dirs.put(s, data.resolve("db").resolve(s.key()));
        Files.createDirectories(dirs.get(s));
      }
    }

    long used() throws IOException {
      try (Stream<Path> w = Files.walk(data)) {
        return w.filter(Files::isRegularFile).mapToLong(p -> p.toFile().length()).sum();
      }
    }

    void day(String source, LocalDate d, int bytes) throws IOException {
      Path dir = raw.resolve(source).resolve(String.format("%d/%02d/%02d", d.getYear(), d.getMonthValue(), d.getDayOfMonth()));
      Files.createDirectories(dir);
      Files.write(dir.resolve("x.xml.gz"), new byte[bytes]);
    }

    void month(Series s, YearMonth m, int bytes) throws IOException {
      Files.write(dirs.get(s).resolve(s.fileName(m)), new byte[bytes]);
    }

    boolean hasDay(String source, LocalDate d) {
      return Files.isDirectory(raw.resolve(source)
          .resolve(String.format("%d/%02d/%02d", d.getYear(), d.getMonthValue(), d.getDayOfMonth())));
    }

    boolean hasMonth(Series s, YearMonth m) {
      return Files.exists(dirs.get(s).resolve(s.fileName(m)));
    }

    /** vd 原始 XML 11/23～11/28 各 50 bytes；VD 月檔 2026-07～2026-11 各 100 bytes；共 800 bytes。 */
    Env standard() throws IOException {
      for (int i = 5; i >= 0; i--) day("vd", TODAY.minusDays(i), 50);
      for (int i = 4; i >= 0; i--) month(Series.VD, YearMonth.of(2026, 11).minusMonths(i), 100);
      return this;
    }

    SpaceGuard.Result check(int cleanup, int emergency, boolean gated, Set<String> done) throws IOException {
      return guard.check(cleanup, emergency, gated, done, SpaceGuard.candidates(raw, dirs, TODAY),
          SpaceGuard::deleteClosed, NOW);
    }
  }

  static String rawKey(String source, LocalDate d) {
    return BackupService.xmlKind(source) + "|" + d;
  }

  static String monthKey(Series s, YearMonth m) {
    return BackupService.dbKind(s) + "|" + Series.unit(m);
  }

  @Test
  void levels() {
    assertEquals(SpaceGuard.Level.OK, SpaceGuard.level(20, 20, 10));
    assertEquals(SpaceGuard.Level.CLEANUP, SpaceGuard.level(19.9, 20, 10));
    assertEquals(SpaceGuard.Level.EMERGENCY, SpaceGuard.level(9.9, 20, 10));
  }

  @Test
  void candidatesKeepRecentDataAndPutRawXmlFirst() throws Exception {
    Env env = new Env().standard();
    env.month(Series.RMS, YearMonth.of(2026, 7), 10);
    List<String> labels = SpaceGuard.candidates(env.raw, env.dirs, TODAY).stream()
        .map(SpaceGuard.Candidate::label).toList();
    assertEquals(List.of(
        "原始 XML vd 2026-11-23", "原始 XML vd 2026-11-24", "原始 XML vd 2026-11-25", "原始 XML vd 2026-11-26",
        Series.VD.fileName(YearMonth.of(2026, 7)), Series.RMS.fileName(YearMonth.of(2026, 7)),
        Series.VD.fileName(YearMonth.of(2026, 8)), Series.VD.fileName(YearMonth.of(2026, 9))), labels);
  }

  @Test
  void enoughSpaceDeletesNothing() throws Exception {
    Env env = new Env().standard();
    env.capacity.set(2000);   // 剩 60%
    SpaceGuard.Result r = env.check(20, 10, true, Set.of());
    assertTrue(r.deleted().isEmpty());
    assertEquals(SpaceGuard.Level.OK, r.level());
    assertFalse(env.guard.paused());
  }

  @Test
  void cleanupDeletesOnlyBackedUpOldestFirst() throws Exception {
    Env env = new Env().standard();
    env.capacity.set(1000);   // 剩 20%，提前清除門檻 40% → 要刪到剩 400 bytes 以上
    Set<String> done = Set.of(rawKey("vd", TODAY.minusDays(5)), rawKey("vd", TODAY.minusDays(4)),
        monthKey(Series.VD, YearMonth.of(2026, 7)), monthKey(Series.VD, YearMonth.of(2026, 8)));
    SpaceGuard.Result r = env.check(40, 10, true, done);

    assertEquals(3, r.deleted().size());                         // 11/23、11/24、2026-07，到 40% 就停
    assertFalse(env.hasDay("vd", TODAY.minusDays(5)));
    assertFalse(env.hasDay("vd", TODAY.minusDays(4)));
    assertTrue(env.hasDay("vd", TODAY.minusDays(3)));            // 未備份：提前清除不刪
    assertFalse(env.hasMonth(Series.VD, YearMonth.of(2026, 7)));
    assertTrue(env.hasMonth(Series.VD, YearMonth.of(2026, 8)));  // 已備份，但空間已足夠
    assertEquals(40.0, r.freePercent(), 0.001);
    assertFalse(r.paused());
  }

  @Test
  void withoutBackupCleanupMayDeleteAnything() throws Exception {
    Env env = new Env().standard();
    env.capacity.set(1000);
    SpaceGuard.Result r = env.check(30, 10, false, Set.of());
    assertEquals(2, r.deleted().size());                         // 11/23、11/24 → 剩 300 bytes（30%）
    assertFalse(env.hasDay("vd", TODAY.minusDays(4)));
  }

  @Test
  void emergencyDeletesUnbackedData() throws Exception {
    Env env = new Env().standard();
    env.capacity.set(850);    // 剩 50 bytes ≈ 5.9%
    SpaceGuard.Result r = env.check(20, 10, true, Set.of());
    assertEquals(List.of("原始 XML vd 2026-11-23"), r.deleted());   // 刪到剩 100 bytes ≈ 11.8%（≥ 緊急門檻）就停
    assertEquals(SpaceGuard.Level.CLEANUP, r.level());
    assertFalse(r.paused());
  }

  @Test
  void neverDeletesRecentDataAndPausesThenResumes() throws Exception {
    Env env = new Env();
    env.day("vd", TODAY, 50);
    env.day("vd", TODAY.minusDays(1), 50);
    env.month(Series.VD, YearMonth.of(2026, 11), 100);
    env.month(Series.VD, YearMonth.of(2026, 10), 100);
    env.capacity.set(320);    // 剩 20 bytes ≈ 6.3%，沒有可刪的
    SpaceGuard.Result r = env.check(20, 10, true, Set.of());
    assertTrue(r.deleted().isEmpty());
    assertTrue(r.paused());
    assertTrue(env.guard.paused());
    assertTrue(env.hasDay("vd", TODAY.minusDays(1)));
    assertTrue(env.hasMonth(Series.VD, YearMonth.of(2026, 10)));
    assertTrue(env.guard.toJson().getString("lastAction").contains("暫停"));

    env.capacity.set(334);    // 剩 34 bytes ≈ 10.2%：仍未到緊急門檻＋1%，維持暫停
    assertTrue(env.check(20, 10, true, Set.of()).paused());

    env.capacity.set(400);    // 剩 25%：恢復
    assertFalse(env.check(20, 10, true, Set.of()).paused());
    assertFalse(env.guard.paused());
    assertTrue(env.guard.toJson().getString("lastAction").contains("繼續"));
  }

  @Test
  void startupCheckDeletesRegardlessOfBackupWhenBelowEmergency() throws Exception {
    Env env = new Env().standard();
    env.capacity.set(850);
    env.guard.startupCheck(20, 10, env.raw, env.dirs, NOW);
    assertFalse(env.hasDay("vd", TODAY.minusDays(5)));
    assertTrue(env.hasDay("vd", TODAY.minusDays(4)));
    assertFalse(env.guard.paused());

    Env ok = new Env().standard();
    ok.capacity.set(1000);    // 剩 20%：高於緊急門檻，啟動時不刪（提前清除交給執行中的檢查）
    ok.guard.startupCheck(30, 10, ok.raw, ok.dirs, NOW);
    assertTrue(ok.hasDay("vd", TODAY.minusDays(5)));
  }
}
