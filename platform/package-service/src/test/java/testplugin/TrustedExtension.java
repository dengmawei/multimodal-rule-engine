package testplugin;

import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.sdk.*;

/** 安装测试包的两个扩展入口共用一份类字节，构造可行，业务调用会使验证失败。 */
public final class TrustedExtension implements PackageAsyncExecutor, PublicValueCodec {
  public PublicValue execute(PublicValue parameters, AsyncWorkContext work) { throw new AssertionError(); }
  public byte[] encode(PublicValue value) { throw new AssertionError(); }
  public PublicValue decode(byte[] value) { throw new AssertionError(); }
}
