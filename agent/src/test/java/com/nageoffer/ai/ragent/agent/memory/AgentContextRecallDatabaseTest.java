/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.nageoffer.ai.ragent.agent.memory;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import com.nageoffer.ai.ragent.agent.dao.mapper.AgentMemoryCursorMapper;
import com.nageoffer.ai.ragent.agent.dao.mapper.AgentMemoryMapper;
import com.nageoffer.ai.ragent.agent.dao.mapper.AgentMessageMapper;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** 走实际 MyBatis-Plus 注入的 SQL 和逻辑删除条件，不需要连接业务库。 */
class AgentContextRecallDatabaseTest {

    @Test
    void onlyReadsTheRequestedVisibleUserQuotesOfTheCurrentConversation() throws Exception {
        DriverManagerDataSource db = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(db);
        try {
            jdbc.execute("""
                    CREATE TABLE t_agent_message (
                        id varchar(20) PRIMARY KEY, user_id varchar(20), conversation_id varchar(20),
                        role varchar(16), message_status varchar(32), content text, deleted smallint
                    )
                    """);
            jdbc.execute("CREATE TABLE t_agent_memory (user_id varchar(20), source_message_id varchar(20), invalid_at timestamp)");
            jdbc.update("INSERT INTO t_agent_memory VALUES ('other','1',CURRENT_TIMESTAMP), ('u','1',NULL), ('u','9',CURRENT_TIMESTAMP)");
            jdbc.update("""
                    INSERT INTO t_agent_message VALUES
                    ('1','u','s','user','NORMAL','只查 V3',0),
                    ('2','other','s','user','NORMAL','其他用户',0),
                    ('3','u','other','user','NORMAL','其他会话',0),
                    ('4','u','s','assistant','NORMAL','助手猜测',0),
                    ('5','u','s','user','NORMAL','已删除',1),
                    ('6','u','s','user','INTERRUPTED','异常状态',0),
                    ('7','u','s','user','NORMAL','不在列表',0),
                    ('8','u','s','user','NORMAL','超过五字上限',0),
                    ('9','u','s','user','NORMAL','失效来源',0)
                    """);
            MybatisConfiguration config = new MybatisConfiguration();
            config.addMapper(AgentMessageMapper.class);
            MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(db);
            factory.setConfiguration(config);
            AgentMessageMapper mapper = new SqlSessionTemplate(factory.getObject()).getMapper(AgentMessageMapper.class);
            AgentMemoryRepository repo = new AgentMemoryRepository(mock(AgentMemoryMapper.class),
                    mock(AgentMemoryCursorMapper.class), mapper, new AgentMemoryProperties());
            List<String> ids = List.of("1", "2", "3", "4", "5", "6", "8", "9");
            assertThat(repo.loadCompactedUserTexts("u", "s", ids, 5)).isEqualTo(Map.of("1", "只查 V3"));
            jdbc.update("UPDATE t_agent_memory SET invalid_at = CURRENT_TIMESTAMP WHERE user_id = 'u' AND source_message_id = '1'");
            assertThat(repo.loadCompactedUserTexts("u", "s", ids, 5)).isEmpty();
            jdbc.update("DELETE FROM t_agent_memory");
            jdbc.update("UPDATE t_agent_message SET deleted = 1 WHERE id IN ('1','9')");
            assertThat(repo.loadCompactedUserTexts("u", "s", ids, 5)).isEmpty();
            assertThat(repo.loadCompactedUserTexts("u", "s", List.of(), 5)).isEmpty();
            List<String> max = IntStream.range(100, 148).mapToObj(String::valueOf).toList();
            for (String id : max) {
                jdbc.update("INSERT INTO t_agent_message VALUES (?, 'u','s','user','NORMAL',?,0)", id, "行" + id);
            }
            assertThat(repo.loadCompactedUserTexts("u", "s", max, 5)).hasSize(48)
                    .containsEntry("100", "行100").containsEntry("147", "行147");
            List<String> tooMany = IntStream.range(100, 149).mapToObj(String::valueOf).toList();
            assertThat(repo.loadCompactedUserTexts("u", "s", tooMany, 5)).isEmpty();
        } finally {
            jdbc.execute("SHUTDOWN");
        }
    }
}
