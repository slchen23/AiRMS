package tw.org.ncree.teles.airms.http;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import io.vertx.ext.web.handler.StaticHandler;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import tw.org.ncree.teles.airms.AppContext;
import tw.org.ncree.teles.airms.auth.Permission;
import tw.org.ncree.teles.airms.settings.SettingsService;
import tw.org.ncree.teles.airms.config.TlsKeystore;
import tw.org.ncree.teles.airms.auth.AuthService;
import tw.org.ncree.teles.airms.feed.FeedKind;

/**
 * 路由與資安標頭。每個回應產生新的隨機 CSP nonce（不再用固定值）；
 * HTML 頁面中的 __CSP_NONCE__ 會換成這次的 nonce。請求本文有上限、不接受檔案上傳，
 * 任何錯誤都回應通用訊息，不外露例外細節。
 * 頁面權限：admin-*.html 需管理者、account.html 需登入、airms.html 需「AiRMS 控制」權限、query.html 需「資料下載」權限、vdquery.html 需「VD／路段查詢」權限、vdmap.html 需「VD／路段地圖選取」權限、feedstatus.html 需「抓取狀態」權限（舊網址 view2.html、airms2.html 轉到新網址）；
 * 首頁與 view.html 依系統設定「首頁與即時監視需要登入」。
 */
public final class WebServer {
  private static final Logger log = LogManager.getLogger(WebServer.class);
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final String NONCE_KEY = "cspNonce";
  private static final String NONCE_PLACEHOLDER = "__CSP_NONCE__";
  private static final long BODY_LIMIT = 64 * 1024;

  private WebServer() { }

  public static Router router(Vertx vertx, AppContext app) {
    Router router = Router.router(vertx);
    AuthApi authApi = new AuthApi(app.auth(), app.config().http().tlsEnabled(), app.config().analysis());
    router.route().handler(WebServer::securityHeaders);
    router.route().method(HttpMethod.POST).method(HttpMethod.PUT).method(HttpMethod.DELETE).method(HttpMethod.PATCH)
        .handler(BodyHandler.create(false).setBodyLimit(BODY_LIMIT));
    router.route().handler(authApi::identify);

    router.get("/api/health").handler(ctx -> health(ctx, app));
    authApi.mount(router);
    new AdminApi(app.auth(), app.settings(), app.ramps(), app.liveView(), app.network(), app.backup(),
        app.clock()::millis).mount(router);
    new ViewApi(app.ramps(), app.liveView(), app.settings(), app.config().view()).mount(router);
    new ControlApi(app.airms(), app.clock()::millis, app.config().analysis()).mount(router);
    new QueryApi(app.export(), app.ramps()::effectiveNetwork, app.auth(), app.feedHealth()).mount(router);
    new VdQueryApi(app.vdQuery(), app.ramps()::effectiveNetwork, app.auth()).mount(router);
    new FeedHealthApi(app.feedHealth()).mount(router);
    router.route("/api/*").handler(ctx -> Http.error(ctx, 404, "找不到這個 API"));

    // 測試期間用過的舊網址轉到新網址，書籤不會失效
    router.get("/view2.html").handler(ctx -> redirect(ctx, "/view.html"));
    router.get("/airms2.html").handler(ctx -> redirect(ctx, "/airms.html"));
    Map<String, String> htmlCache = new ConcurrentHashMap<>();
    router.getWithRegex("/(|[a-zA-Z0-9_-]+\\.html)").handler(ctx -> {
      if (pageAllowed(ctx, app)) html(ctx, htmlCache);
    });
    router.route().handler(StaticHandler.create("webroot").setIndexPage("index.html").setDirectoryListing(false)
        .setIncludeHidden(false));

    router.route().last().handler(ctx -> Http.error(ctx, 404, "找不到頁面"));
    // 處理器丟出的例外（例如請求內容格式錯誤）在這裡轉成適當的狀態碼；未預期的才記錄並回「系統錯誤」。
    router.errorHandler(500, ctx -> {
      if (ctx.failure() != null) Http.fail(ctx, ctx.failure());
      else Http.error(ctx, 500, "系統錯誤");
    });
    router.errorHandler(400, ctx -> Http.error(ctx, 400, "請求格式錯誤"));
    router.errorHandler(413, ctx -> Http.error(ctx, 413, "請求內容過大"));
    return router;
  }

