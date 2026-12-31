# 二次开发记录：新增 ClickHouse 数据源

> 本次开发在 `origin/main` 基础上，为 DataAgent 新增了 **ClickHouse** 数据源支持。
> 已通过 `mvn -pl data-agent-management compile` 编译验证（Java 21 + Maven 3.9.15）。

---

## 一、为什么要做这个

DataAgent 原支持 MySQL / PostgreSQL / Oracle / Hive / SQLServer / 达梦 / H2，
缺少 **ClickHouse**（OLAP 列式数据库，数据分析场景非常常用）。

选择它做二次开发的价值：
1. **纯 Java 后端**，不依赖前端、不依赖模型 Key，能编译、能演示
2. 直接命中「策略模式 + 开闭原则」这一面试高频考点
3. 验证了项目"新增数据源零侵入"的架构设计是否真实成立

---

## 二、改了什么（6 个文件）

### 1. 枚举注册（2 处改动）

- `enums/DatabaseDialectEnum.java`：新增 `CLICKHOUSE("ClickHouse")`
- `enums/BizDataSourceTypeEnum.java`：新增
  `CLICKHOUSE(9, "clickhouse", DatabaseDialectEnum.CLICKHOUSE.getCode(), DbAccessTypeEnum.JDBC.getCode())`

### 2. 连接器三件套（3 个新文件，在 `connector/impls/clickhouse/`）

| 文件 | 继承 | 作用 |
|------|------|------|
| `ClickHouseDBAccessor.java` | `AbstractAccessor` | 数据访问入口，注入 DdlFactory + PoolFactory |
| `ClickHouseJdbcConnectionPool.java` | `AbstractDBConnectionPool` | 连接池，驱动类 `com.clickhouse.jdbc.ClickHouseDriver` |
| `ClickHouseJdbcDdl.java` | `AbstractJdbcDdl` | 元数据读取，用 `system.databases/tables/columns` 系统表 |

### 3. 数据源 Handler（1 个新文件）

- `service/datasource/handler/impl/ClickHouseDatasourceTypeHandler.java`：实现 `DatasourceTypeHandler`，
  拼 JDBC URL `jdbc:clickhouse://host:port/db`

### 4. 依赖（1 处改动）

- `pom.xml`：新增 `com.clickhouse:clickhouse-jdbc:0.6.5`（`classifier=all`，`scope=runtime`）

---

## 三、为什么不用改工厂代码（面试核心点）

这是本次开发最值得讲的架构洞察。项目有三个工厂，全部是**自动发现机制**：

```java
// DdlFactory / DBConnectionPoolFactory / AccessorFactory 的构造器模式
public DdlFactory(List<Ddl> ddls) {
    // Spring 把所有 @Service Ddl 实现注入进来，按 getDataSourceType() 自动建 EnumMap 索引
}
```

所以我**只加了类，没有改任何工厂、任何既有代码**。这正是「开闭原则」的教科书级体现：

> 对扩展开放（新增 ClickHouse 只需加类），对修改关闭（既有代码零改动）。

面试可以这样展开：
1. 讲清策略模式三要素——策略接口（`DatasourceTypeHandler` / `Ddl` / `Accessor`）、具体策略（各数据库实现）、上下文（Registry / Factory）
2. 讲清 Spring 依赖注入如何支撑自动发现（`List<T>` 注入所有实现）
3. 讲清 ClickHouse 与 MySQL 的元数据差异（`system.*` vs `information_schema`、无外键），体现你对数据库本身的了解

---

## 四、踩坑与设计取舍

1. **ClickHouse 无外键**：`showForeignKeys` 直接返回空列表，而不是生造数据
2. **ClickHouse 元数据表不同**：用 `system.databases/tables/columns`，且 `showColumns` 里用 `is_in_primary_key` 判断主键
3. **驱动 classifier**：clickhouse-jdbc 需用 `all` 分类器（含全部传递依赖的 fat jar），否则 HTTP 客户端等依赖缺失
4. **方言兼容**：`SqlUtil.buildSelectSql` 里 ClickHouse 走通用 `LIMIT n` 分支，语法天然兼容，无需改动

---

## 五、后续可扩展方向

- [ ] 写一个基于 Testcontainers 的 ClickHouse 集成测试（对齐项目现有测试风格）
- [ ] 前端数据源表单增加 ClickHouse 选项（Nuxt 侧）
- [ ] 若面试要"加分项"，可继续做：SQL 安全校验节点、BM25/加权融合检索策略
