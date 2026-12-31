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
package com.alibaba.cloud.ai.dataagent.workflow.dispatcher;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.EdgeAction;
import lombok.extern.slf4j.Slf4j;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_EXECUTE_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_GENERATE_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_SAFETY_CHECK_NODE_OUTPUT;

/**
 * SQL 安全校验路由：校验通过进入 SQL 执行，否则回退到 SQL 生成节点重新生成。
 */
@Slf4j
public class SqlSafetyCheckDispatcher implements EdgeAction {

	@Override
	public String apply(OverAllState state) {
		Boolean safe = (Boolean) state.value(SQL_SAFETY_CHECK_NODE_OUTPUT).orElse(false);
		if (Boolean.TRUE.equals(safe)) {
			log.info("SQL 安全校验通过，进入 SQL 执行节点");
			return SQL_EXECUTE_NODE;
		}
		log.warn("SQL 安全校验未通过，回退到 SQL 生成节点重新生成");
		return SQL_GENERATE_NODE;
	}

}
