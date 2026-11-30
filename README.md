# 工地视频监控交接

## 目录

| 目录 | 用途 |
| --- | --- |
| `frontend-runtime/` | 当前监控单页的 HTML、JS、CSS，以及 Node 网关和登录会话代码 |
| `backend-source/` | Java 后端源码。从 `pm/projectProducer` 和 `pm/projectConsumer` 看监控接口，`zuul` 是 API 网关，`user` 负责登录 |
| `backend-config/` | Eureka、数据库、Redis 等本机配置 |
| `database/` | 四张监控业务表的结构和初始数据，包含 7 个项目、6 个摄像头点位及其关联单位和部门。[查看 Navicat 导入说明](database/README.md) |
| `private/backend-jars/` | 单独交接的 9 个可运行 JAR，合计约 1.21 GB |
| `private/camera.local.sql` | 单独交接的萤石真机配置，由有设备权限的同学导入 |

## 前置条件

| 工具 | 本机交付版本和用途 |
| --- | --- |
| Windows、PowerShell、Git | 克隆仓库，在 PowerShell 启动和停止服务 |
| Node.js **24.22.3** | 运行前端 Node 网关。当前页面是编译包，启动时直接用 Node 即可 |
| Temurin JDK **8u504** | 运行现有 Java JAR。把 Java 8 的 `bin` 加入 PATH，使用 `java -version` 确认 |
| MySQL Community Server **8.4.9** | 用 Navicat 导入四表查看库。运行旧 Java 服务时使用本机 TCP **13306** 上已配置的 `vue_antd_admin` |
| Redis **3.0.504** | 原本机运行版本，监听本机 TCP **16379**。交接配置使用本机 Redis，保持仅本机可访问 |
| IDEA、Maven | 查看和构建 Java 源码时用。各模块以自己的 `pom.xml` 导入；全量重编译还需要相应的公共 Maven 依赖、厂商库和开发配置 |
| 浏览器、萤石设备访问权限 | 本机需能访问萤石云，使用的应用凭据须能访问所选设备通道 |

Redis 用于保存 Java 后端的登录会话。Zuul 用它验证登录令牌，项目服务用它获取当前用户并校验取流权限。浏览器侧的 JWT 由 Node 网关换回原来的后端令牌，Java 服务仍需要 Redis。

## Navicat 四表交接

在 Navicat 新建空库 `watchdog_handoff`，依次导入 `database/schema.sql` 和 `database/seed.sql`。导入后可查看项目、摄像头、公司和部门四张表。

## Windows 运行现有 Java 服务

旧 Java 后端的登录和项目列表依赖原运行库的用户、权限、系统配置及项目关联表。启动旧后端前，需要已有的 `vue_antd_admin` 运行库和 JAR。四表库用于在 Navicat 查看数据。

1. 在仓库根目录运行 `node --version` 和 `java -version`，确认 PATH 命中上表的版本。
2. 把运行 JAR 放入 `private/backend-jars/`，在本机启动 MySQL 和 Redis，端口分别为 13306 和 16379。
3. 在根目录运行 `powershell -NoProfile -ExecutionPolicy Bypass -File .\Start-Monitor.ps1`，按提示输入 `backend-config/database-local.properties` 里配置的本机 MySQL 账号密码。脚本启动 Java 服务和 Node 网关。
4. 等待后台注册，再打开 [本机监控页面](http://127.0.0.1:18080/hbgpc/video/)。后端和网关的输出写入 `logs/`。关闭本次应用进程时，运行 `powershell -NoProfile -ExecutionPolicy Bypass -File .\Stop-Monitor.ps1`。

默认端口为 Eureka 8081、用户 8082、Zuul 8085、文件 8087、项目 Producer 8091、项目 Consumer 8092、流程 8093、定制 8116、API 工具 8192、页面 18080。验收按“登录 → 选项目 → 选点位 → 实时画面持续更新”进行。
