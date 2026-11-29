package tw.org.ncree.teles.airms.http;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import tw.org.ncree.teles.airms.auth.AuthService;
import tw.org.ncree.teles.airms.auth.Permission;
import tw.org.ncree.teles.airms.query.ExportJobs;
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
 *   <li>以上三個都回 202 {jobId}，在背景產生；GET /api/vdquery/jobs/{id}（進度）、GET …/{id}/file（取檔）、
 *       DELETE …/{id}（取消），見 ExportJobsApi</li>
 * </ul>
 * 第一次取得檔案時寫入操作紀錄（VD_QUERY）。清單選取頁與地圖選取頁共用；有兩個權限之一即可呼叫。
 */
final class VdQueryApi {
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
    ExportJobsApi.mount(router, "/api/vdquery/jobs", service.jobs(), auth);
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
    start(ctx, audit -> service.startVd(ExportJobsApi.owner(ctx), req, audit), audit(b, "VD", req.ids().size()));
  }

  private void summary(RoutingContext ctx) {
    JsonObject b = Http.body(ctx);
    VdQueryService.Range r;
    try {
      r = range(b);
    } catch (InvalidRequestException e) {
      throw new Http.BadRequest(e.getMessage());
    }
    start(ctx, audit -> service.startSummary(ExportJobsApi.owner(ctx), r, audit), audit(b, "VD_SUMMARY", 0));
  }

  private void section(RoutingContext ctx) {
    JsonObject b = Http.body(ctx);
    VdQueryService.SectionRequest req;
    try {
      req = new VdQueryService.SectionRequest(service.sectionIds(ids(b)), range(b), format(b), fill(b));
    } catch (InvalidRequestException e) {
      throw new Http.BadRequest(e.getMessage());
    }
    service.startSection(ExportJobsApi.owner(ctx), req, audit(b, "SECTION", req.ids().size())).onComplete(ar -> {
      if (ar.succeeded()) {
        ExportJobsApi.accepted(ctx, ar.result());
      } else if (ar.cause() instanceof ExportJobs.BusyException e) {
        ExportJobsApi.busy(ctx, e);
      } else {
        Http.fail(ctx, ar.cause());
      }
    });
  }

  @FunctionalInterface
  private interface Starter {
    ExportJobs.Job start(ExportJobs.Audit audit) throws ExportJobs.BusyException;
  }

  private static void start(RoutingContext ctx, Starter starter, ExportJobs.Audit audit) {
    try {
      ExportJobsApi.accepted(ctx, starter.start(audit));
    } catch (ExportJobs.BusyException e) {
      ExportJobsApi.busy(ctx, e);
    }
  }

  /** 第一次取得檔案時寫的操作紀錄（VD_QUERY），欄位與改成背景工作前相同。 */
  private static ExportJobs.Audit audit(JsonObject b, String kind, int count) {
    return new ExportJobs.Audit("VD_QUERY", kind, out -> new JsonObject().put("from", b.getString("from"))
        .put("to", b.getString("to")).put("count", count).put("format", b.getString("format", "csv"))
        .put("fill", b.getValue("fill")).put("rows", out.rows()).put("present", out.rowsWithData()));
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
}
