package tw.org.ncree.teles.airms.auth;

import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;

/**
 * 功能權限，由管理者逐帳號勾選。管理者角色本身擁有 adminImplicit 的權限；
 * 不是 adminImplicit 的（內部工具，例如 VD／路段查詢）管理者也要另外勾選，業主的管理者帳號因此看不到。
 */
public enum Permission {
  AIRMS_CONTROL("AiRMS 控制", "讀取與設定 AiRMS 設備的儀控敏感性與開關，也可看即時監視", true),
  DATA_DOWNLOAD("資料下載", "依匝道與時間區間下載儀控時制", true),
  VIEW("監視", "看即時監視；系統設定「首頁與即時監視需要登入」開啟時才需要", true),
  VD_QUERY("VD／路段查詢", "內部用：用清單選 VD／路段，下載原始資料（健康檢測）；管理者也要另外勾選", false),
  VD_MAP("VD／路段地圖選取", "內部用：在路網圖上點選或框選 VD／路段，下載原始資料（健康檢測）；管理者也要另外勾選", false),
  FEED_STATUS("抓取狀態", "內部用：查看各來源什麼時段沒有抓到資料（停機、失敗、拒收、來源沒更新）；管理者也要另外勾選", false);

  private final String label;
  private final String description;
  private final boolean adminImplicit;

  Permission(String label, String description, boolean adminImplicit) {
    this.label = label;
    this.description = description;
    this.adminImplicit = adminImplicit;
  }

  /** 管理者角色是否自動擁有。 */
  public boolean adminImplicit() {
    return adminImplicit;
  }

  /** 管理者角色自動擁有的權限。 */
  public static Set<Permission> adminDefaults() {
    EnumSet<Permission> s = EnumSet.noneOf(Permission.class);
    for (Permission p : values()) if (p.adminImplicit) s.add(p);
    return s;
  }

  public String label() {
    return label;
  }

  public String description() {
    return description;
  }

  public static Optional<Permission> parse(String s) {
    for (Permission p : values()) if (p.name().equals(s)) return Optional.of(p);
    return Optional.empty();
  }
}
