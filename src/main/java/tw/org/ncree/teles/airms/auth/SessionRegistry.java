package tw.org.ncree.teles.airms.auth;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 登入中的 Session（只在記憶體，重啟後需重新登入）。
 * Cookie 只放隨機 token；記憶體裡用 token 的 SHA-256 當鍵，另給每個 Session 一個公開編號供管理頁強制登出，
 * 公開編號不能拿來登入。兩種期限：閒置逾時，以及從登入起算的最長有效時間（看板帳號的登入不受最長有效時間限制）。
 */
public final class SessionRegistry {
  private static final SecureRandom RANDOM = new SecureRandom();

  /** 期限：閒置多久失效、登入後最長多久失效（毫秒）。由系統設定決定，每次檢查時傳入，改了設定立即套用。 */
  public record Limits(long idleMs, long absoluteMs) { }

  public static final class Session {
    final String publicId;
    final long accountId;
    final String csrfToken;
    final long createdAtMs;
    volatile long lastSeenMs;
    final String ip;
    final String userAgent;
    /** true 表示不受最長有效時間限制（看板帳號），只看閒置。 */
    final boolean noAbsoluteLimit;

    Session(String publicId, long accountId, String csrfToken, long nowMs, String ip, String userAgent,
            boolean noAbsoluteLimit) {
      this.noAbsoluteLimit = noAbsoluteLimit;
      this.publicId = publicId;
      this.accountId = accountId;
      this.csrfToken = csrfToken;
      this.createdAtMs = nowMs;
      this.lastSeenMs = nowMs;
      this.ip = ip;
      this.userAgent = userAgent;
    }

    public String publicId() {
      return publicId;
    }

    public long accountId() {
      return accountId;
    }

    public String csrfToken() {
      return csrfToken;
    }

    public long createdAtMs() {
      return createdAtMs;
    }

    public long lastSeenMs() {
      return lastSeenMs;
    }

    public String ip() {
      return ip;
    }
  }

  /** 一般帳號建立登入的結果：成功時 created 有值；已在別處登入時 conflict 為那個登入。 */
  public record Exclusive(Created created, Session conflict) { }

  /** 新建立的 Session 與要放進 Cookie 的 token（token 只在這裡出現一次）。 */
  public record Created(String token, Session session) { }

  private final Map<String, Session> byTokenHash = new ConcurrentHashMap<>();
  private final LongSupplier clock;

  public SessionRegistry(LongSupplier clock) {
    this.clock = clock;
  }

  public synchronized Created create(long accountId, String ip, String userAgent) {
    return create(accountId, ip, userAgent, false);
  }

  private synchronized Created create(long accountId, String ip, String userAgent, boolean noAbsoluteLimit) {
    String token = random(32);
    Session s = new Session(random(12), accountId, random(24), clock.getAsLong(), ip, userAgent, noAbsoluteLimit);
    byTokenHash.put(hash(token), s);
    return new Created(token, s);
  }

  /**
   * 看板帳號：同一時間只能有一個登入，後登入的優先——先登出這個帳號其他所有登入，再建立新的（不受最長有效時間限制）。
   * 看板電腦重開機後，原本的登入還沒閒置逾時也能馬上重新登入。回傳新登入與被登出的數量。
   */
  public synchronized Replaced createReplacing(long accountId, String ip, String userAgent) {
    int removed = removeAccount(accountId, null);
    return new Replaced(create(accountId, ip, userAgent, true), removed);
  }

  /** 看板帳號登入的結果：新的登入，以及被它取代而登出的登入數量。 */
  public record Replaced(Created created, int removed) { }

  private static boolean expired(Session s, long now, Limits limits) {
    return now - s.lastSeenMs > limits.idleMs() || (!s.noAbsoluteLimit && now - s.createdAtMs > limits.absoluteMs());
  }

  /**
   * 一般帳號同一時間只能有一個登入：這個帳號已有其他未逾時的登入時不建立，回傳那個登入（由呼叫端拒絕新登入）。
   * ownToken 是這個瀏覽器原本的登入（重新登入時不算「別處」）。檢查與建立在同一個鎖內，兩個同時登入只會成功一個。
   */
  public synchronized Exclusive createExclusive(long accountId, String ip, String userAgent, Limits limits,
                                                String ownToken) {
    Session other = otherActive(accountId, ownToken, limits);
    if (other != null) return new Exclusive(null, other);
    return new Exclusive(create(accountId, ip, userAgent), null);
  }

  /** 這個帳號除了 ownToken 之外、仍有效（未逾時）的登入；沒有回傳 null。不更新最後活動時間。 */
  public Session otherActive(long accountId, String ownToken, Limits limits) {
    String own = ownToken == null || ownToken.isEmpty() || ownToken.length() > 100 ? null : hash(ownToken);
    long now = clock.getAsLong();
    Session found = null;
    for (var e : byTokenHash.entrySet()) {
      Session s = e.getValue();
      if (s.accountId != accountId || e.getKey().equals(own)) continue;
      if (expired(s, now, limits)) {
        byTokenHash.remove(e.getKey());
        continue;
      }
      if (found == null || s.lastSeenMs > found.lastSeenMs) found = s;
    }
    return found;
  }

  /** 找到且未逾時就更新最後活動時間並回傳；逾時則移除。 */
  public Session touch(String token, Limits limits) {
    if (token == null || token.isEmpty() || token.length() > 100) return null;
    String key = hash(token);
    Session s = byTokenHash.get(key);
    if (s == null) return null;
    long now = clock.getAsLong();
    if (expired(s, now, limits)) {
      byTokenHash.remove(key);
      return null;
    }
    s.lastSeenMs = now;
    return s;
  }

  public void removeByToken(String token) {
    if (token != null) byTokenHash.remove(hash(token));
  }

  /** 管理頁強制登出；回傳被登出的帳號編號，找不到回 null。 */
  public Long removeByPublicId(String publicId) {
    for (var e : byTokenHash.entrySet()) {
      if (e.getValue().publicId.equals(publicId)) {
        byTokenHash.remove(e.getKey());
        return e.getValue().accountId;
      }
    }
    return null;
  }

  /** 帳號被停用、改密碼等情況：登出該帳號的所有 Session（可保留一個，例如自己改密碼時的目前 Session）。 */
  public int removeAccount(long accountId, String keepPublicId) {
    int n = 0;
    for (var e : byTokenHash.entrySet()) {
      Session s = e.getValue();
      if (s.accountId == accountId && !s.publicId.equals(keepPublicId)) {
        byTokenHash.remove(e.getKey());
        n++;
      }
    }
    return n;
  }

  public void purgeExpired(Limits limits) {
    long now = clock.getAsLong();
    byTokenHash.entrySet().removeIf(e -> expired(e.getValue(), now, limits));
  }

  public JsonArray toJson(Map<Long, Account> accounts) {
    List<Session> list = new ArrayList<>(byTokenHash.values());
    list.sort(Comparator.comparingLong((Session s) -> s.lastSeenMs).reversed());
    JsonArray out = new JsonArray();
    for (Session s : list) {
      Account a = accounts.get(s.accountId);
      out.add(new JsonObject().put("id", s.publicId).put("accountId", s.accountId)
          .put("username", a == null ? "?" : a.username()).put("displayName", a == null ? "" : a.displayName())
          .put("createdAt", s.createdAtMs).put("lastSeenAt", s.lastSeenMs).put("ip", s.ip).put("userAgent", s.userAgent));
    }
    return out;
  }

  static String random(int bytes) {
    byte[] b = new byte[bytes];
    RANDOM.nextBytes(b);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
  }

  static String hash(String token) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
