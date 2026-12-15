# T06 Nginx 双来源配置评审样例

2026-11-26；仅供部署评审，未安装、启动 Nginx 或修改共享环境。真实环境地址、权限尚未取得，本文不作为 Nginx 验收。配置针对**同一隔离测试主机、仅回环 HTTP**，不适用于远程传送真实凭据或 HTTPS 终止；后者需要明确可信代理与 scheme 转发边界后另验。

## 1. 绑定与所有权

| 对象 | 示例值/约束 |
|---|---|
| 管理 origin | `http://management.example.test:8080` |
| 插件 origin | `http://plugins.example.test:8081`，与管理 hostname 不同 |
| 包服务 | 回环 `127.0.0.1:18080`，插件 origin 配置必须与上值精确一致 |
| 工作台服务 | 回环 `127.0.0.1:18081`；包调用经已有服务鉴权与寻址接口 |
| Vue dist | 本机 `/srv/gewu/workbench/dist`，只读预构建制品示意路径 |
| 域名 | 需部署者在隔离环境解析到回环；本轮不修改 hosts/DNS |

下面是放入既有 `http` 上下文的 Linux 路径样例。没有共享配置写入授权时不得直接部署。只在同机测试使用回环监听，外部系统不能直接访问后端端口；API 仍验证真实测试身份，不信任代理提供的 actor/space。

## 2. 可评审配置

```nginx
server {
    listen 127.0.0.1:8080 default_server;
    server_name management.example.test;
    if ($http_host != "management.example.test:8080") { return 404; }
    root /srv/gewu/workbench/dist;
    access_log off;
    # 本机测试避免错误日志记录带资源凭据的 URI；非生产诊断须使用脱敏渠道。
    error_log /dev/null;
    add_header Cache-Control "no-store" always;
    add_header Referrer-Policy "no-referrer" always;
    add_header X-Content-Type-Options "nosniff" always;
    add_header Content-Security-Policy "frame-src http://plugins.example.test:8081; object-src 'none'" always;

    location = /workbench-runtime.json {
        default_type application/json;
        return 200 '{"pluginOrigin":"http://plugins.example.test:8081"}';
    }
    location ^~ /plugin/ { return 404; }
    location /api/ {
        proxy_pass http://127.0.0.1:18081;
        proxy_set_header Host $http_host;
        proxy_set_header Cookie "";
        proxy_set_header Forwarded "";
        proxy_set_header X-Forwarded-Host "";
        proxy_set_header X-Forwarded-Proto "";
        proxy_cache off;
        proxy_next_upstream off;
    }
    location / { try_files $uri $uri/ /index.html; }
}

server {
    listen 127.0.0.1:8081 default_server;
    server_name plugins.example.test;
    if ($http_host != "plugins.example.test:8081") { return 404; }
    access_log off;
    error_log /dev/null;
    location ^~ /plugin/t06/ {
        limit_except GET { deny all; }
        proxy_pass http://127.0.0.1:18080;
        # 包服务实际 scheme 仍为 HTTP；Host 保留外部端口，匹配精确 origin。
        proxy_set_header Host $http_host;
        proxy_set_header Authorization "";
        proxy_set_header X-Gewu-Service-Authorization "";
        proxy_set_header Cookie "";
        proxy_set_header Forwarded "";
        proxy_set_header X-Forwarded-Host "";
        proxy_set_header X-Forwarded-Proto "";
        proxy_hide_header Set-Cookie;
        proxy_cache off;
        proxy_next_upstream off;
        # 保留包服务的 CSP/no-store/no-referrer/nosniff，不用缓存替代每次授权。
    }
    location / { return 404; }
}
```

`proxy_pass` 不附带替代 URI，保持包服务完整路径检查；Host 包含外部端口。管理请求的 Authorization 只转到管理服务，插件入口主动清除管理凭据与委托头。服务内部 token 不由 Nginx 注入。浏览器宿主自身也在创建 iframe 前安装精确 `frame-src`，两个限制取交集，不能由插件放宽。

## 3. 环境取得后的验证清单

1. 仅在授权的本平台配置范围执行语法检查、启动/重载；确认不覆盖其他 server，保留回退文件。
2. 以实际 origin 绑定两个服务；校验错误 Host、管理 origin 访问插件路径、插件 origin 访问管理 API 都被拒绝。
3. 重跑真实 B2：目录、完整页面、Schema、精确值、重载、持久关闭与引用释放；实际检查 CSP/header/cookie/导航边界。
4. 验证代理中断/响应未知查询原责任，不将 Nginx 状态码等同于数据库提交。资源路径不记录原始凭据；日志能力与脱敏单独验收。
5. HTTPS 部署不能套用此 HTTP 样例直接宣布兼容。当前应用核验实际 scheme，不读取任意 Forwarded；明确 TLS 到后端或受信代理适配方式后再验证，不能关闭来源校验。

## 4. 官方核对依据

查询日期 2026-11-26：[代理模块](https://nginx.org/en/docs/http/ngx_http_proxy_module.html) 用于核对 `proxy_pass`、Host/空值请求头及重试控制；[核心 HTTP 模块](https://nginx.org/en/docs/http/ngx_http_core_module.html) 用于核对 location 和 `limit_except`；[响应头模块](https://nginx.org/en/docs/http/ngx_http_headers_module.html) 用于核对 `add_header ... always`。文档核对不代替实际 `nginx -t` 与浏览器集成测试，尚未确定或更换部署版本。
