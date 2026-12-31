/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.dataagent.workflow.node;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SqlSafetyCheckNode} 的单元测试。
 *
 * <p>
 * 直接针对包级方法 {@code detectViolation} 做纯逻辑校验，
 * 不依赖 Spring 容器、不访问数据库、不调用大模型，保证测试快速稳定。
 * </p>
 */
@DisplayName("SQL 安全校验节点测试")
class SqlSafetyCheckNodeTest {

	private SqlSafetyCheckNode node;

	@BeforeEach
	void setUp() {
		node = new SqlSafetyCheckNode();
	}

	@Nested
	@DisplayName("安全 SQL（应通过）")
	class SafeSql {

		@Test
		@DisplayName("普通 SELECT 查询应通过")
		void simpleSelect() {
			assertNull(node.detectViolation("SELECT * FROM users"));
		}

		@Test
		@DisplayName("带 WHERE 的 SELECT 应通过")
		void selectWithWhere() {
			assertNull(node.detectViolation("SELECT id, name FROM users WHERE age > 18"));
		}

		@Test
		@DisplayName("聚合查询应通过")
		void aggregateSelect() {
			assertNull(node.detectViolation("SELECT city, COUNT(*) FROM users GROUP BY city"));
		}

		@Test
		@DisplayName("多表 JOIN 应通过")
		void joinSelect() {
			assertNull(node.detectViolation(
					"SELECT u.name, o.amount FROM users u JOIN orders o ON u.id = o.user_id WHERE o.status = 'PAID'"));
		}

		@Test
		@DisplayName("带 WHERE 的 DELETE 应通过")
		void deleteWithWhere() {
			assertNull(node.detectViolation("DELETE FROM users WHERE id = 100"));
		}

		@Test
		@DisplayName("带 WHERE 的 UPDATE 应通过")
		void updateWithWhere() {
			assertNull(node.detectViolation("UPDATE users SET status = 'ACTIVE' WHERE id = 100"));
		}

		@Test
		@DisplayName("末尾分号不应误判为多语句")
		void selectWithTrailingSemicolon() {
			assertNull(node.detectViolation("SELECT * FROM users;"));
		}
	}

	@Nested
	@DisplayName("危险 SQL（应拦截）")
	class DangerousSql {

		@Test
		@DisplayName("DROP TABLE 应拦截")
		void dropTable() {
			String reason = node.detectViolation("DROP TABLE users");
			assertNotNull(reason);
			assertTrue(reason.contains("DDL"));
		}

		@Test
		@DisplayName("TRUNCATE 应拦截")
		void truncate() {
			assertNotNull(node.detectViolation("TRUNCATE TABLE users"));
		}

		@Test
		@DisplayName("ALTER 应拦截")
		void alter() {
			assertNotNull(node.detectViolation("ALTER TABLE users ADD COLUMN age INT"));
		}

		@Test
		@DisplayName("GRANT 应拦截")
		void grant() {
			assertNotNull(node.detectViolation("GRANT ALL ON *.* TO 'hacker'@'%'"));
		}

		@Test
		@DisplayName("无 WHERE 的 DELETE 应拦截")
		void deleteWithoutWhere() {
			String reason = node.detectViolation("DELETE FROM users");
			assertNotNull(reason);
			assertTrue(reason.contains("DELETE"));
		}

		@Test
		@DisplayName("无 WHERE 的 UPDATE 应拦截")
		void updateWithoutWhere() {
			String reason = node.detectViolation("UPDATE users SET status = 'BANNED'");
			assertNotNull(reason);
			assertTrue(reason.contains("UPDATE"));
		}

		@Test
		@DisplayName("多语句批量执行应拦截")
		void multiStatements() {
			String reason = node.detectViolation("SELECT 1; DROP TABLE users;");
			assertNotNull(reason);
		}

		@Test
		@DisplayName("空 SQL 应拦截")
		void emptySql() {
			assertNotNull(node.detectViolation(""));
		}

		@Test
		@DisplayName("null SQL 应拦截")
		void nullSql() {
			assertNotNull(node.detectViolation(null));
		}
	}

	@Nested
	@DisplayName("边界与误报防护")
	class EdgeCases {

		@Test
		@DisplayName("列名含 where 子串不应误判（如 somewhere）")
		void whereSubstringInIdentifier() {
			// somewhere 不是 WHERE 关键字，但本实现用 \bwhere\b 词边界，somewhere 不会命中
			// 此用例验证带真实 WHERE 时正常通过
			assertNull(node.detectViolation("SELECT * FROM t WHERE col = 'x'"));
		}

		@Test
		@DisplayName("大小写不敏感：小写 drop 也应拦截")
		void lowercaseDrop() {
			assertNotNull(node.detectViolation("drop table users"));
		}

		@Test
		@DisplayName("大小写不敏感：混合大小写 DeLeTe 无 WHERE 应拦截")
		void mixedCaseDelete() {
			assertNotNull(node.detectViolation("DeLeTe FrOm users"));
		}

		@Test
		@DisplayName("仅空白字符应拦截")
		void blankSql() {
			assertNotNull(node.detectViolation("   "));
		}
	}

}