  /** 頁面層級的權限檢查；不通過時已送出轉址或錯誤，回傳 false。API 另有各自的檢查。 */
  private static boolean pageAllowed(RoutingContext ctx, AppContext app) {
    String path = ctx.normalizedPath();
    AuthService.Principal p = Http.principal(ctx);
    if (path.equals("/setup.html")) {
      if (!app.auth().setupNeeded()) return redirect(ctx, "/login.html");
      return true;
    }
    // 看板帳號只能看即時監視：其他頁面（首頁、我的帳號等）一律帶到即時監視；登入頁照常可開，用來換帳號
    if (p != null && p.account().isKiosk() && !path.equals("/view.html") && !path.equals("/login.html")) {
      return redirect(ctx, "/view.html");
    }
    if (path.equals("/") || path.equals("/index.html")) {
      // 首頁顯示資料來源狀態；「首頁與即時監視需要登入」開啟時要先登入（任何帳號都可看）
      if (p == null && ViewApi.loginRequired(app.settings())) return redirect(ctx, "/login.html?next=%2Findex.html");
      return true;
    }
    if (path.equals("/view.html")) {
      int status = ViewApi.accessStatus(ctx, app.settings());
      if (status == 401) return redirect(ctx, "/login.html?next=" + URLEncoder.encode(path, StandardCharsets.UTF_8));
      if (status == 403) return forbidden(ctx, "這個頁面需要「監視」權限。");
      return true;
    }
    if (path.equals("/airms.html")) {
      // 控制頁一律需要登入與權限，不受「首頁與即時監視需要登入」影響
      if (p == null) return redirect(ctx, "/login.html?next=" + URLEncoder.encode(path, StandardCharsets.UTF_8));
      if (p.account().mustChangePassword()) return redirect(ctx, "/account.html?mustChange=1");
      if (app.config().analysis()) return forbidden(ctx, "分析模式不提供 AiRMS 控制（這台不是正式機）。");
      if (ControlApi.accessStatus(ctx) != 200) return forbidden(ctx, "這個頁面需要「AiRMS 控制」權限。");
      return true;
    }
    if (path.equals("/query.html")) {
      if (p == null) return redirect(ctx, "/login.html?next=" + URLEncoder.encode(path, StandardCharsets.UTF_8));
      if (p.account().mustChangePassword()) return redirect(ctx, "/account.html?mustChange=1");
      if (QueryApi.accessStatus(ctx) != 200) return forbidden(ctx, "這個頁面需要「資料下載」權限。");
      return true;
    }
    if (path.equals("/feedstatus.html")) {
      if (p == null) return redirect(ctx, "/login.html?next=" + URLEncoder.encode(path, StandardCharsets.UTF_8));
      if (p.account().mustChangePassword()) return redirect(ctx, "/account.html?mustChange=1");
      if (FeedHealthApi.accessStatus(ctx) != 200) return forbidden(ctx, "這個頁面需要「抓取狀態」權限。");
      return true;
    }
    if (path.equals("/vdquery.html") || path.equals("/vdmap.html")) {
      if (p == null) return redirect(ctx, "/login.html?next=" + URLEncoder.encode(path, StandardCharsets.UTF_8));
      if (p.account().mustChangePassword()) return redirect(ctx, "/account.html?mustChange=1");
      boolean map = path.equals("/vdmap.html");
      if (VdQueryApi.pageStatus(ctx, map ? Permission.VD_MAP : Permission.VD_QUERY) != 200) {
        return forbidden(ctx, map ? "這個頁面需要「VD／路段地圖選取」權限。" : "這個頁面需要「VD／路段查詢」權限。");
      }
      return true;
    }
    boolean adminPage = path.startsWith("/admin-");
    if (!adminPage && !path.equals("/account.html")) return true;
    if (p == null) return redirect(ctx, "/login.html?next=" + URLEncoder.encode(path, StandardCharsets.UTF_8));
    if (adminPage && p.account().mustChangePassword()) return redirect(ctx, "/account.html?mustChange=1");
    if (adminPage && !p.account().isAdmin()) return forbidden(ctx, "這個頁面需要管理者權限。");
    return true;
  }

