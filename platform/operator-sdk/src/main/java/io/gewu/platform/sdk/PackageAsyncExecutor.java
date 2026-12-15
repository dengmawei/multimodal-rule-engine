package io.gewu.platform.sdk;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue;
import java.util.Map;

/** 随包独立构造，每个对象串行执行；open/close 仅管理资源，执行结果由宿主登记。 */
@FunctionalInterface
public interface PackageAsyncExecutor extends AutoCloseable {
  default void open(Map<Identity, ResourceSnapshot> resources) throws Exception {}
  PublicValue execute(PublicValue parameters, AsyncWorkContext work) throws Exception;
  @Override default void close() throws Exception {}
}
