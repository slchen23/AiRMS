package tw.org.ncree.teles.airms.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static tw.org.ncree.teles.airms.control.AirmsClientTest.await;

import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.nio.file.Files;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tw.org.ncree.teles.airms.db.Db;
import tw.org.ncree.teles.airms.db.Schema;

class AirmsControlServiceTest {

  @Test
  void everySetIsRecordedWithBeforeAndAfter() throws Exception {
    Vertx vertx = Vertx.vertx();
    Db db = new Db(vertx, Files.createTempDirectory("airms-control").resolve("core.db"), "t-control",
        Db.Durability.NORMAL);
    try (FakeAirmsDevice dev = new FakeAirmsDevice(vertx)) {
      await(db.run(c -> {
        Schema.migrateCore(c);
        return null;
      }));
      AtomicReference<AirmsClient.Target> target = new AtomicReference<>(new AirmsClient.Target("127.0.0.1", dev.port()));
      AtomicLong now = new AtomicLong(1_000_000L);
      AirmsClient client = new AirmsClient(vertx, target::get, 1000, 400, now::get);
      AirmsControlService svc = new AirmsControlService(db, client, target::get, now::get);

      JsonObject st = await(svc.status());
      assertTrue(st.getBoolean("ok"));
      assertEquals(60, st.getInteger("sensitivity"));
      assertTrue(st.getBoolean("on"));
      assertEquals("127.0.0.1:" + dev.port(), st.getString("device"));

      now.set(2_000_000L);
      JsonObject ok = await(svc.set("op1", "10.0.0.5", 45, false));
      assertTrue(ok.getBoolean("ok"));
      assertEquals("OK", ok.getString("outcome"));
      assertEquals(60, ok.getJsonObject("before").getInteger("sensitivity"));   // 最後一次讀到的值
      assertEquals(1_000_000L, ok.getJsonObject("before").getLong("atMs").longValue());    // 與讀到的時間
      assertEquals(45, ok.getJsonObject("after").getInteger("sensitivity"));
      assertFalse(ok.getJsonObject("after").getBoolean("on"));

      now.set(3_000_000L);
      dev.behave((req, sock) -> FakeAirmsDevice.reply(sock, req.startsWith("02") ? "99,000" : "91,450"));
      JsonObject refused = await(svc.set("op1", "10.0.0.5", 50, true));
      assertFalse(refused.getBoolean("ok"));
      assertEquals("REFUSED", refused.getString("outcome"));
      assertTrue(refused.getString("message").contains("無法設定"));
      assertNull(refused.getValue("after"));
      assertEquals(45, refused.getJsonObject("before").getInteger("sensitivity"));  // 上一筆設定確認的值
      assertEquals(2_000_000L, refused.getJsonObject("before").getLong("atMs").longValue());

      now.set(4_000_000L);
      dev.behave((req, sock) -> FakeAirmsDevice.reply(sock, req.startsWith("02") ? "92,700" : "91,450"));
      JsonObject mismatch = await(svc.set("op2", null, 65, true));
      assertEquals("MISMATCH", mismatch.getString("outcome"));
      assertEquals(70, mismatch.getJsonObject("after").getInteger("sensitivity"));
      assertEquals(45, mismatch.getJsonObject("before").getInteger("sensitivity")); // 99 不改變已知狀態

      now.set(5_000_000L);
      dev.behave((req, sock) -> FakeAirmsDevice.reply(sock, "99,000"));
      JsonObject badRead = await(svc.status());
      assertFalse(badRead.getBoolean("ok"));
      assertEquals("REFUSED", badRead.getString("failure"));

      target.set(new AirmsClient.Target("", 9876));
      JsonObject notSet = await(svc.set("op2", null, 60, true));
      assertEquals("NOT_CONFIGURED", notSet.getString("outcome"));
      JsonObject readNotSet = await(svc.status());
      assertFalse(readNotSet.getBoolean("ok"));
      assertEquals("NOT_CONFIGURED", readNotSet.getString("failure"));
      assertNull(readNotSet.getValue("device"));
      // 同舊系統：送出設定只送 02，不先查詢
      assertEquals(java.util.List.of("01,000", "02,450", "02,501", "02,651", "01,000"), dev.requests);

      JsonArray rows = await(svc.log(0, Long.MAX_VALUE, 100));
      assertEquals(4, rows.size());
      JsonObject newest = rows.getJsonObject(0);
      assertEquals("NOT_CONFIGURED", newest.getString("outcome"));
      assertEquals("（未設定）", newest.getString("device"));
      assertNull(newest.getValue("before"));
      JsonObject first = rows.getJsonObject(3);
      assertEquals("op1", first.getString("username"));
      assertEquals("10.0.0.5", first.getString("ip"));
      assertEquals(45, first.getJsonObject("request").getInteger("sensitivity"));
      assertEquals(60, first.getJsonObject("before").getInteger("sensitivity"));
      assertTrue(first.getJsonObject("before").getBoolean("on"));
      assertEquals(1_000_000L, first.getJsonObject("before").getLong("atMs").longValue());
      assertEquals("92,450", first.getString("response"));
      assertTrue(first.getBoolean("ok"));
      assertEquals(1, await(svc.log(2_500_000L, 3_500_000L, 100)).size());
      assertEquals(2, await(svc.log(0, Long.MAX_VALUE, 2)).size());

      // 每次送出都另外記一筆操作紀錄
      int audits = await(db.run(c -> {
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM audit_log WHERE action='AIRMS_SET'")) {
          rs.next();
          return rs.getInt(1);
        }
      }));
      assertEquals(4, audits);
      await(svc.close());
    } finally {
      await(db.close());
      await(vertx.close());
    }
  }
}
