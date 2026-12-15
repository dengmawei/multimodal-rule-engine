package testplugin;

import io.gewu.platform.sdk.InputEvent;
import io.gewu.platform.sdk.Operator;
import io.gewu.platform.sdk.OperatorContext;
import io.gewu.platform.sdk.OperatorFactory;
import io.gewu.platform.sdk.OutputCollector;
import io.gewu.platform.sdk.ResolvedNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** 验收反例。close 返回后仍故意保留一个持有回环连接的后台线程。 */
public final class LeakingWorkerFactory implements OperatorFactory {
  @Override public Operator create(ResolvedNode node,OperatorContext context) { return new Opened(); }

  public static final class Opened implements Operator {
    @Override public void open() {
      int port;
      try {
        port=Integer.parseInt(Files.readString(Path.of(System.getProperty("java.io.tmpdir"),"fixture-leak-port")).strip());
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
      var thread=new Thread(() -> holdSocket(port),"fixture-plugin-lease");
      thread.setDaemon(true);
      thread.start();
    }

    @Override public void onEvent(InputEvent input,OutputCollector output) { throw new AssertionError("unexpected event"); }

    @Override public void close() {
      try {
        Files.writeString(Path.of(System.getProperty("java.io.tmpdir"),"fixture-plugin-close.txt"),"CLOSE\n",
            StandardOpenOption.CREATE,StandardOpenOption.APPEND);
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
    }

    private static void holdSocket(int port) {
      try (var socket=new Socket("127.0.0.1",port)) {
        socket.getOutputStream().write(1);
        socket.getInputStream().read();
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
    }
  }
}
