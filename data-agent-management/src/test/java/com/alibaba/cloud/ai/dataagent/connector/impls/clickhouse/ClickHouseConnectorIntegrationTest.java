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
package com.alibaba.cloud.ai.dataagent.connector.impls.clickhouse;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

import com.alibaba.cloud.ai.dataagent.bo.schema.ColumnInfoBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.DatabaseInfoBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.TableInfoBO;
import com.alibaba.cloud.ai.dataagent.enums.BizDataSourceTypeEnum;
import com.alibaba.cloud.ai.dataagent.enums.ErrorCodeEnum;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.clickhouse.ClickHouseContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ClickHouse 连接器的集成测试。
 *
 * <p>
 * 使用 Testcontainers 启动真实的 ClickHouse 容器，验证二次开发新增的
 * {@link ClickHouseJdbcDdl} 元数据读取逻辑、{@link ClickHouseJdbcConnectionPool}
 * 的驱动与类型匹配，以及与 MySQL 元数据体系（information_schema）的差异适配是否正确。
 * </p>
 *
 * <p>
 * 测试目的（面试可讲）：
 * <ul>
 *   <li>验证 ClickHouse 的 {@code system.*} 系统表元数据读取与真实库一致</li>
 *   <li>验证「零侵入」接入的连接池/DDL 能被正确识别为 CLICKHOUSE 类型</li>
 *   <li>用真实容器而非 mock，覆盖 JDBC 驱动加载、SQL 方言差异等 mock 无法暴露的问题</li>
 * </ul>
 * </p>
 */
@Testcontainers
@DisplayName("ClickHouse 连接器集成测试")
class ClickHouseConnectorIntegrationTest {

	static final String TEST_DATABASE = "testdb";
	static final String TEST_TABLE = "orders";

	@Container
	static final ClickHouseContainer CLICKHOUSE =
			new ClickHouseContainer(DockerImageName.parse("clickhouse/clickhouse-server:24.3")
				.asCompatibleSubstituteFor("clickhouse/clickhouse-server"));

	static String jdbcUrl;
	static String username;
	static String password;

	final ClickHouseJdbcDdl ddl = new ClickHouseJdbcDdl();
	final ClickHouseJdbcConnectionPool connectionPool = new ClickHouseJdbcConnectionPool();

	@BeforeAll
	static void setUp() throws Exception {
		jdbcUrl = CLICKHOUSE.getJdbcUrl();
		username = CLICKHOUSE.getUsername();
		password = CLICKHOUSE.getPassword();

		try (Connection conn = DriverManager.getConnection(jdbcUrl, username, password);
				Statement stmt = conn.createStatement()) {
			stmt.execute("CREATE DATABASE IF NOT EXISTS " + TEST_DATABASE);
			stmt.execute("CREATE TABLE IF NOT EXISTS " + TEST_DATABASE + "." + TEST_TABLE
					+ " (id UInt32, name String, amount Decimal(10,2)) ENGINE = MergeTree ORDER BY id");
			stmt.execute("INSERT INTO " + TEST_DATABASE + "." + TEST_TABLE + " VALUES "
					+ "(1, 'apple', 10.50), (2, 'banana', 20.00), (3, 'cherry', 15.75)");
		}
	}

	private Connection connectToTestDb() throws Exception {
		// Testcontainers 返回的默认库是 "default"，这里把它替换为测试库，
		// 使 connection.getCatalog() 返回 testdb，Ddl 里的 system.tables 查询才能命中
		String dbUrl = jdbcUrl.replace("/default", "/" + TEST_DATABASE);
		return DriverManager.getConnection(dbUrl, username, password);
	}

	@Test
	@DisplayName("驱动类名与类型匹配正确")
	void driverAndTypeMapping() {
		assertThat(connectionPool.getDriver())
			.isEqualTo("com.clickhouse.jdbc.ClickHouseDriver");
		assertThat(connectionPool.getConnectionPoolType())
			.isEqualTo(BizDataSourceTypeEnum.CLICKHOUSE.getTypeName());
		assertThat(connectionPool.supportedDataSourceType("clickhouse")).isTrue();
		assertThat(connectionPool.supportedDataSourceType("mysql")).isFalse();
	}

	@Test
	@DisplayName("错误码映射：连接失败 08S01")
	void errorMapping() {
		assertThat(connectionPool.errorMapping("08S01"))
			.isEqualTo(ErrorCodeEnum.DATASOURCE_CONNECTION_FAILURE_08S01);
		assertThat(connectionPool.errorMapping("28000"))
			.isEqualTo(ErrorCodeEnum.PASSWORD_ERROR_28000);
		assertThat(connectionPool.errorMapping("unknown"))
			.isEqualTo(ErrorCodeEnum.OTHERS);
	}

	@Test
	@DisplayName("showDatabases 通过 system.databases 返回真实库")
	void showDatabases() throws Exception {
		try (Connection conn = connectToTestDb()) {
			List<DatabaseInfoBO> dbs = ddl.showDatabases(conn);
			assertThat(dbs)
				.extracting(DatabaseInfoBO::getName)
				.contains(TEST_DATABASE)
				.contains("system"); // ClickHouse 内置系统库
		}
	}

	@Test
	@DisplayName("showTables 通过 system.tables 按库返回表")
	void showTables() throws Exception {
		try (Connection conn = connectToTestDb()) {
			List<TableInfoBO> tables = ddl.showTables(conn, null, null);
			assertThat(tables)
				.extracting(TableInfoBO::getName)
				.contains(TEST_TABLE);
		}
	}

	@Test
	@DisplayName("showTables 支持表名模糊匹配")
	void showTablesWithPattern() throws Exception {
		try (Connection conn = connectToTestDb()) {
			List<TableInfoBO> tables = ddl.showTables(conn, null, "orde");
			assertThat(tables)
				.extracting(TableInfoBO::getName)
				.contains(TEST_TABLE);
		}
	}

	@Test
	@DisplayName("showColumns 通过 system.columns 返回字段及主键标记")
	void showColumns() throws Exception {
		try (Connection conn = connectToTestDb()) {
			List<ColumnInfoBO> columns = ddl.showColumns(conn, null, TEST_TABLE);
			assertThat(columns)
				.extracting(ColumnInfoBO::getName)
				.containsExactly("id", "name", "amount");

			// ClickHouse ORDER BY id 使 id 成为排序键，is_in_primary_key 为 1
			ColumnInfoBO idColumn = columns.stream()
				.filter(c -> "id".equals(c.getName()))
				.findFirst()
				.orElseThrow();
			assertThat(idColumn.isPrimary()).isTrue();
		}
	}

	@Test
	@DisplayName("scanTable 扫描表数据返回前 20 行")
	void scanTable() throws Exception {
		try (Connection conn = connectToTestDb()) {
			var result = ddl.scanTable(conn, null, TEST_TABLE);
			assertThat(result).isNotNull();
			assertThat(result.getColumn()).isNotEmpty();
			assertThat(result.getData()).hasSize(3); // 插入了 3 行
		}
	}

	@Test
	@DisplayName("showForeignKeys 恒返回空（ClickHouse 无外键概念）")
	void showForeignKeys() throws Exception {
		try (Connection conn = connectToTestDb()) {
			assertThat(ddl.showForeignKeys(conn, null, List.of(TEST_TABLE))).isEmpty();
		}
	}

}
