# WatchDogSys · 武汉工地视频监控系统（四表免登录版）

本项目为精简后的单页监控系统，**仅需 4 张 MySQL 表 + 单个 Spring Boot JAR** 即可完整运行（无需 Redis、Node.js 或微服务组件），内置比赛联调所需的萤石云摄像头凭证与天地图 Key，支持：

- 萤石实时直播预览（默认进入「光谷示例工地 -> 视频5 · 球机云台测试」）
- 球机云台控制（上下左右方向控制与变倍）
- 设备本地录像回放（「视频4 · 回放测试」，支持 FFmpeg 转码兼容播放）
- 武汉项目总览与天地图点位分布图

---

## 目录说明

| 路径 | 说明 |
| --- | --- |
| `启动监控.cmd` / `Start-MinimalMonitor.ps1` | 一键启动脚本（自动初始化独立 13307 端口四表库并启动前后端，打开浏览器） |
| `Stop-MinimalMonitor.ps1` | 一键停止本目录启动的 Java 与独立 MySQL 进程 |
| `minimal/monitor-minimal.jar` | 预构建的单体 Spring Boot 可运行包（Java 17+） |
| `minimal/src/` & `minimal/pom.xml` | 后端完整源码与 Maven 配置（可用 IDEA 直接打开二次开发与打包） |
| `minimal/frontend/` | 免登录武汉版监控单页构建产物，由同一个 Spring Boot 服务静态托管 |
| `minimal/database/schema.sql` | 4 张核心表结构（`sys_company`、`sys_department`、`pre_project`、`smart_site_camera`） |
| `minimal/database/seed.sql` | 4 张表初始项目数据及内置萤石云联调点位 Key 配置 |
| `minimal/database/init-4tables.sql` | 建库 + 建表 + 初始数据三合一 SQL，方便在 Navicat 一键导入自有 MySQL |
| `private/tianditu.key` | 天地图浏览器端 Key（也可在页面右上角「天地图设置」中动态切换） |

---

## 环境要求

1. **Windows 10/11**，Chrome 或 Edge 浏览器（电脑需能联网访问萤石开放平台 `open.ys7.com`）。
2. **JDK 17 或 21**（脚本会自动从 `JAVA_HOME`、`PATH` 或常见安装目录查找；若未找到请设置 `JAVA_HOME`）。
3. **MySQL Server 8.0 / 8.4**（一键脚本模式会自动查找 `mysqld.exe`；若使用自己已启动的 MySQL 也可直接导入 SQL，见下方方式二）。
4. **FFmpeg（可选但推荐）**：「视频4 · 回放测试」及部分浏览器解码兼容流使用 `ffmpeg.exe` 实时转码。将 `ffmpeg.exe` 加入系统 `PATH` 或设置环境变量 `WATCHDOG_FFMPEG` 指向其完整路径即可。

---

## 快速启动（两种方式任选其一）

### 方式一：双击一键启动（零配置，自动拉起独立四表库）

1. 克隆仓库后，直接双击根目录的 **`启动监控.cmd`**（或在 PowerShell 运行 `powershell -ExecutionPolicy Bypass -File .\Start-MinimalMonitor.ps1`）。
2. 脚本会在 `data/mysql-minimal` 下初始化独立的 MySQL 实例（端口 `127.0.0.1:13307`，库名 `watchdog_monitor`，不影响本机原有的 3306 MySQL），自动导入 `schema.sql` 与 `seed.sql` 四张表，并启动后端打开 <http://127.0.0.1:18080/hbgpc/video/>。
   - 若 MySQL 安装在非标准目录，可先设置环境变量 `WATCHDOG_MYSQL_BIN` 指向包含 `mysqld.exe` 和 `mysql.exe` 的 `bin` 目录。
3. 停止服务：在根目录运行：
   ```powershell
   powershell -NoProfile -ExecutionPolicy Bypass -File .\Stop-MinimalMonitor.ps1
   ```

### 方式二：使用自己现有的 MySQL（如本机 3306 + Navicat）

如果你电脑上已经有正在运行的 MySQL（例如 `127.0.0.1:3306`），不需要再起独立 MySQL：

1. 打开 Navicat 连接你的本机 MySQL，直接运行 **`minimal/database/init-4tables.sql`**（会自动创建 `watchdog_monitor` 库并导入 4 张表及摄像头 Key）。
2. 在仓库根目录打开终端，进入 `minimal` 目录启动服务（将账号密码替换为你本机 MySQL 的账号密码）：
   ```powershell
   cd minimal
   java -jar monitor-minimal.jar `
     --monitor.database-url="jdbc:mysql://127.0.0.1:3306/watchdog_monitor?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=Asia/Shanghai&connectTimeout=4000" `
     --monitor.database-user=root `
     --monitor.database-password=你的MySQL密码
   ```
   或者通过一键脚本指定外部库启动：
   ```powershell
   $env:MONITOR_DB_URL="jdbc:mysql://127.0.0.1:3306/watchdog_monitor?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=Asia/Shanghai&connectTimeout=4000"
   $env:MONITOR_DB_USER="root"
   $env:MONITOR_DB_PASSWORD="你的MySQL密码"
   powershell -NoProfile -ExecutionPolicy Bypass -File .\Start-MinimalMonitor.ps1
   ```
3. 浏览器访问：<http://127.0.0.1:18080/hbgpc/video/>。

---

## 二次开发与重新打包

1. 使用 IntelliJ IDEA 打开 `minimal/pom.xml`，选择 **JDK 17 或 21**。
2. 在 IDEA 中直接运行 `local.watchdog.MonitorApplication` 时，请将运行配置的 **Working directory** 设为 `minimal` 目录，并配置环境变量 `MONITOR_DB_USER`、`MONITOR_DB_PASSWORD`（及可选的 `MONITOR_DATABASE_URL`）。
3. 修改后端代码后执行 Maven `package`，将生成的 `minimal/target/monitor-minimal.jar` 覆盖到 `minimal/monitor-minimal.jar` 即可更新一键启动包。
4. 在 Navicat 中修改 `smart_site_camera` 或 `pre_project` 表数据后无需重启后端，刷新网页即可生效。
