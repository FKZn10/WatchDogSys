# Navicat 四表建库

1. 在 Navicat 连接本机 MySQL 8.4，新建一个空库 `watchdog_handoff`。
2. 在该库依次执行 [schema.sql](schema.sql) 和 [seed.sql](seed.sql)。项目表的列较多，建表脚本会临时调整当前连接的 InnoDB 严格模式，并在建表后恢复。
3. 展开「表」，核对以下四张表。

| 表 | 用途 | 数据行数 |
| --- | --- | ---: |
| `pre_project` | 项目 | 7 |
| `smart_site_camera` | 摄像头点位 | 6 |
| `sys_company` | 公司 | 11 |
| `sys_department` | 部门 | 8 |

项目和摄像头通过 `P_Id` 关联。需要查看萤石配置示例时，参考 [camera.example.sql](camera.example.sql)，它更新已有摄像头记录。

旧 Java 服务需连接已初始化用户、角色和项目依赖的 `vue_antd_admin` 运行库。这里的四张表供建库、查看数据和讲解关联使用。
