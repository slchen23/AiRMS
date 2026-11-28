package tw.org.ncree.teles.airms.auth;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 防止登入被大量嘗試灌爆：每次嘗試都要做一次 Argon2 雜湊（64 MiB 記憶體），雜湊執行緒只有 2 條。
 * 同時等待驗證的密碼超過 {@link #MAX_IN_FLIGHT} 個時，新的嘗試不排進雜湊佇列、不寫登入紀錄，直接請對方稍後再試（429）。
 * 刻意不依來源 IP 計算（比照 EMS，多人可能共用同一個對外 IP），也不鎖帳號；帳號冷卻見 {@link LoginProtection}。
 */
public final class LoginThrottle {
  static final int MAX_IN_FLIGHT = 8;

  private final AtomicInteger inFlight = new AtomicInteger();

  /** 取得一個密碼驗證名額；回傳 false 表示目前太多人在驗證，應拒絕。成功取得後必須呼叫 {@link #release()}。 */
  public boolean tryAcquire() {
    if (inFlight.incrementAndGet() > MAX_IN_FLIGHT) {
      inFlight.decrementAndGet();
      return false;
    }
    return true;
  }

  public void release() {
    inFlight.decrementAndGet();
  }
}
