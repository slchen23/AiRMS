package tw.org.ncree.teles.airms.query;

import java.util.concurrent.CancellationException;

/** 測試用：記下產生檔案時回報的總數與進度；檢查次數超過 cancelAfterChecks 時當作已取消。 */
final class TestProgress implements ExportProgress {
  long total = -1;
  long done;
  int checks;
  int cancelAfterChecks = Integer.MAX_VALUE;

  static TestProgress cancelling(int afterChecks) {
    TestProgress p = new TestProgress();
    p.cancelAfterChecks = afterChecks;
    return p;
  }

  @Override
  public void total(long total) {
    this.total = total;
  }

  @Override
  public void advance(long n) {
    done += n;
  }

  @Override
  public void checkCancelled() {
    checks++;
    if (checks > cancelAfterChecks) throw new CancellationException("測試取消");
  }
}
