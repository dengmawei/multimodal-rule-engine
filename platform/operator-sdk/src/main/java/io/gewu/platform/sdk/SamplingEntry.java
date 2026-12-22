package io.gewu.platform.sdk;

import java.lang.annotation.*;

/** 新采样组工厂的制品声明。原包摘要由宿主另行核验，不能由包自证。 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface SamplingEntry {
  String packageId();
  String packageVersion();
  String operatorType();
}
