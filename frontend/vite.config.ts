/**
 * Vite 开发与构建配置
 * 包含 React 插件和后端 API 开发代理
 * 保留 SSE 的实时推送和断线续传，并在本地代理层注入平台凭据。
 */
import { defineConfig, loadEnv } from "vite";
import react from "@vitejs/plugin-react";

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), "");
  const backend = env.VITE_DEV_PROXY_TARGET || "http://127.0.0.1:8080";

  return {
    plugins: [react()],
    server: {
      host: "127.0.0.1",
      port: 5173,
      proxy: {
        "/oauth2": backend,
        "/login/oauth2/code": backend,
        "/logout": backend,
        "/api": {
          target: backend,
          changeOrigin: true,
          // SSE 关键配置：关闭 http-proxy 的响应缓冲，事件即产即转
          configure: (proxy) => {
            proxy.on("proxyReq", (proxyReq) => {
              if (env.SHOP_API_TOKEN) {
                proxyReq.setHeader("Authorization", `Bearer ${env.SHOP_API_TOKEN}`);
              }
            });
            proxy.on("proxyRes", (proxyRes) => {
              // 判断是否 SSE 响应（按 content-type），禁用代理缓冲
              const isSse = (proxyRes.headers["content-type"] || "").includes(
                "text/event-stream",
              );
              if (isSse) {
                proxyRes.headers["cache-control"] = "no-cache, no-transform";
                proxyRes.headers["x-accel-buffering"] = "no";
              }
            });
          },
        },
      },
    },
  };
});
