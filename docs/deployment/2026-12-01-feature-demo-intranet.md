# 内网功能演示加载修复

现场表现为“演示页面未能加载”，独立 `database-comparison.html?embedded=1` 文档被阻断，控制台出现 HTTP 401 和 `X-Frame-Options: DENY`。截图未包含完整响应信息，尚不能确认 401 与 DENY 是否来自同一响应。启用认证时，原独立报告路径不在匿名放行清单中；当前后端对精确报告路径应返回 `SAMEORIGIN`，现场 `DENY` 的具体来源尚未确认。本地已在主动模拟报告返回 401 与 DENY 的条件下复现旧版失败。

本次将已有报告内容随前端打入专用懒加载模块，通过 `iframe.srcdoc` 在原右侧区域展示，不再单独请求报告 HTML。内嵌副本指定 `about:srcdoc` 作为 base，章节锚点仍在报告内跳转。报告图片、交互和样式保持自包含，独立离线 HTML 继续保留。

## 升级步骤

1. 使用本轮修复源码包。包内 `src/main/resources/static` 已包含重新构建的前端，无需再次安装 Node 或下载前端工程。
2. 备份现场现有 JAR 和外置配置；使用 JDK 17，在解压目录运行 `mvn package -DskipTests`。
3. 按现场现有服务方式停服、替换 `target` 中生成的应用 JAR，沿用原外置配置启动。
4. 浏览器强制刷新，进入“功能演示 → 数据库比对功能演示”。
5. 核对报告图片、章节导航及演示按钮。Network 中不应再出现该菜单发起的独立 `database-comparison.html?embedded=1` 文档请求；开发者工具中的 iframe 文档为 `about:srcdoc`。

若自行从两个仓库构建，应先拉取远程 `main`，将前端构建至实际后端工程的 `src/main/resources/static`，再执行 Maven 打包；仅更新后端源码而继续使用旧静态资源不会包含本次修复。

本次不新增数据库迁移，不修改 BD，也不修改后端鉴权、CSRF 或全站 frame 响应头。无需通过关闭登录校验或放开全站 iframe 来处理此故障。

## 回退

停服后恢复原 JAR 与外置配置，按原方式启动；本次无数据库结构回滚项。
