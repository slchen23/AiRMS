package tw.org.ncree.teles.airms.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class AirmsClientTest {

  static <T> T await(Future<T> f) throws Exception {
    try {
      return f.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof Exception ex) throw ex;
      throw e;
    }
  }

  static AirmsClient.Failure failure(Future<?> f) throws Exception {
    try {
      await(f);
    } catch (AirmsClient.AirmsException e) {
      return e.failure();
    }
    throw new AssertionError("預期失敗但成功了");
  }

  static AirmsClient client(Vertx vertx, String host, int port, int responseTimeoutMs) {
    return new AirmsClient(vertx, () -> new AirmsClient.Target(host, port), 1000, responseTimeoutMs);
  }

  // ---------------------------------------------------------------- 指令格式

  @Test
  void protocolCommandsAndReplies() {
    assertEquals("02,451", AirmsProtocol.setCommand(45, true));
    assertEquals("02,800", AirmsProtocol.setCommand(80, false));
    assertTrue(AirmsProtocol.validSensitivity(40));
    assertTrue(AirmsProtocol.validSensitivity(65));
    assertFalse(AirmsProtocol.validSensitivity(35));
    assertFalse(AirmsProtocol.validSensitivity(85));
    assertFalse(AirmsProtocol.validSensitivity(62));

    AirmsProtocol.Reply r = AirmsProtocol.parse("91,551");
    assertEquals(AirmsProtocol.Kind.STATUS, r.kind());
    assertEquals(55, r.sensitivity());
    assertTrue(r.on());
    assertEquals(AirmsProtocol.Kind.SET_OK, AirmsProtocol.parse("92,400").kind());
    assertFalse(AirmsProtocol.parse("92,400").on());
    assertEquals(AirmsProtocol.Kind.REFUSED, AirmsProtocol.parse("99,000").kind());
    for (String bad : new String[] {"91,55", "91,5512", "93,551", "91,552", "91;551", "99,001", "", " 91,551"}) {
      assertNull(AirmsProtocol.parse(bad));
    }
    assertNull(AirmsProtocol.parse(null));
    assertEquals("91??x", AirmsProtocol.printable(new byte[] {'9', '1', 0, (byte) 0xff, 'x'}));
  }

  @Test
  void hostValidation() {
    for (String ok : new String[] {"10.121.41.116", "127.0.0.1", "airms-device", "airms.local", "a"}) {
      assertTrue(AirmsProtocol.validHost(ok), ok);
    }
    for (String bad : new String[] {"", "256.1.1.1", "http://10.0.0.1", "10.0.0.1:9876", "a b", "-x.local", "x..y",
        "10.0.0.1/24", "主機"}) {
      assertFalse(AirmsProtocol.validHost(bad), bad);
    }
    assertFalse(AirmsProtocol.validHost(null));
  }

  // ---------------------------------------------------------------- 與設備對話

  @Test
  void readsAndSetsLikeTheOldSystem() throws Exception {
    Vertx vertx = Vertx.vertx();
    try (FakeAirmsDevice dev = new FakeAirmsDevice(vertx)) {
      AirmsClient c = client(vertx, "127.0.0.1", dev.port(), 2000);
      AirmsProtocol.Reply r = await(c.read());
      assertEquals(60, r.sensitivity());
      assertTrue(r.on());

      AirmsClient.SetResult s = await(c.set(45, false));
      assertEquals(60, s.before().sensitivity());          // 送出前＝最後一次讀到的值，不另外查詢
      assertTrue(s.before().on());
      assertEquals("127.0.0.1:" + dev.port(), s.before().device());
      assertEquals(AirmsProtocol.Kind.SET_OK, s.after().kind());
      assertEquals(45, s.after().sensitivity());
      assertFalse(s.after().on());
      assertEquals(List.of("01,000", "02,450"), dev.requests);   // 同舊系統：設定只送 02
      assertEquals(45, c.lastKnown().sensitivity());        // 設定確認後，最後狀態跟著更新
      assertEquals(45, await(c.set(50, true)).before().sensitivity());

      dev.behave((req, sock) -> FakeAirmsDevice.reply(sock, req.startsWith("02") ? "99,000" : "91,450"));
      assertEquals(AirmsProtocol.Kind.REFUSED, await(c.set(50, true)).after().kind());
      await(c.close());
    } finally {
      await(vertx.close());
    }
  }

  @Test
  void acceptsFragmentedReplyAndTrailingNewline() throws Exception {
    Vertx vertx = Vertx.vertx();
    try (FakeAirmsDevice dev = new FakeAirmsDevice(vertx)) {
      AirmsClient c = client(vertx, "127.0.0.1", dev.port(), 2000);
      dev.behave((req, sock) -> {
        FakeAirmsDevice.reply(sock, "9");
        vertx.setTimer(30, a -> FakeAirmsDevice.reply(sock, "1,"));
        vertx.setTimer(60, a -> FakeAirmsDevice.reply(sock, "701"));
      });
      assertEquals(70, await(c.read()).sensitivity());
      dev.behave((req, sock) -> FakeAirmsDevice.reply(sock, "91,750\r\n"));
      AirmsProtocol.Reply r = await(c.read());
      assertEquals(75, r.sensitivity());
      assertFalse(r.on());
      await(c.close());
    } finally {
      await(vertx.close());
    }
  }

  @Test
  void reportsBadRepliesTimeoutsAndUnreachableDevice() throws Exception {
    Vertx vertx = Vertx.vertx();
    try (FakeAirmsDevice dev = new FakeAirmsDevice(vertx)) {
      AirmsClient c = client(vertx, "127.0.0.1", dev.port(), 400);
      dev.behave((req, sock) -> FakeAirmsDevice.reply(sock, "XX,000"));
      assertEquals(AirmsClient.Failure.BAD_RESPONSE, failure(c.read()));
      dev.behave((req, sock) -> FakeAirmsDevice.reply(sock, "92,601"));        // 查詢卻回設定的回覆
      assertEquals(AirmsClient.Failure.BAD_RESPONSE, failure(c.read()));
      dev.behave((req, sock) -> FakeAirmsDevice.reply(sock, "91,601garbage"));
      assertEquals(AirmsClient.Failure.BAD_RESPONSE, failure(c.read()));
      dev.behave((req, sock) -> {
        FakeAirmsDevice.reply(sock, "91,");
        sock.close();
      });
      assertEquals(AirmsClient.Failure.BAD_RESPONSE, failure(c.read()));
      dev.behave((req, sock) -> { });                                          // 不回覆
      assertEquals(AirmsClient.Failure.TIMEOUT, failure(c.read()));
      await(c.close());
    } finally {
      await(vertx.close());
    }

    Vertx v2 = Vertx.vertx();
    try {
      int closedPort;
      try (FakeAirmsDevice gone = new FakeAirmsDevice(v2)) {
        closedPort = gone.port();
      }
      AirmsClient c = client(v2, "127.0.0.1", closedPort, 400);
      assertEquals(AirmsClient.Failure.CONNECT_FAILED, failure(c.read()));
      assertEquals(AirmsClient.Failure.CONNECT_FAILED, failure(c.set(60, true)));
      AirmsClient none = client(v2, "", 9876, 400);
      assertEquals(AirmsClient.Failure.NOT_CONFIGURED, failure(none.read()));
      assertEquals(AirmsClient.Failure.NOT_CONFIGURED, failure(none.set(60, true)));
      await(c.close());
      await(none.close());
    } finally {
      await(v2.close());
    }
  }

  @Test
  void setSendsOnlyTheSetCommandAndBeforeFollowsTheDevice() throws Exception {
    Vertx vertx = Vertx.vertx();
    try (FakeAirmsDevice dev = new FakeAirmsDevice(vertx);
         FakeAirmsDevice other = new FakeAirmsDevice(vertx)) {
      java.util.concurrent.atomic.AtomicInteger port = new java.util.concurrent.atomic.AtomicInteger(dev.port());
      AirmsClient c = new AirmsClient(vertx, () -> new AirmsClient.Target("127.0.0.1", port.get()), 1000, 400);
      AirmsClient.SetResult s = await(c.set(55, true));      // 還沒讀過：送出前未知
      assertNull(s.before());
      assertEquals(55, s.after().sensitivity());
      assertEquals(List.of("02,551"), dev.requests);
      assertEquals(55, await(c.set(60, false)).before().sensitivity());
      port.set(other.port());                                 // 換設備位址後，前一台的狀態不能當成送出前
      assertNull(await(c.set(65, true)).before());
      assertEquals(List.of("02,651"), other.requests);
      dev.behave((req, sock) -> { });                         // 設備不回：逾時，最後狀態不變
      port.set(dev.port());
      assertEquals(AirmsClient.Failure.TIMEOUT, failure(c.set(70, true)));
      assertEquals(65, c.lastKnown().sensitivity());
      await(c.close());
    } finally {
      await(vertx.close());
    }
  }

  @Test
  void oneConversationAtATimeAndSharedReads() throws Exception {
    Vertx vertx = Vertx.vertx();
    try (FakeAirmsDevice dev = new FakeAirmsDevice(vertx)) {
      AirmsClient c = client(vertx, "127.0.0.1", dev.port(), 2000);
      Future<AirmsProtocol.Reply> a = c.read();
      Future<AirmsProtocol.Reply> b = c.read();
      assertTrue(a == b, "同時讀取應共用同一次查詢");
      Future<AirmsClient.SetResult> s1 = c.set(40, true);
      Future<AirmsClient.SetResult> s2 = c.set(80, false);
      Future<AirmsProtocol.Reply> after = c.read();
      await(Future.all(a, s1, s2, after));
      assertEquals(1, dev.maxBusy.get());
      assertEquals(List.of("01,000", "02,401", "02,800", "01,000"), dev.requests);
      assertEquals(40, s2.result().before().sensitivity());   // 輪到它送出時，已知的是前一筆設定的結果
      assertEquals(80, after.result().sensitivity());
      assertFalse(after.result().on());
      await(c.close());
    } finally {
      await(vertx.close());
    }
  }
}
