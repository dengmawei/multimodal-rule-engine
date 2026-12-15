package io.gewu.platform.workbench.bootstrap;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 工作台独立入口：负责页面会话、配置预览和跨服务请求转发。
 * 包目录与原材料权威记录仍由包管理服务持有；工作台不能跨服务直接写表。
 * 端口、寻址、功能开关和仓库外配置路径均来自配置文件。
 */
@SpringBootApplication(scanBasePackages = "io.gewu.platform.workbench",
    exclude = org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration.class)
public class WorkbenchServiceApplication {
  public static void main(String[] args) {
    SpringApplication.run(WorkbenchServiceApplication.class, args);
  }
}
