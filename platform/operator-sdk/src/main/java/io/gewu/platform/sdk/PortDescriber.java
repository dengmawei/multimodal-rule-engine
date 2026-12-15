package io.gewu.platform.sdk;

/** 可选的配置驱动端口声明。端口发现先于输入解析，只接收冻结的有效配置。 */
public interface PortDescriber {
  PortShape describePorts(ConfigView normalizedConfig);
}
