# ClickHouse 数据源集成测试文档

> 二次开发（新增 ClickHouse 数据源）的集成测试记录。
> 测试文件：`data-agent-management/src/test/java/com/alibaba/cloud/ai/dataagent/connector/impls/clickhouse/ClickHouseConnectorIntegrationTest.java`

---

## 一、为什么用 Testcontainers 做集成测试

单元测试用 mock，无法验证「真实 JDBC 驱动 + 真实数据库」这一层。ClickHouse 的元数据体系（`system.*` 系统表）与 MySQL 的 `information_schema` 差异很大，**只有连真实 ClickHouse 才能验证 SQL 是否正确**。

Testcontainers 的价值：用 Docker 起一个一次性、可复现的真实 ClickHouse 容器，测试完自动销毁（Ryuk 守护容器负责回收），**不污染本地环境、不依赖 CI 是否预装 ClickHouse**。

## 二、测试环境

| 项 | 值 |
|----|----|
| 镜像 | `clickhouse/clickhouse-server:24.3` |
| 启动方式 | `@Testcontainers` + `@Container` + `ClickHouseContainer` |
| 测试数据 | `testdb.orders` 表（3 列 3 行） |
| 断言库 | AssertJ |

## 三、8 个测试用例

| # | 用例 | 验证点 |
|---|------|--------|
| 1 | 驱动类名与类型匹配 | `getDriver()` 返回 `com.clickhouse.jdbc.ClickHouseDriver`；`supportedDataSourceType("clickhouse")=true`、`("mysql")=false` |
| 2 | 错误码映射 | `08S01`→连接失败、`28000`→密码错误、未知→OTHERS |
| 3 | showDatabases | 通过 `system.databases` 返回 `testdb` 和内置 `system` 库 |
| 4 | showTables | 通过 `system.tables` 按库返回 `orders` 表 |
| 5 | showTables 模糊匹配 | `LIKE '%orde%'` 命中 `orders` |
| 6 | showColumns | 通过 `system.columns` 返回 `id/name/amount`，且 `id` 主键标记正确 |
| 7 | scanTable | 扫描表返回 3 行数据 |
| 8 | showForeignKeys | 恒返回空（ClickHouse 无外键） |

## 四、测试结果

```
Tests run: 8, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

## 五、⭐ 测试抓出的两个真实 bug（本次最有价值的部分）

集成测试的价值不在于「跑通了」，而在于它**真的抓出了生产代码的 bug**。这些是单测（mock）永远发现不了的：

### Bug 1：LZ4 压缩库缺失 → `LZ4 is not supported`

- **现象**：首次运行报 `java.sql.SQLException: LZ4 is not supported`
- **根因**：ClickHouse 服务端默认用 LZ4 压缩传输，而 `clickhouse-jdbc` 的**标准版（非 `all`）不含 LZ4 库**
- **修复**：`pom.xml` 加 `org.lz4:lz4-java:1.8.0`
- **关联**：这印证了之前把 `classifier=all` 去掉的决定是对的——`all` 版内置了 lz4 但会引发 `ServiceLoader` 的 `NoClassDefFoundError`；标准版干净但需要手动补 lz4

### Bug 2：`showTables` 的 `String.format` 遇 LIKE `%` 崩溃 → `UnknownFormatConversion`

- **现象**：带 `tablePattern` 参数时（如 `%orde%`），报 `UnknownFormatConversion = ''''`
- **根因**：原代码 `String.format(sql, connection.getCatalog())`，而 SQL 里有 `LIKE '%...%'`，`%` 被 `String.format` 当成格式占位符解析失败
- **修复**：去掉 `String.format`，改为直接字符串拼接 catalog
- **面试点**：这是典型的「`%` 转义」陷阱——`String.format` 和 SQL 的 `LIKE` 通配符都用 `%`，混用必崩

## 六、结论与面试话术

> "我给 ClickHouse 数据源补了 Testcontainers 集成测试，用 Docker 起真实容器验证 `system.*` 系统表的元数据读取。测试抓出了两个单测发现不了的 bug：一是 ClickHouse 服务端默认 LZ4 压缩但标准 JDBC 驱动不含 LZ4 库，二是 `showTables` 里 `String.format` 遇到 SQL `LIKE` 的 `%` 会崩溃。这让我真正体会到：集成测试的价值不在「跑通」，而在「暴露 mock 看不到的真实问题」。"

---

## 附：改动文件清单

| 文件 | 改动 |
|------|------|
| `pom.xml` | +`org.testcontainers:clickhouse`（测试）+`org.lz4:lz4-java`（runtime） |
| `ClickHouseJdbcDdl.java` | 修复 `showTables` 的 `String.format` bug |
| `ClickHouseConnectorIntegrationTest.java` | 新增，8 个集成测试 |
