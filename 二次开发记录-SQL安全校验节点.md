# 二次开发记录：SQL 安全校验节点

> 本次开发在 DataAgent 的 StateGraph 工作流中插入了 **SQL 安全校验节点（SqlSafetyCheckNode）**。
> 已通过 `mvn -pl data-agent-management compile` 编译验证（含 Checkstyle 检查）。

---

## 一、为什么做这个

DataAgent 的核心是 NL2SQL：让大模型生成 SQL 并直接执行。但 LLM 生成的 SQL **不可控**——
可能生成 `DROP TABLE`、无 WHERE 的 `DELETE`/`UPDATE` 这类危险语句，直接执行会造成数据灾难。

原流程 `语义一致性校验 → SQL 执行` 之间**缺少安全闸门**。
本次开发补上了这一环，这也是企业级 Agent 落地时最关键的工程问题之一。

**面试价值**：这是最能体现"Agent 架构理解 + 工程安全意识"的改动，
比单纯加数据源更能讲出深度。

---

## 二、改了什么（4 个文件）

| 文件 | 类型 | 说明 |
|------|------|------|
| `workflow/node/SqlSafetyCheckNode.java` | 新增 | 安全校验节点，纯规则、无 LLM 依赖 |
| `workflow/dispatcher/SqlSafetyCheckDispatcher.java` | 新增 | 路由：通过→执行，危险→回 SQL 生成 |
| `constant/Constant.java` | 修改 | 新增 `SQL_SAFETY_CHECK_NODE`、`SQL_SAFETY_CHECK_NODE_OUTPUT` 常量 |
| `config/DataAgentConfiguration.java` | 修改 | 注册 key、注册节点、插入边 |

---

## 三、插入位置与流转逻辑

修改前的链路：
```
语义一致性校验（通过）→ SQL 执行
```

修改后：
```
语义一致性校验（通过）→ SQL 安全校验节点
                            ├─ 安全   → SQL 执行
                            └─ 危险   → 回 SQL 生成节点（带重生成原因）
```

关键点：**复用了项目已有的 SQL 重试闭环机制**。
`SqlGenerateNode` 通过 `SQL_REGENERATE_REASON`（`SqlRetryDto`）读取失败原因重新生成，
所以我的安全节点只需写入 `SqlRetryDto.semantic(reason)`，就能无缝接入既有的
"失败→重新生成→再校验"循环，**不需要改 SqlGenerateNode 任何代码**。

---

## 四、校验规则（纯静态分析）

1. **危险 DDL / 权限语句**：`DROP` / `TRUNCATE` / `ALTER` / `GRANT` / `REVOKE`
2. **多语句批量执行**：`;` 分隔的可执行语句 > 1 条
3. **无 WHERE 的 DELETE / UPDATE**：防全表误删误改

全部用正则实现，**不访问数据库、不调用大模型**，零额外开销，可静态保证。

---

## 五、面试讲解话术

> "DataAgent 是 NL2SQL Agent，大模型生成 SQL 直接执行，存在生成危险 SQL 的风险。
> 我在 StateGraph 工作流里，于语义一致性校验和 SQL 执行之间插入了一个 SQL 安全校验节点。
> 它用纯静态规则拦截 DROP/TRUNCATE、无 WHERE 的 DELETE/UPDATE、多语句批量执行。
> 关键是**我没有改 SqlGenerateNode 一行代码**——通过复用项目已有的 SQL_REGENERATE_REASON 重试闭环，
> 校验不通过时写入失败原因，由 Dispatcher 路由回生成节点重新生成，形成一个自愈循环。
> 这体现了我对 StateGraph 声明式编排、条件边路由、以及 Agent 可插拔性的理解。"

可延伸的面试点：
- StateGraph 如何声明式编排节点与条件边
- 为什么选静态规则而非再调一次 LLM 判断（成本、延迟、确定性）
- 如何扩展：接入 Druid 的 SQL Parser 做 AST 级校验（比正则更严谨）

---

## 六、后续可扩展方向

- [ ] 用 Druid `SQLUtils.parseStatements` 做 AST 级校验，识别更精细（如子查询里的危险操作）
- [ ] 把校验规则做成可配置（application.yml 开关 + 规则白名单）
- [ ] 写单元测试覆盖各危险场景
