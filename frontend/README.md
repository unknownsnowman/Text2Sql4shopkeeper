# 电商问数前端

React 问数工作台通过 Java 平台提交查询，展示 SSE 进度、澄清选项和结果表格。根目录 README 提供完整启动顺序。

```powershell
$env:SHOP_API_TOKEN = "your-private-platform-token"
pnpm install --frozen-lockfile
pnpm dev
```

开发服务器默认监听 `127.0.0.1:5173`。Vite 将 `/api` 转发至 `http://127.0.0.1:8080`，并在服务端注入 `SHOP_API_TOKEN`。可通过 `VITE_DEV_PROXY_TARGET` 更改转发地址。

部署 OIDC 版本时，使用同源反向代理将 `/api/`、`/oauth2/`、`/login/oauth2/code/` 和 `/logout` 路由至 Java 平台，并为 SSE 关闭代理缓冲。Java 负责登录、会话和 CSRF 校验。构建命令为 `pnpm run build`。
