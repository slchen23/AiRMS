package tw.org.ncree.teles.airms.control;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/** 測試用的假 AiRMS 設備：記下收到的指令，依測試指定的方式回覆。 */
final class FakeAirmsDevice implements AutoCloseable {
  final List<String> requests = new CopyOnWriteArrayList<>();
  /** 已收到指令、還沒回覆的數量；用來確認用戶端同一時間只進行一段對話。 */
  final AtomicInteger busy = new AtomicInteger();
  final AtomicInteger maxBusy = new AtomicInteger();
  private final Vertx vertx;
  private final NetServer server;
  private volatile BiConsumer<String, NetSocket> behavior;
  /** 模擬設備目前的值。 */
  volatile int sensitivity = 60;
  volatile boolean on = true;

  FakeAirmsDevice(Vertx vertx) throws Exception {
    this.vertx = vertx;
    this.behavior = this::normal;
    this.server = vertx.createNetServer().connectHandler(this::accept);
    server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
  }

  int port() {
    return server.actualPort();
  }

  void behave(BiConsumer<String, NetSocket> b) {
    this.behavior = b;
  }

  /** 正常設備：01 回目前狀態，02 更新後回 92。 */
  void normal(String request, NetSocket s) {
    if (request.equals("01,000")) {
      reply(s, String.format("91,%02d%d", sensitivity, on ? 1 : 0));
    } else if (request.startsWith("02,")) {
      sensitivity = Integer.parseInt(request.substring(3, 5));
      on = request.charAt(5) == '1';
      reply(s, String.format("92,%02d%d", sensitivity, on ? 1 : 0));
    } else {
      reply(s, "99,000");
    }
  }

  static void reply(NetSocket s, String text) {
    s.write(Buffer.buffer(text.getBytes(StandardCharsets.US_ASCII)));
  }

  private void accept(NetSocket s) {
    Buffer got = Buffer.buffer();
    java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
    s.handler(b -> {
      got.appendBuffer(b);
      if (got.length() < 6 || !done.compareAndSet(false, true)) return;   // 每條連線只處理一筆指令
      String req = got.getString(0, 6, "US-ASCII");
      requests.add(req);
      maxBusy.accumulateAndGet(busy.incrementAndGet(), Math::max);
      // 稍微延遲回覆，讓「同時只進行一段對話」的檢查有意義
      vertx.setTimer(20, id -> {
        busy.decrementAndGet();
        behavior.accept(req, s);
      });
    });
  }

  @Override
  public void close() throws Exception {
    server.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
  }
}
