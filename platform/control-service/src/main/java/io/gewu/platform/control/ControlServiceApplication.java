package io.gewu.platform.control;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;

/** 控制面独立制品。数据源、上游服务和启用范围由外置配置装配。 */
@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
public class ControlServiceApplication {
  public static void main(String[] args) {
    SpringApplication.run(ControlServiceApplication.class, args);
  }
}
