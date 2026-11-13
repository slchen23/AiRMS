package tw.org.ncree.teles.airms.http;

import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import tw.org.ncree.teles.airms.auth.AuthService;
import tw.org.ncree.teles.airms.auth.Permission;
import tw.org.ncree.teles.airms.db.MonthlyStore;
import tw.org.ncree.teles.airms.status.FeedHealthService;

/**
 * 抓取狀態 API（/api/feedstatus/*，內部用）：一律需要登入、已變更初始密碼，且有「抓取狀態」權限（管理者也要另外勾選）。
 * <ul>
 *   <li>GET /api/feedstatus/report?from=2026-11-09T00:00&amp;to=2026-11-10T00:00：時間軸、中斷清單、每日統計（最長 93 天）</li>
 *   <li>GET /api/feedstatus/summary：最近 24 小時各來源的中斷次數（首頁提醒）</li>
 * </ul>
 */
final class FeedHealthApi {
  private final FeedHealthService service;

  FeedHealthApi(FeedHealthService service) {
    this.service = service;
  }

  void mount(Router router) {
    router.route("/api/feedstatus/*").handler(this::guard);
    router.get("/api/feedstatus/report").handler(this::report);
    router.get("/api/feedstatus/summary").handler(ctx -> Http.respond(ctx, service.summary24h(),
        j -> Http.json(ctx, 200, new JsonObject().put("sources", j))));
  }

  /** 200 可用、401 需登入、403 沒有權限；頁面守門也用這個判斷（必須改密碼另外處理）。 */
  static int accessStatus(RoutingContext ctx) {
    AuthService.Principal p = Http.principal(ctx);
    if (p == null) return 401;
    return p.account().can(Permission.FEED_STATUS) ? 200 : 403;
  }

  private void guard(RoutingContext ctx) {
    int status = accessStatus(ctx);
    if (status == 401) {
      Http.error(ctx, 401, "請先登入");
    } else if (Http.principal(ctx).account().mustChangePassword()) {
      Http.json(ctx, 403, new JsonObject().put("error", "請先變更密碼").put("mustChangePassword", true));
    } else if (status == 403) {
      Http.error(ctx, 403, "沒有「抓取狀態」權限");
    } else {
      ctx.next();
    }
  }

  private void report(RoutingContext ctx) {
    long from = time(ctx.queryParams().get("from"), "開始");
    long to = time(ctx.queryParams().get("to"), "結束");
    if (to <= from) throw new Http.BadRequest("結束時間必須晚於開始時間");
    if (to - from > FeedHealthService.MAX_RANGE_MS) throw new Http.BadRequest("查詢區間最長 93 天");
    Http.respond(ctx, service.report(from, to), j -> Http.json(ctx, 200, j));
  }

  private static long time(String s, String label) {
    if (s == null || s.isBlank() || s.length() > 30) throw new Http.BadRequest("請選擇" + label + "時間");
    try {
      return LocalDateTime.parse(s.trim()).atZone(MonthlyStore.TAIPEI).toInstant().toEpochMilli();
    } catch (DateTimeParseException e) {
      throw new Http.BadRequest(label + "時間格式錯誤");
    }
  }
}
