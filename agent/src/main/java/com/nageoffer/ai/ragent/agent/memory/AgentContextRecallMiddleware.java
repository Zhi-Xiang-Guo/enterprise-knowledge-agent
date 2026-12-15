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

import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.agent.config.ConditionalOnAgentEngine;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.state.AgentState;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static com.nageoffer.ai.ragent.agent.memory.AgentContextQuoteSelector.HEADER;
import static com.nageoffer.ai.ragent.agent.memory.AgentContextQuoteSelector.UNAVAILABLE;

/**
 * 压缩后的原话只进入本次推理副本。回查依据来自状态里的来源 ID，禁止从模型生成的正文解析。
 */
@Slf4j
@Component
@ConditionalOnAgentEngine
@RequiredArgsConstructor
public class AgentContextRecallMiddleware implements MiddlewareBase {

    private final AgentMemoryRepository repository;
    private final AgentMemoryProperties properties;

    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext context, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        return Flux.defer(() -> recall(context, input).flatMapMany(next));
    }

    private Mono<ReasoningInput> recall(RuntimeContext context, ReasoningInput input) {
        AgentState state = context == null ? null : context.getAgentState();
        if (properties.getRecallMaxChars() <= 0 || state == null
                || StrUtil.isBlank(context.getUserId()) || StrUtil.isBlank(context.getSessionId())
                || !context.getUserId().equals(state.getUserId()) || !context.getSessionId().equals(state.getSessionId())) {
            return Mono.just(input);
        }
        List<Msg> messages = state.getContext();
        int offset = input.messages().size() - messages.size();
        if (messages.isEmpty() || offset < 0 || messages.get(0) != input.messages().get(offset)
                || !AgentContextCompactor.isSummary(messages.get(0))) {
            return Mono.just(input);
        }
        List<String> ids = AgentContextSources.readCandidates(messages.get(0), properties.getRecallCandidateLimit());
        int limit = Math.min(properties.getRecallMaxChars(),
                properties.getContextWindowChars() - AgentContextChars.total(messages));
        if (ids.isEmpty()) {
            // 升级前的旧摘要没有来源。标明不可核实，绝不根据摘要正文猜测 ID。
            return Mono.just(project(input, offset, UNAVAILABLE, limit >= UNAVAILABLE.length()));
        }
        if (limit < HEADER.length()) {
            return Mono.just(project(input, offset, UNAVAILABLE, false));
        }
        String question = AgentContextSources.latestQuestion(messages);
        // 每步重新校验来源。上一轮工具（包括 flush_memory）可能刚使某条依据失效。
        return Mono.fromCallable(() -> repository.loadCompactedUserTexts(context.getUserId(),
                        context.getSessionId(), ids, properties.getRecallMaxChars()))
                .subscribeOn(Schedulers.boundedElastic())
                .timeout(Duration.ofMillis(properties.getRecallTimeoutMs()))
                .onErrorResume(error -> {
                    log.warn("已压缩原话回查失败, 原因: {}", error.getClass().getSimpleName());
                    return Mono.just(Map.of());
                })
                .map(texts -> {
                    AgentContextQuoteSelector.Selection selected =
                            AgentContextQuoteSelector.select(ids, texts, question, limit);
                    log.debug("压缩来源, 候选: {}, 可见: {}, 选中: {}", ids.size(), texts.size(), selected.ids().size());
                    return project(input, offset, selected.text(), selected.keepSummary());
                });
    }

    private ReasoningInput project(ReasoningInput input, int offset, String extra, boolean keepSummary) {
        List<Msg> projected = new ArrayList<>(input.messages());
        Msg summary = projected.get(offset);
        String text = keepSummary ? summary.getTextContent() + extra : extra;
        projected.set(offset, summary.withContent(List.of(TextBlock.builder()
                .text(text).build())));
        log.debug("压缩会话原话回查, 回填字符: {}, 有原话: {}, 保留摘要: {}",
                extra.length(), !UNAVAILABLE.equals(extra), keepSummary);
        return new ReasoningInput(projected, input.tools(), input.options());
    }
}
