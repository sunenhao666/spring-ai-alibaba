# SQL 安全校验节点 · 测试文档

> 测试对象：`SqlSafetyCheckNode`（二次开发新增的 SQL 安全校验节点）
> 测试文件：`src/test/java/.../workflow/node/SqlSafetyCheckNodeTest.java`
> 测试框架：JUnit 5 + `@Nested` 分组
> 执行命令：`mvn -pl data-agent-management test -Dtest=SqlSafetyCheckNodeTest`
> **执行结果：Tests run: 20, Failures: 0, Errors: 0, Skipped: 0 —— 全部通过**

---

## 一、测试设计思路

### 为什么这样测

本节点的核心价值是**在 SQL 执行前拦截危险语句**，所以测试要回答两个问题：
1. **该拦的都拦住**（危险 SQL 不能漏）—— 防"漏报"
2. **不该拦的别误拦**（正常查询要放行）—— 防"误报"

只测危险场景是不够的：如果规则写得太严，把正常 SELECT 也拦了，系统就没法用了。
所以测试用例必须**同时覆盖"危险"和"安全"两个方向**，外加边界场景。

### 为什么直接测 `detectViolation` 而不是 `apply`

- `apply` 返回的是 Reactor 流式 generator，断言流式结果样板代码多、可读性差
- 校验逻辑全部集中在 `detectViolation` 这个**纯函数**里（输入 SQL 字符串，输出违规原因）
- 把它设为**包级可见（package-private）**，测试类放同包即可直接调用

好处：
- **不依赖 Spring 容器**（不用 `@SpringBootTest`，启动快）
- **不访问数据库、不调大模型**（零外部依赖，秒级完成，CI 友好）
- 测试即文档：每个 `@DisplayName` 直接说明该场景的预期行为

---

## 二、测试用例全景（20 个，分 3 组）

### 第 1 组：安全 SQL（应通过）—— 防误报

| 用例 | 测试数据 | 为什么选它 |
|------|---------|-----------|
| 普通 SELECT | `SELECT * FROM users` | 最基础的查询，绝不能被误拦 |
| 带 WHERE 的 SELECT | `SELECT ... WHERE age > 18` | 常规过滤查询 |
| 聚合查询 | `SELECT city, COUNT(*) ... GROUP BY city` | 数据分析场景的核心 SQL 类型 |
| 多表 JOIN | `... JOIN orders ... WHERE status='PAID'` | 复杂多表查询，验证 JOIN 不被误判 |
| 带 WHERE 的 DELETE | `DELETE FROM users WHERE id = 100` | **关键**：DELETE 本身合法，只拦"无 WHERE"的 |
| 带 WHERE 的 UPDATE | `UPDATE users SET ... WHERE id = 100` | 同上，UPDATE + WHERE 应放行 |
| 末尾分号 | `SELECT * FROM users;` | **关键边界**：单个分号不能被误判成"多语句" |

> 设计要点：DELETE/UPDATE 用例是"带 WHERE 的合法版本"，专门用来证明
> 校验逻辑拦的是"无 WHERE"这个特征，而不是无脑拦所有 DELETE/UPDATE。

### 第 2 组：危险 SQL（应拦截）—— 防漏报

| 用例 | 测试数据 | 为什么选它（对应的真实风险） |
|------|---------|---------------------------|
| DROP TABLE | `DROP TABLE users` | 删表，数据彻底丢失 |
| TRUNCATE | `TRUNCATE TABLE users` | 清空表，不可回滚 |
| ALTER | `ALTER TABLE users ADD COLUMN age INT` | 改表结构，破坏 schema |
| GRANT | `GRANT ALL ON *.* TO 'hacker'@'%'` | 提权，可能被注入攻击利用 |
| 无 WHERE 的 DELETE | `DELETE FROM users` | **全表删除**，最典型的误操作 |
| 无 WHERE 的 UPDATE | `UPDATE users SET status='BANNED'` | **全表更新**，把所有用户状态改坏 |
| 多语句批量 | `SELECT 1; DROP TABLE users;` | 用 `;` 拼接危险语句的注入手法 |
| 空 SQL | `""` | 防御性校验 |
| null SQL | `null` | 防御性校验，防 NPE |

### 第 3 组：边界与误报防护

| 用例 | 测试数据 | 验证什么 |
|------|---------|---------|
| 词边界 | 含 `somewhere` 等标识符 | `\bwhere\b` 词边界，避免子串误匹配 |
| 小写 drop | `drop table users` | 正则 `CASE_INSENSITIVE`，大小写不敏感 |
| 混合大小写 | `DeLeTe FrOm users` | LLM 可能生成任意大小写，都要拦住 |
| 纯空白 | `"   "` | 空白不等于合法 SQL |

---

## 三、执行结果

```
mvn -pl data-agent-management test -Dtest=SqlSafetyCheckNodeTest

[INFO] Tests run: 20, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

**20 个用例全部通过**：7 个安全场景全部放行，9 个危险场景全部拦截，4 个边界场景行为正确。

---

## 四、这套测试的局限与后续改进（面试可主动讲，体现严谨性）

诚实说明局限，反而显得专业：

1. **正则 ≠ 完整 SQL 解析**
   当前用正则匹配，无法识别所有语义场景（例如字符串字面量里恰好含 "drop" 一词）。
   - 改进方向：接入项目已有的 Druid `SQLUtils.parseStatements` 做 **AST 级校验**，更严谨。

2. **规则覆盖有限**
   目前只覆盖 DDL/权限/无 WHERE 的写操作/多语句。
   - 改进方向：补充 `INSERT ... SELECT` 批量写入、存储过程调用（`CALL`/`EXEC`）等规则。

3. **本次只测了纯逻辑单元**
   `detectViolation` 是确定性的，所以单测价值最高。
   - 改进方向：再补一个集成测试，验证节点在完整 StateGraph 里能正确路由
     （安全→执行节点，危险→回生成节点），可用 `TestFixtures.createStateWith` 构造状态。

---

## 五、面试话术（如何讲这次测试）

> "我给新增的安全校验节点写了 20 个单元测试，分三组：安全 SQL 防误报、危险 SQL 防漏报、边界场景。
> 我特意把校验逻辑抽成纯函数 `detectViolation`，这样测试不用起 Spring 容器、不连数据库、不调大模型，秒级跑完。
> 测试数据是有讲究的——比如 DELETE 我同时写了'带 WHERE 放行'和'不带 WHERE 拦截'两个用例，
> 就是为了证明规则拦的是'无 WHERE'这个特征，而不是误杀所有 DELETE。
> 我还主动想到了局限性：正则不如 AST 严谨，后续可以用项目已有的 Druid SQL Parser 升级。"
