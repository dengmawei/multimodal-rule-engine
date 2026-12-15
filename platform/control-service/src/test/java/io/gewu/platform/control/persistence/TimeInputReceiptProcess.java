package io.gewu.platform.control.persistence;

import io.gewu.platform.control.config.ControlPersistence;
import java.nio.file.Path;

public final class TimeInputReceiptProcess {
  public static void main(String[] args) throws Exception {
    try (var source = ControlPersistence.dataSource(TimeInputExternalIT.configuration(Path.of(args[0])))) {
      var store = TimeInputExternalIT.store(source);
      var actor = TimeInputExternalIT.actor(args[1]);
      var run = store.find(actor, args[2]);
      var receipt = store.readTimeInputReceipt(actor, run, args[3]);
      if (!receipt.state().equals("DURABLE_ACCEPTED")) throw new IllegalStateException("unexpected receipt state");
      System.out.println("digest=" + receipt.digest());
    }
  }
}
