package tw.org.ncree.teles.airms.http;

import io.vertx.core.Future;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import tw.org.ncree.teles.airms.auth.AuthService;
import tw.org.ncree.teles.airms.auth.Permission;
import tw.org.ncree.teles.airms.feed.FeedKind;
import tw.org.ncree.teles.airms.query.RmsExportService;
import tw.org.ncree.teles.airms.status.FeedHealthService;

/**
 * 資料下載 API（/api/query/*）：一律需要登入、已變更初始密碼，且有「資料下載」權限（管理者本來就有）。
 * <ul>
 *   <li>GET /api/query/network：路網（套用路網匝道修改）與可選的格子</li>
 *   <li>GET /api/query/availability：可下載的資料期間、外接硬碟上的月份、系統停機期間</li>
 *   <li>POST /api/query/rms：{cells:[格子代碼], from:"2026-10-07T10:00", to:"…", interval:5} → CSV 檔</li>
 * </ul>
 * 每次下載寫入操作紀錄（DATA_DOWNLOAD）。
 */
final class QueryApi {
  private static final Logger log = LogManager.getLogger(QueryApi.class);
  private static final int MAX_CELLS = 1000;

  private final RmsExportService export;
  private final Supplier<JsonObject> network;
  private final AuthService auth;
  private final FeedHealthService feedHealth;

  /** feedHealth：抓取狀態（列出 RMS 來源中斷期間）；null 表示不提供。 */
  QueryApi(RmsExportService export, Supplier<JsonObject> network, AuthService auth, FeedHealthService feedHealth) {
    this.export = export;
    this.network = network;
    this.auth = auth;
    this.feedHealth = feedHealth;
  }

  void mount(Router router) {
    router.route("/api/query/*").handler(this::guard);
    router.get("/api/query/network").handler(this::network);
    router.get("/api/query/availability").handler(this::availability);
    router.post("/api/query/rms").handler(this::rms);
  }

  /** 200 可用、401 需登入、403 沒有權限；頁面守門也用這個判斷（必須改密碼另外處理）。 */
  static int accessStatus(RoutingContext ctx) {
    AuthService.Principal p = Http.principal(ctx);
    if (p == null) return 401;
    return p.account().can(Permission.DATA_DOWNLOAD) ? 200 : 403;
  }

  private void guard(RoutingContext ctx) {
    int status = accessStatus(ctx);
    if (status == 401) {
      Http.error(ctx, 401, "請先登入");
    } else if (Http.principal(ctx).account().mustChangePassword()) {
      Http.json(ctx, 403, new JsonObject().put("error", "請先變更密碼").put("mustChangePassword", true));
    } else if (status == 403) {
      Http.error(ctx, 403, "沒有「資料下載」權限");
    } else {
      ctx.next();
    }
  }

  /**
   * 可下載的資料期間，加上 RMS 來源中斷（系統在執行，但沒拿到新資料：抓取失敗、拒收、來源沒更新、停用），
   * 最近 93 天內 10 分鐘以上的最近 5 段；系統停機另由 outages 列出。
   */
  private void availability(RoutingContext ctx) {
    Future<List<FeedHealthService.Gap>> gaps = feedHealth == null ? Future.succeededFuture(List.of())
        : feedHealth.sourceGaps(FeedKind.RMS, 93L * 24 * 3_600_000L, 10 * 60_000L)
            .otherwise(e -> {
              log.warn("計算 RMS 來源中斷失敗：{}", e.getMessage());
              return List.of();
            });
    Http.respond(ctx, export.availability().compose(j -> gaps.map(list -> {
      JsonArray arr = new JsonArray();
      for (FeedHealthService.Gap g : list) {
        arr.add(new JsonObject().put("fromMs", g.fromMs()).put("toMs", g.toMs()).put("label", g.label()));
      }
      return j.put("sourceGaps", arr);
    })), j -> Http.json(ctx, 200, j));
  }

  private void network(RoutingContext ctx) {
    JsonArray cells = new JsonArray();
    for (RmsExportService.Cell c : export.cells()) {
      cells.add(new JsonObject().put("id", c.id()).put("ramp", c.rampKey()).put("rms", c.rmsId()));
    }
    Http.json(ctx, 200, new JsonObject().put("network", network.get()).put("cells", cells)
        .put("maxRows", RmsExportService.MAX_ROWS).put("staleMinutes", RmsExportService.STALE_MS / 60_000));
  }

  private void rms(RoutingContext ctx) {
    JsonObject b = Http.body(ctx);
    Object raw = b.getValue("cells");
    if (!(raw instanceof JsonArray arr)) throw new Http.BadRequest("cells 必須是陣列");
    if (arr.size() > MAX_CELLS) throw new Http.BadRequest("選取的匝道太多");
    List<String> ids = new ArrayList<>();
    for (Object o : arr) {
      if (!(o instanceof String s) || s.length() > 100) throw new Http.BadRequest("匝道代碼格式錯誤");
      ids.add(s);
    }
    Object interval = b.getValue("interval");
    if (!(interval instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue())) {
      throw new Http.BadRequest("間隔只能是 1 或 5 分鐘");
    }
    RmsExportService.Request req;
    try {
      req = export.request(export.resolve(ids), time(b, "from", "開始"), time(b, "to", "結束"), n.intValue());
    } catch (RmsExportService.InvalidRequestException e) {
      throw new Http.BadRequest(e.getMessage());
    }
    AuthService.Principal p = Http.principal(ctx);
    String name = RmsExportService.fileName(req);
    Http.respond(ctx, export.export(req), result -> {
      if (ctx.response().closed()) {
        deleteQuietly(result.file());
        return;
      }
      auth.audit(p, "DATA_DOWNLOAD", "RMS", new JsonObject().put("from", b.getString("from")).put("to", b.getString("to"))
          .put("interval", req.intervalMin()).put("cells", req.cells().size()).put("rows", result.rows())
          .put("rowsWithData", result.rowsWithData()).put("missingMonths", new io.vertx.core.json.JsonArray(
              new java.util.ArrayList<Object>(result.missingMonths()))), Http.ip(ctx))
          .onFailure(e -> log.warn("記錄下載操作失敗：{}", e.getMessage()));
      ctx.response()
          .putHeader(HttpHeaders.CONTENT_TYPE, "text/csv; charset=utf-8")
          .putHeader("Content-Disposition", "attachment; filename=\"" + name + "\"; filename*=UTF-8''"
              + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20"))
          .putHeader("X-Airms-Rows", String.valueOf(result.rows()))
          .putHeader("X-Airms-Rows-With-Data", String.valueOf(result.rowsWithData()))
          .putHeader("X-Airms-Missing-Months", String.join(",", result.missingMonths()))
          .putHeader("X-Airms-File-Name", name)
          .sendFile(result.file().toString())
          .onComplete(ar -> deleteQuietly(result.file()));
    });
  }

  private static LocalDateTime time(JsonObject b, String key, String label) {
    String s = Http.str(b, key);
    if (s == null || s.length() > 30) throw new Http.BadRequest("請選擇" + label + "時間");
    try {
      return LocalDateTime.parse(s.trim());
    } catch (DateTimeParseException e) {
      throw new Http.BadRequest(label + "時間格式錯誤");
    }
  }

  private static void deleteQuietly(java.nio.file.Path f) {
    try {
      Files.deleteIfExists(f);
    } catch (java.io.IOException e) {
      log.warn("刪除下載暫存檔失敗：{}", e.getMessage());
    }
  }
}
