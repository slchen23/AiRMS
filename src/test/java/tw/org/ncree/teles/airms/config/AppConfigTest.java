package tw.org.ncree.teles.airms.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import tw.org.ncree.teles.airms.feed.FeedKind;

class AppConfigTest {

  private static JsonObject example() throws Exception {
    return new JsonObject(Files.readString(Path.of("config.example.json"), StandardCharsets.UTF_8));
  }

  @Test
  void exampleConfigIsValid() throws Exception {
    AppConfig c = AppConfig.parse(example());
    assertEquals(8081, c.http().port());
    assertTrue(c.http().tlsEnabled());
    assertEquals(3, c.feeds().size());
    assertEquals(60, c.feed(FeedKind.VD).intervalSeconds());
    assertEquals(7, c.retention().rawXmlDays());
    assertEquals(3, c.retention().vdMonths());
    assertEquals(3, c.retention().sectionMonths());
    assertEquals(3, c.retention().rmsMonths());
    assertEquals(3, c.retention().feedLogMonths());
    assertEquals(90, c.retention().logDays());
    assertFalse(c.backup().enabled());           // 範本預設不備份（測試機）
    assertEquals(java.time.LocalTime.of(2, 0), c.backup().dailyAt());
    assertEquals(30, c.backup().coreKeep());
    assertEquals(20, c.storage().cleanupFreePercent());
    assertEquals(10, c.storage().emergencyFreePercent());
    assertTrue(c.notices().isEmpty());
    assertEquals("", c.airmsDevice().host());     // 範本不放設備位址，在系統設定頁或 config.json 填
    assertEquals(9876, c.airmsDevice().port());
    assertEquals(2000, c.airmsDevice().connectTimeoutMs());
    assertEquals(5000, c.airmsDevice().responseTimeoutMs());
  }

