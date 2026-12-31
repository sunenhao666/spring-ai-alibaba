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

import com.alibaba.cloud.ai.dataagent.dto.datasource.SqlRetryDto;
import com.alibaba.cloud.ai.dataagent.util.ChatResponseUtil;
import com.alibaba.cloud.ai.dataagent.util.FluxUtil;
import com.alibaba.cloud.ai.dataagent.util.StateUtil;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_GENERATE_OUTPUT;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_REGENERATE_REASON;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_SAFETY_CHECK_NODE_OUTPUT;

/**
 * SQL 安全校验节点：在 SQL 执行前拦截危险语句。
 *
 * <p>
 * 本节点在语义一致性校验通过后、SQL 执行前插入，对生成的 SQL 做静态安全审计。
 * 检测到危险语句时，将原因写入 {@code SQL_REGENERATE_REASON}，由下游
 * {@code SqlSafetyCheckDispatcher} 路由回 SQL 生成节点重新生成。
 * </p>
 *
 * <p>
 * 当前拦截规则：
 * <ul>
 * <li>DROP / TRUNCATE / ALTER / GRANT / REVOKE 等 DDL 与权限语句</li>
 * <li>无 WHERE 条件的 DELETE / UPDATE（防全表误删误改）</li>
 * <li>多语句批量执行（; 分隔的可执行语句超过一条）</li>
 * </ul>
 * </p>
 */
@Slf4j
@Component
public class SqlSafetyCheckNode implements NodeAction {

	private static final Pattern DANGEROUS_DDL = Pattern.compile("\\b(drop|truncate|alter|grant|revoke)\\b",
			Pattern.CASE_INSENSITIVE);

	private static final Pattern DELETE_STMT = Pattern.compile("\\bdelete\\b", Pattern.CASE_INSENSITIVE);

	private static final Pattern UPDATE_STMT = Pattern.compile("\\bupdate\\b", Pattern.CASE_INSENSITIVE);

	private static final Pattern WHERE_CLAUSE = Pattern.compile("\\bwhere\\b", Pattern.CASE_INSENSITIVE);

	@Override
	public Map<String, Object> apply(OverAllState state) throws Exception {
		String sql = StateUtil.getStringValue(state, SQL_GENERATE_OUTPUT, "");

		Map<String, Object> result = new HashMap<>();
		String violation = detectViolation(sql);
		boolean safe = violation == null;

		if (safe) {
			result.put(SQL_SAFETY_CHECK_NODE_OUTPUT, true);
			result.put(SQL_REGENERATE_REASON, SqlRetryDto.empty());
			log.info("SQL 安全校验通过");
		}
		else {
			result.put(SQL_SAFETY_CHECK_NODE_OUTPUT, false);
			result.put(SQL_REGENERATE_REASON,
					SqlRetryDto.semantic("SQL 安全校验未通过：" + violation + "。请生成只读、带约束条件的安全 SQL。"));
			log.warn("SQL 安全校验拦截：{} | SQL: {}", violation, sql);
		}

		Flux<ChatResponse> preFlux = Flux
			.just(ChatResponseUtil.createResponse(safe ? "SQL 安全校验通过" : "SQL 安全校验未通过：" + violation));
		Flux<GraphResponse<StreamingOutput>> generator = FluxUtil.createStreamingGeneratorWithMessages(this.getClass(),
				state, v -> result, preFlux);
		return Map.of(SQL_SAFETY_CHECK_NODE_OUTPUT, generator);
	}

	/**
	 * 检测 SQL 是否违反安全规则，返回违规原因；无违规则返回 null。
	 * <p>
	 * 包级可见以便单元测试直接覆盖校验逻辑。
	 * </p>
	 */
	String detectViolation(String sql) {
		if (sql == null || sql.isBlank()) {
			return "SQL 内容为空";
		}

		// 1. 危险 DDL / 权限语句
		if (DANGEROUS_DDL.matcher(sql).find()) {
			return "包含 DDL 或权限变更语句（DROP/TRUNCATE/ALTER/GRANT/REVOKE），禁止执行";
		}

		// 2. 多语句批量执行
		long stmtCount = countExecutableStatements(sql);
		if (stmtCount > 1) {
			return "包含 " + stmtCount + " 条可执行语句，仅允许单条 SQL";
		}

		// 3. 无 WHERE 的 DELETE / UPDATE
		if (DELETE_STMT.matcher(sql).find() && !WHERE_CLAUSE.matcher(sql).find()) {
			return "DELETE 语句缺少 WHERE 条件，存在全表删除风险";
		}
		if (UPDATE_STMT.matcher(sql).find() && !WHERE_CLAUSE.matcher(sql).find()) {
			return "UPDATE 语句缺少 WHERE 条件，存在全表更新风险";
		}

		return null;
	}

	private long countExecutableStatements(String sql) {
		String trimmed = sql.strip();
		if (trimmed.endsWith(";")) {
			trimmed = trimmed.substring(0, trimmed.length() - 1);
		}
		return java.util.Arrays.stream(trimmed.split(";"))
			.map(String::strip)
			.filter(s -> !s.isEmpty())
			.count();
	}

}
