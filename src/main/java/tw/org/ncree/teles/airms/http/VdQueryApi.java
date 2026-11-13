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
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import tw.org.ncree.teles.airms.auth.AuthService;
import tw.org.ncree.teles.airms.auth.Permission;
import tw.org.ncree.teles.airms.query.RmsExportService.InvalidRequestException;
import tw.org.ncree.teles.airms.query.VdQueryService;

/**
 * VD／路段查詢 API（/api/vdquery/*，內部用）：一律需要登入、已變更初始密碼，且有「VD／路段查詢」權限
 * （管理者也要另外勾選）。
 * <ul>
 *   <li>GET /api/vdquery/catalog：VD 與路段清單、最新一期狀態、可下載的資料期間</li>
 *   <li>GET /api/vdquery/network：路網圖（地圖選取頁用）</li>
 *   <li>POST /api/vdquery/vd：{ids, from, to, format:"gz"|"csv", fill} → VD 車道資料</li>
 *   <li>POST /api/vdquery/summary：{from, to} → VD 來源每期摘要（CSV）</li>
 *   <li>POST /api/vdquery/section：{ids, from, to, format, fill} → 路段資料</li>
 * </ul>
 * 每次下載寫入操作紀錄（VD_QUERY）。清單選取頁與地圖選取頁共用；有兩個權限之一即可呼叫。
 */
final class VdQueryApi {
  private static final Logger log = LogManager.getLogger(VdQueryApi.class);
  private static final int MAX_IDS = 3000;

  private final VdQueryService service;
  private final Supplier<JsonObject> network;
  private final AuthService auth;

  /** network：目前的路網（套用路網匝道修改），地圖選取頁畫底圖用。 */
  VdQueryApi(VdQueryService service, Supplier<JsonObject> network, AuthService auth) {
    this.service = service;
    this.network = network;
    this.auth = auth;
  }

  void mount(Router router) {
    router.route("/api/vdquery/*").handler(this::guard);
    router.get("/api/vdquery/catalog").handler(ctx -> Http.respond(ctx, service.catalog(), j -> Http.json(ctx, 200, j)));
    router.get("/api/vdquery/network").handler(ctx -> Http.json(ctx, 200, network.get()));
    router.post("/api/vdquery/vd").handler(this::vd);
    router.post("/api/vdquery/summary").handler(this::summary);
    router.post("/api/vdquery/section").handler(this::section);
  }

  /** API：「VD／路段查詢」（清單選取）或「VD／路段地圖選取」任一權限即可（兩頁下載共用）。200 可用、401 需登入、403 沒有權限。 */
  static int accessStatus(RoutingContext ctx) {
    AuthService.Principal p = Http.principal(ctx);
    if (p == null) return 401;
    return p.account().can(Permission.VD_QUERY) || p.account().can(Permission.VD_MAP) ? 200 : 403;
  }

  /** 頁面：清單選取頁要 VD_QUERY、地圖選取頁要 VD_MAP（必須改密碼另外處理）。 */
  static int pageStatus(RoutingContext ctx, Permission perm) {
    AuthService.Principal p = Http.principal(ctx);
    if (p == null) return 401;
    return p.account().can(perm) ? 200 : 403;
  }

  private void guard(RoutingContext ctx) {
    int status = accessStatus(ctx);
    if (status == 401) {
      Http.error(ctx, 401, "請先登入");
    } else if (Http.principal(ctx).account().mustChangePassword()) {
      Http.json(ctx, 403, new JsonObject().put("error", "請先變更密碼").put("mustChangePassword", true));
    } else if (status == 403) {
      Http.error(ctx, 403, "沒有「VD／路段查詢」或「VD／路段地圖選取」權限");
    } else {
      ctx.next();
    }
  }

  private void vd(RoutingContext ctx) {
    JsonObject b = Http.body(ctx);
    VdQueryService.VdRequest req;
    try {
      req = new VdQueryService.VdRequest(service.vdIds(ids(b)), range(b), format(b), fill(b));
    } catch (InvalidRequestException e) {
      throw new Http.BadRequest(e.getMessage());
    }
    send(ctx, b, "VD", req.ids().size(), service.exportVd(req));
  }

