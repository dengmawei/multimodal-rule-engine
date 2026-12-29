package io.gewu.platform.worker.ingress.backup;

import org.junit.jupiter.api.Test;

/** 单独选择本入口。宿主在供数前暂停本轮空表合并，并在退出时恢复。 */
class RawBackupSplitGroupIT {
  @Test void stopOnConflictWithPhysicalCopiesAcrossSeparateInserts() throws Exception {
    new RawBackupGroupIT().compare(RawBackupGroupIT.ConflictSeed.SEPARATE_REQUESTS);
  }
}
