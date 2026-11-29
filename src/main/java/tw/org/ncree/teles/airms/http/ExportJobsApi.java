package tw.org.ncree.teles.airms.http;

import io.vertx.core.http.HttpHeaders;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import tw.org.ncree.teles.airms.auth.AuthService;
import tw.org.ncree.teles.airms.query.ExportJobs;

/**
 * 背景下載工作的共用 API，掛在各下載 API 的守門之後（登入、改密碼、權限都沿用該 API）：
 * <ul>
 *   <li>GET {base}/{id}：進度（排隊位置、已處理／總數、完成時的檔名與列數、失敗或取消的原因）</li>
 *   <li>GET {base}/{id}/file：完成的檔案（瀏覽器原生下載）；第一次取得時寫操作紀錄</li>
 *   <li>DELETE {base}/{id}：取消</li>
 * </ul>
 * 工作只給建立它的登入（session）看；別人的或不存在的一律回 404，不透露是否存在。
 */
final class ExportJobsApi {
  private static final Logger log = LogManager.getLogger(ExportJobsApi.class);
  static final String NOT_FOUND = "找不到這個下載（可能已過期或伺服器重新啟動過），請重新下載";
  static final String EXPIRED = "檔案已過期，請重新下載";

  private ExportJobsApi() { }

  static void mount(Router router, String base, ExportJobs jobs, AuthService auth) {
    router.get(base + "/:id").handler(ctx -> {
      ExportJobs.Job job = jobs.find(ctx.pathParam("id"), owner(ctx));
      if (job == null) {
        Http.error(ctx, 404, NOT_FOUND);
      } else {
        Http.json(ctx, 200, job.toJson());
      }
    });
    router.get(base + "/:id/file").handler(ctx -> file(ctx, jobs, auth));
    router.delete(base + "/:id").handler(ctx -> {
      if (jobs.cancel(ctx.pathParam("id"), owner(ctx))) {
        ctx.response().setStatusCode(204).end();
      } else {
        Http.error(ctx, 404, NOT_FOUND);
      }
    });
  }

  /** 工作的擁有者：這次登入（不是帳號；同一帳號在別處的登入互不影響）。 */
  static String owner(RoutingContext ctx) {
    return Http.principal(ctx).session().publicId();
  }

  /** 送出成功：202 {jobId}。 */
  static void accepted(RoutingContext ctx, ExportJobs.Job job) {
    Http.json(ctx, 202, new JsonObject().put("jobId", job.id()));
  }

  /** 排隊的下載太多：503。 */
  static void busy(RoutingContext ctx, ExportJobs.BusyException e) {
    Http.error(ctx, 503, e.getMessage());
  }

  private static void file(RoutingContext ctx, ExportJobs jobs, AuthService auth) {
    ExportJobs.Job job = jobs.find(ctx.pathParam("id"), owner(ctx));
    if (job == null) {
      Http.error(ctx, 404, NOT_FOUND);
      return;
    }
    if (job.state() != ExportJobs.State.DONE) {
      Http.error(ctx, 409, "檔案還沒產生完成");
      return;
    }
    if (job.fileExpired()) {
      Http.error(ctx, 410, EXPIRED);
      return;
    }
    ExportJobs.Output out = job.output();
    if (job.markFetched()) {
      ExportJobs.Audit a = job.audit();
      auth.audit(Http.principal(ctx), a.action(), a.target(), a.detail().apply(out), Http.ip(ctx))
          .onFailure(e -> log.warn("記錄下載操作失敗：{}", e.getMessage()));
    }
    String name = out.fileName();
    ctx.response()
        .putHeader(HttpHeaders.CONTENT_TYPE, name.endsWith(".gz") ? "application/gzip" : "text/csv; charset=utf-8")
        .putHeader("Content-Disposition", "attachment; filename=\"" + name + "\"; filename*=UTF-8''"
            + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20"))
        .putHeader("X-Airms-File-Name", name)
        .sendFile(out.file().toString())
        .onFailure(e -> {
          // 剛好在送出前到期被刪除
          log.warn("送出下載檔失敗：{}", e.toString());
          if (!ctx.response().headWritten()) {
            ctx.response().headers().remove("Content-Disposition");
            Http.error(ctx, 410, EXPIRED);
          }
        });
  }
}
