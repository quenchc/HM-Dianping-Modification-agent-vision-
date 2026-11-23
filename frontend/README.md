# 前端源码副本

仓库里的前端不是构建产物，而是直接由 Nginx 托管的静态文件。当前 Nginx 目录在仓库外：

- 运行目录：`D:\BaiduNetdiskDownload\nginx-1.18.0\html\hmdp`
- 仓库副本：`frontend/hmdp/`

## 已修改的文件

- `shop-detail.html`：秒杀按钮收到 202 后每 500ms 轮询
  `GET /api/voucher-order/result/{requestId}`，终态停止；503/429 分别提示。
  副本已与部署目录同步，复核时以仓库副本为准。

## 部署方式

把 `frontend/hmdp/shop-detail.html` 覆盖到：

```
D:\BaiduNetdiskDownload\nginx-1.18.0\html\hmdp\shop-detail.html
```

Nginx 配置需要包含：

- `/api` 反向代理到 `127.0.0.1:8081`
- `/api/voucher-order/stream/` 单独关闭 `proxy_buffering`
- `X-Trace-Id` 透传

参考 `infra/nginx/hmdp-trace.conf` 与本机 `conf/nginx.conf`。

## 说明

- 只把改动过的页面放进仓库，不复制第三方 `vue.js/axios.min.js/element.js`；
- 生产化时应改成前端构建流程，当前演示项目保持原生 JS + Nginx 静态托管。