  private static boolean forbidden(RoutingContext ctx, String message) {
    ctx.response().setStatusCode(403).putHeader(HttpHeaders.CONTENT_TYPE, "text/html; charset=utf-8")
        .end("<!DOCTYPE html><html lang=\"zh-Hant-TW\"><meta charset=\"utf-8\"><title>AiRMS</title>"
            + "<p>" + message + "<a href=\"/index.html\">回首頁</a></p></html>");
    return false;
  }

  private static boolean redirect(RoutingContext ctx, String location) {
    ctx.response().setStatusCode(302).putHeader(HttpHeaders.LOCATION, location).end();
    return false;
  }

  /** 第三方套件放在 /vendor/<套件>-<版本>/，路徑含版本、內容不會變，可以長期快取；其他一律不快取。 */
  private static final String VENDOR_CACHE = "public, max-age=31536000, immutable";

  private static void securityHeaders(RoutingContext ctx) {
    byte[] bytes = new byte[18];
    RANDOM.nextBytes(bytes);
    String nonce = Base64.getEncoder().encodeToString(bytes);
    ctx.put(NONCE_KEY, nonce);
    HttpServerResponse r = ctx.response();
    r.putHeader("Strict-Transport-Security", "max-age=31536000; includeSubDomains");
    r.putHeader("X-Content-Type-Options", "nosniff");
    r.putHeader("X-Frame-Options", "SAMEORIGIN");
    r.putHeader("Referrer-Policy", "strict-origin-when-cross-origin");
    r.putHeader("Permissions-Policy", "geolocation=(), camera=(), microphone=()");
    r.putHeader("Cross-Origin-Opener-Policy", "same-origin");
    r.putHeader("Cross-Origin-Resource-Policy", "same-origin");
    r.putHeader("Cross-Origin-Embedder-Policy", "require-corp");
    r.putHeader("Cache-Control", ctx.normalizedPath().startsWith("/vendor/") ? VENDOR_CACHE : "no-store");
    r.putHeader("Content-Security-Policy", String.join(" ",
        "default-src 'self';",
        "script-src 'self' 'nonce-" + nonce + "' 'strict-dynamic';",
        "style-src 'self';",
        "img-src 'self' data:;",
        "font-src 'self';",
        "connect-src 'self';",
        "object-src 'none';",
        "base-uri 'self';",
        "frame-ancestors 'self';",
        "form-action 'self';"));
    ctx.next();
  }

  /**
   * 健康狀態。需要登入時，未登入只回整體狀態（給外部監測用），各來源細節與憑證資訊要登入才看得到。
   */
  private static void health(RoutingContext ctx, AppContext app) {
    Set<FeedKind> enabled = EnumSet.noneOf(FeedKind.class);
    // 分析模式不抓資料，三個來源都顯示「已停用」
    if (!app.config().analysis()) for (FeedKind k : FeedKind.values()) if (app.settings().feedEnabled(k)) enabled.add(k);
    JsonObject feeds = app.feedStatus().summary(enabled);
    boolean degraded = feeds.stream().anyMatch(e -> "DEGRADED".equals(((JsonObject) e.getValue()).getString("state")));
    JsonObject out = new JsonObject().put("status", degraded ? "DEGRADED" : "OK")
        .put("mode", app.config().analysis() ? "analysis" : "normal");
    if (Http.principal(ctx) == null && ViewApi.loginRequired(app.settings())) {
      Http.json(ctx, 200, out);
      return;
    }
    out.put("feeds", feeds);
    JsonObject backup = app.backup().status();
    out.put("backup", backup);
    TlsKeystore.Cert cert = app.tlsCert();
    if (cert != null) {
      // 憑證到期日本來就公開在 TLS 連線中，可以給未登入的首頁顯示
      java.time.Instant now = app.clock().instant();
      long left = cert.daysLeft(now);
      int warn = app.settings().intValue(SettingsService.TLS_EXPIRY_WARNING_DAYS);
      out.put("tls", new JsonObject().put("notAfter", cert.notAfterText()).put("daysLeft", left)
          .put("state", cert.expired(now) ? "EXPIRED" : left < warn ? "EXPIRING" : "OK"));
    }
    // 讀磁碟空間（statvfs）可能卡住（例如外接碟休眠），不在 event loop 上做
    Future<JsonObject> storage = ctx.vertx().<JsonObject>executeBlocking(() -> storage(app), false)
        .otherwise(e -> new JsonObject().put("error", "無法讀取磁碟空間"));
    Future<JsonObject> disk = app.backup().diskStatus().otherwiseEmpty();
    Future.join(storage, disk).onComplete(ar -> {
      out.put("storage", storage.result());
      if (disk.result() != null) backup.put("disk", disk.result());
      Http.json(ctx, 200, out);
    });
  }

