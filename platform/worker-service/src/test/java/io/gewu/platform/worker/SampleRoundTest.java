package io.gewu.platform.worker;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.contracts.PackageDigest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class SampleRoundTest {
  @Test void receiptBindsCompleteWorkAndPreservesOutputOrder() {
    var work = new SampleRound.Work("command","session","run",digest("command"),digest("layout"),"stage","unit",
        "permit","branch",1,1,"delivery",digest("event"),"event",1735689600000L);
    var good = SampleRound.Result.of(work,List.of("a","b"));
    good.require(work);
    assertNotEquals(good,SampleRound.Result.of(work,List.of("b","a")));
    var forged = new SampleRound.Result(good.workDigest(),List.of("b","a"),good.outputDigest());
    assertThrows(IllegalArgumentException.class,() -> forged.require(work));
  }

  private static String digest(String value) {
    return PackageDigest.ofBytes(value.getBytes(StandardCharsets.UTF_8)).value();
  }
}
