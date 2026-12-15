package io.gewu.platform.packages.bootstrap;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 包管理服务独立入口：负责上传材料、包校验、目录、用途引用和包侧审计。
 * 业务装配由配置开关控制；入口不内置业务参数、不执行建表或迁移。
 * 数据源由显式配置模块创建，避免缺少环境时意外连接默认数据库。
 */
@SpringBootApplication(
    scanBasePackages = "io.gewu.platform.packages",
    exclude = org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration.class)
public class PackageServiceApplication {
  public static void main(String[] args) {
    SpringApplication.run(PackageServiceApplication.class, args);
  }
}