  private void summary(RoutingContext ctx) {
    JsonObject b = Http.body(ctx);
    VdQueryService.Range r;
    try {
      r = range(b);
    } catch (InvalidRequestException e) {
      throw new Http.BadRequest(e.getMessage());
    }
    send(ctx, b, "VD_SUMMARY", 0, service.exportSummary(r));
  }

  private void section(RoutingContext ctx) {
    JsonObject b = Http.body(ctx);
    VdQueryService.SectionRequest req;
    try {
      req = new VdQueryService.SectionRequest(service.sectionIds(ids(b)), range(b), format(b), fill(b));
    } catch (InvalidRequestException e) {
      throw new Http.BadRequest(e.getMessage());
    }
    send(ctx, b, "SECTION", req.ids().size(), service.exportSection(req));
  }

  private void send(RoutingContext ctx, JsonObject b, String kind, int count, Future<VdQueryService.Result> f) {
    AuthService.Principal p = Http.principal(ctx);
    Future<VdQueryService.Result> mapped = f.recover(e -> Future.failedFuture(
        e instanceof InvalidRequestException ire ? new Http.BadRequest(ire.getMessage()) : e));
    Http.respond(ctx, mapped, result -> {
      if (ctx.response().closed()) {
        deleteQuietly(result.file());
        return;
      }
      auth.audit(p, "VD_QUERY", kind, new JsonObject().put("from", b.getString("from")).put("to", b.getString("to"))
          .put("count", count).put("format", b.getString("format", "csv")).put("fill", b.getValue("fill"))
          .put("rows", result.rows()).put("present", result.present()), Http.ip(ctx))
          .onFailure(e -> log.warn("記錄下載操作失敗：{}", e.getMessage()));
      String name = result.fileName();
      ctx.response()
          .putHeader(HttpHeaders.CONTENT_TYPE, name.endsWith(".gz") ? "application/gzip" : "text/csv; charset=utf-8")
          .putHeader("Content-Disposition", "attachment; filename=\"" + name + "\"; filename*=UTF-8''"
              + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20"))
          .putHeader("X-Airms-Rows", String.valueOf(result.rows()))
          .putHeader("X-Airms-Rows-Present", String.valueOf(result.present()))
          .putHeader("X-Airms-Missing-Months", String.join(",", result.missingMonths()))
          .putHeader("X-Airms-File-Name", name)
          .sendFile(result.file().toString())
          .onComplete(ar -> deleteQuietly(result.file()));
    });
  }

  private static List<String> ids(JsonObject b) {
    Object raw = b.getValue("ids");
    if (!(raw instanceof JsonArray arr)) throw new Http.BadRequest("ids 必須是陣列");
    if (arr.size() > MAX_IDS) throw new Http.BadRequest("選取太多（最多 " + MAX_IDS + "）");
    List<String> out = new ArrayList<>();
    for (Object o : arr) {
      if (!(o instanceof String s)) throw new Http.BadRequest("代碼格式錯誤");
      out.add(s);
    }
    return out;
  }

  private VdQueryService.Range range(JsonObject b) throws InvalidRequestException {
    return service.range(time(b, "from", "開始"), time(b, "to", "結束"));
  }

  private static VdQueryService.Format format(JsonObject b) {
    String f = Http.str(b, "format");
    if (f == null || "csv".equals(f)) return VdQueryService.Format.CSV;
    if ("gz".equals(f)) return VdQueryService.Format.GZ;
    throw new Http.BadRequest("格式只能是 gz 或 csv");
  }

  private static boolean fill(JsonObject b) {
    Object v = b.getValue("fill");
    if (v == null) return true;
    if (!(v instanceof Boolean x)) throw new Http.BadRequest("fill 必須是 true 或 false");
    return x;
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

  private static void deleteQuietly(Path f) {
    try {
      Files.deleteIfExists(f);
    } catch (java.io.IOException e) {
      log.warn("刪除下載暫存檔失敗：{}", e.getMessage());
    }
  }
}
