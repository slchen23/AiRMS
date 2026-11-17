package tw.org.ncree.teles.airms.http;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import tw.org.ncree.teles.airms.auth.AuthService;
import tw.org.ncree.teles.airms.auth.Permission;
import tw.org.ncree.teles.airms.config.AppConfig;
import tw.org.ncree.teles.airms.settings.SettingsService;
import tw.org.ncree.teles.airms.view.LiveViewService;
import tw.org.ncree.teles.airms.view.RampService;
import tw.org.ncree.teles.airms.view.TrafficRules;

/**
 * 即時監視 API（/api/view/*），只讀。系統設定「首頁與即時監視需要登入」開啟（預設）時，
 * 需登入且有「監視」或「AiRMS 控制」權限；關閉則不需登入（只適合內網）。
 */
final class ViewApi {
  static final String REQUIRE_LOGIN = "view.requireLogin";

  private final RampService ramps;
  private final LiveViewService live;
  private final SettingsService settings;
  private final AppConfig.View display;

  ViewApi(RampService ramps, LiveViewService live, SettingsService settings, AppConfig.View display) {
    this.ramps = ramps;
    this.live = live;
    this.settings = settings;
    this.display = display;
  }

  void mount(Router router) {
    router.route("/api/view/*").handler(this::guard);
    // 套用「路網匝道」管理頁修改（隱藏、RMS 代碼）後的路網；圖例文字依系統設定的速度分級門檻；
    // display 為 config.json 的 view 區塊（匝道圓圈數字的大小、要不要再加粗）
    router.get("/api/view/network").handler(ctx ->
        Http.json(ctx, 200, withLegend(ramps.effectiveNetwork(), settings.speedSteps())
            .put("display", displayJson(display))));
    router.get("/api/view/live").handler(ctx -> Http.respond(ctx, live.current(), j -> Http.json(ctx, 200, j)));
  }

  static JsonObject displayJson(AppConfig.View v) {
    return new JsonObject()
        .put("rampRateFontSize", v.rampRateFontSize())
        .put("rampRateBold", v.rampRateBold())
        .put("rampRate2Bold", v.rampRate2Bold())
        .put("rampRate3Bold", v.rampRate3Bold())
        .put("rampOutsideBold", v.rampOutsideBold());
  }

  /** 圖例文字換成目前門檻（顏色不變）；不修改傳入的物件。 */
  static JsonObject withLegend(JsonObject net, TrafficRules.SpeedSteps steps) {
    JsonObject out = net.copy();
    JsonArray legend = steps.legendJson();
    for (Object o : out.getJsonArray("speedClasses")) {
      JsonObject c = (JsonObject) o;
      for (Object l : legend) {
        JsonObject x = (JsonObject) l;
        if (x.getString("key").equals(c.getString("key"))) c.put("label", x.getString("label"));
      }
    }
    return out;
  }

  private void guard(RoutingContext ctx) {
    int status = accessStatus(ctx, settings);
    if (status == 401) Http.error(ctx, 401, "請先登入");
    else if (status == 403) Http.error(ctx, 403, "沒有監視權限");
    else ctx.next();
  }

  /** 系統設定「首頁與即時監視需要登入」。 */
  static boolean loginRequired(SettingsService settings) {
    return settings.boolValue(REQUIRE_LOGIN);
  }

  /** 200 可看、401 需登入、403 沒有權限。頁面守門也用這個判斷。 */
  static int accessStatus(RoutingContext ctx, SettingsService settings) {
    if (!loginRequired(settings)) return 200;
    AuthService.Principal p = Http.principal(ctx);
    if (p == null) return 401;
    // 有「AiRMS 控制」權限的人在 AiRMS 控制頁也要看路網圖，視同可監視
    return p.account().can(Permission.VIEW) || p.account().can(Permission.AIRMS_CONTROL) ? 200 : 403;
  }
}