  /**
   * 資料目錄所在磁碟（正式機為 SD 卡）的剩餘空間；低於「提前清除門檻」（系統設定）時 low=true。
   * system：程式所在的系統碟（Linux 為 /，Windows 為程式所在磁碟機）；與資料目錄同一個磁碟時 same=true，
   * 首頁只顯示一列。guard：空間保護的狀態（是否暫停儲存、最近一次動作）。
   */
  static JsonObject storage(AppContext app) {
    int min = app.settings().intValue(SettingsService.SPACE_CLEANUP_PERCENT);
    java.nio.file.Path dataRoot = app.volume().root();
    JsonObject o = new JsonObject().put("dataDir", dataRoot.toString())
        .put("cleanupPercent", min)
        .put("emergencyPercent", app.settings().intValue(SettingsService.SPACE_EMERGENCY_PERCENT))
        .put("guard", app.spaceGuard().toJson().put("enabled", !app.config().analysis()));
    java.nio.file.FileStore dataStore = null;
    try {
      dataStore = java.nio.file.Files.getFileStore(dataRoot);
      space(o, dataStore, min);
    } catch (java.io.IOException e) {
      o.put("error", "無法讀取磁碟空間");
    }
    java.nio.file.Path sysRoot = java.nio.file.Path.of("").toAbsolutePath().getRoot();
    JsonObject sys = new JsonObject().put("path", sysRoot == null ? "" : sysRoot.toString());
    try {
      java.nio.file.FileStore sysStore = java.nio.file.Files.getFileStore(sysRoot);
      sys.put("same", sysStore.equals(dataStore));
      space(sys, sysStore, min);
    } catch (java.io.IOException | RuntimeException e) {
      sys.put("same", false).put("error", "無法讀取系統碟空間");
    }
    return o.put("system", sys);
  }

  private static void space(JsonObject o, java.nio.file.FileStore fs, int minFreePercent) throws java.io.IOException {
    long total = fs.getTotalSpace();
    long free = fs.getUsableSpace();
    double pct = total > 0 ? free * 100.0 / total : 0;
    o.put("totalBytes", total).put("freeBytes", free).put("freePercent", Math.round(pct * 10) / 10.0)
        .put("low", pct < minFreePercent);
  }

  private static void html(RoutingContext ctx, Map<String, String> cache) {
    String path = ctx.normalizedPath();
    String file = path.equals("/") ? "index.html" : path.substring(1);
    // loadPage 對不存在的頁回 null，computeIfAbsent 就不會放進快取：亂打的網址不會讓快取一直長大
    String page = cache.computeIfAbsent(file, WebServer::loadPage);
    if (page == null) {
      ctx.next();
      return;
    }
    ctx.response().putHeader(HttpHeaders.CONTENT_TYPE, "text/html; charset=utf-8")
        .end(page.replace(NONCE_PLACEHOLDER, (String) ctx.get(NONCE_KEY)));
  }

  /** 頁面上顯示的版本號（同舊系統標題的「Version 1.3.3」）；只留安全的字元。 */
  private static final String VERSION_ATTR = " data-version=\""
      + tw.org.ncree.teles.airms.MainVerticle.APP_VERSION.replaceAll("[^0-9A-Za-z._+-]", "") + "\"";

  /** 讀 classpath 的 webroot 頁面；不存在或讀取失敗回 null（不快取），交給後面的 404。檔名已由路由的正規式限制。 */
  static String loadPage(String file) {
    try (InputStream in = WebServer.class.getClassLoader().getResourceAsStream("webroot/" + file)) {
      // 版本號放在 <html data-version>，由 common.js 填到頁首／頁尾（直接開檔案時沒有，就不顯示）
      return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8)
          .replaceFirst("<html lang=\"zh-Hant-TW\">", "<html lang=\"zh-Hant-TW\"" + VERSION_ATTR + ">");
    } catch (IOException e) {
      log.warn("讀取頁面失敗：{}", file, e);
      return null;
    }
  }
}