  @Test
  void viewIsOptionalAndValidated() throws Exception {
    JsonObject j = example();
    AppConfig.View none = new AppConfig.View(26, false, false, false, false);
    assertEquals(none, AppConfig.parse(j).view());             // 範本：26、都不加粗
    j.remove("view");                                          // 舊的 config.json 沒有 view 區塊
    assertEquals(none, AppConfig.parse(j).view());
    j.put("view", new JsonObject().put("rampRateFontSize", 24).put("rampRateBold", true).put("rampRate3Bold", true));
    assertEquals(new AppConfig.View(24, true, false, true, false), AppConfig.parse(j).view());
    j.put("view", new JsonObject().put("rampRate2Bold", true).put("rampOutsideBold", true));
    assertEquals(new AppConfig.View(26, false, true, false, true), AppConfig.parse(j).view());
    j.put("view", new JsonObject().put("rampRateBold", "true").put("rampRateFontSize", 40)
        .put("rampRate2Bold", 1).put("rampRate3Bold", "no").put("rampOutsideBold", "yes"));
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> AppConfig.parse(j));
    for (String k : java.util.List.of("view.rampRateBold", "view.rampRate2Bold", "view.rampRate3Bold",
        "view.rampOutsideBold")) {
      assertTrue(e.getMessage().contains(k + " 必須是 true 或 false"), k);
    }
    assertTrue(e.getMessage().contains("view.rampRateFontSize 必須介於 12～32"));
    j.put("view", "bold");
    e = assertThrows(IllegalArgumentException.class, () -> AppConfig.parse(j));
    assertTrue(e.getMessage().contains("view 必須是物件"));
  }

  @Test
  void airmsDeviceIsOptionalAndValidated() throws Exception {
    JsonObject j = example();
    j.remove("airmsDevice");
    assertEquals(9876, AppConfig.parse(j).airmsDevice().port());
    j.put("airmsDevice", new JsonObject().put("host", " 10.0.0.9 ").put("port", 7000));
    AppConfig c = AppConfig.parse(j);
    assertEquals("10.0.0.9", c.airmsDevice().host());
    assertEquals(7000, c.airmsDevice().port());
    j.put("airmsDevice", new JsonObject().put("host", "http://10.0.0.9").put("port", 70000)
        .put("responseTimeoutMs", 10));
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> AppConfig.parse(j));
    assertTrue(e.getMessage().contains("airmsDevice.host"));
    assertTrue(e.getMessage().contains("airmsDevice.port"));
    assertTrue(e.getMessage().contains("airmsDevice.responseTimeoutMs"));
  }

  @Test
  void backupNeedsTargetWhenEnabled() throws Exception {
    JsonObject j = example();
    j.getJsonObject("backup").put("enabled", true).remove("targetDir");
    j.getJsonObject("backup").put("dailyAt", "25:00");
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> AppConfig.parse(j));
    assertTrue(e.getMessage().contains("backup.targetDir"));
    assertTrue(e.getMessage().contains("backup.dailyAt"));

    JsonObject same = example();
    same.getJsonObject("backup").put("enabled", true).put("targetDir", "E:/airms-data/backup");
    e = assertThrows(IllegalArgumentException.class, () -> AppConfig.parse(same));
    assertTrue(e.getMessage().contains("不可與 storage.dataDir"));

    JsonObject ok = example();
    ok.getJsonObject("backup").put("enabled", true).put("targetDir", "F:/backup").put("dailyAt", "03:30");
    AppConfig c = AppConfig.parse(ok);
    assertTrue(c.backup().enabled());
    assertEquals(java.time.LocalTime.of(3, 30), c.backup().dailyAt());
  }

  @Test
  void analysisModeDisablesBackup() throws Exception {
    JsonObject j = example();
    assertEquals(AppConfig.Mode.NORMAL, AppConfig.parse(j).mode());
    assertFalse(AppConfig.parse(j).analysis());

    j.put("mode", "analysis");
    AppConfig c = AppConfig.parse(j);
    assertTrue(c.analysis());
    assertTrue(c.notices().isEmpty());

    // 分析模式不備份：config.json 誤開備份時忽略並提示（不檢查備份位置）
    j.getJsonObject("backup").put("enabled", true).remove("targetDir");
    c = AppConfig.parse(j);
    assertTrue(c.analysis());
    assertFalse(c.backup().enabled());
    assertEquals(1, c.notices().size());
    assertTrue(c.notices().get(0).contains("分析模式不備份"));

    JsonObject bad = example().put("mode", "readonly");
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> AppConfig.parse(bad));
    assertTrue(e.getMessage().contains("mode"));
  }

  @Test
  void oldRetentionKeysAreIgnoredWithNotice() throws Exception {
    JsonObject j = example();
    j.getJsonObject("retention").put("sectionHistoryDays", 760).put("feedAttemptDays", 90);
    AppConfig c = AppConfig.parse(j);
    assertEquals(2, c.notices().size());
    assertTrue(c.notices().get(0).contains("sectionHistoryDays"));
  }

  @Test
  void collectsAllErrors() throws Exception {
    JsonObject j = example();
    j.getJsonObject("http").put("port", 70000);
    j.getJsonObject("feeds").getJsonObject("vd").put("url", "ftp://user:pw@host/x.xml");
    j.getJsonObject("retention").put("vdMonths", -1);
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> AppConfig.parse(j));
    assertTrue(e.getMessage().contains("http.port"));
    assertTrue(e.getMessage().contains("feeds.vd.url"));
    assertTrue(e.getMessage().contains("retention.vdMonths"));
    assertFalse(e.getMessage().contains("pw"));
  }

  @Test
  void emergencyMustBeBelowCleanup() throws Exception {
    JsonObject j = example();
    j.getJsonObject("storage").put("cleanupFreePercent", 10).put("emergencyFreePercent", 10);
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> AppConfig.parse(j));
    assertTrue(e.getMessage().contains("storage.emergencyFreePercent"));
  }

  @Test
  void oldMinFreePercentIsIgnoredWithNotice() throws Exception {
    JsonObject j = example();
    j.getJsonObject("storage").put("minFreePercent", 15);
    AppConfig c = AppConfig.parse(j);
    assertEquals(20, c.storage().cleanupFreePercent());
    assertTrue(c.notices().stream().anyMatch(n -> n.contains("storage.minFreePercent")));
  }

  @Test
  void rejectsUnsupportedSchemaVersion() throws Exception {
    JsonObject j = example().put("schemaVersion", 2);
    assertThrows(IllegalArgumentException.class, () -> AppConfig.parse(j));
  }
}
