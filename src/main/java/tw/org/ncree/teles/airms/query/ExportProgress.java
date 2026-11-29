package tw.org.ncree.teles.airms.query;

/**
 * 產生下載檔時回報進度、檢查是否已取消（在 worker 執行緒上呼叫）。
 * 產生檔案的迴圈每處理一個時間點（或一期）呼叫一次 {@link #checkCancelled()}，取消後在下一個檢查點停止。
 */
public interface ExportProgress {
  /** 不回報、永不取消（直接產生檔案、不經過背景工作時用）。 */
  ExportProgress NONE = new ExportProgress() {
    @Override
    public void total(long total) { }

    @Override
    public void advance(long n) { }

    @Override
    public void checkCancelled() { }
  };

  /** 知道總數時呼叫；沒呼叫時畫面只顯示已處理的數量。 */
  void total(long total);

  void advance(long n);

  /** 已取消時丟 {@link java.util.concurrent.CancellationException}。 */
  void checkCancelled();
}
