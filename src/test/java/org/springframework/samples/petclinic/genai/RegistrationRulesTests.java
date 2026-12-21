/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.springframework.samples.petclinic.genai;

import java.util.List;

import org.junit.jupiter.api.Test;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.http.HttpStatus;
import org.springframework.samples.petclinic.genai.RegistrationRetriever.Hit;
import org.springframework.samples.petclinic.genai.RegistrationRetriever.Result;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RegistrationRulesTests {

	private static final Hit EXPIRY = new Hit("R02", "有效期", "草稿有效期为 10 分钟。");

	private static final Hit SESSION = new Hit("R03", "会话", "不能跨会话。");

	private final RegistrationRetriever retriever = mock(RegistrationRetriever.class);

	@Test
	void groundedAnswerHasOnlySelectedSourcesAndNoToolsOrMemory() {
		when(this.retriever.search(anyString())).thenReturn(new Result("hybrid", List.of(EXPIRY, SESSION)));
		var service = new RegistrationRules(this.retriever, prompt -> {
			assertThat(prompt.getInstructions()).hasSize(2);
			assertThat(prompt.getOptions()).isNull();
			assertThat(prompt.getUserMessage().getText()).contains("{question}");
			assertThat(prompt.getSystemMessage().getText()).contains(EXPIRY.text(), SESSION.text());
			return response("""
					{"sources":["R02"]}
					""");
		});
		var output = service.answer("有效期是多久？{question}");
		assertThat(output.status()).isEqualTo("answered");
		assertThat(output.mode()).isEqualTo("hybrid");
		assertThat(output.answer()).isEqualTo("草稿有效期为 10 分钟。");
		assertThat(output.sources()).containsExactly(EXPIRY);
	}

	@Test
	void noCandidatesSkipsGeneration() {
		when(this.retriever.search(anyString())).thenReturn(new Result("lexical", List.of()));
		ChatModel model = mock(ChatModel.class);
		var output = new RegistrationRules(this.retriever, model).answer("天气如何？");
		assertThat(output.status()).isEqualTo("abstained");
		assertThat(output.sources()).isEmpty();
		verifyNoInteractions(model);
	}

	@Test
	void missingOrInvalidCitationsNeverExposeUnverifiedAnswers() {
		when(this.retriever.search(anyString())).thenReturn(new Result("hybrid", List.of(EXPIRY)));
		for (String invalid : List.of("bad json", "{\"sources\":[\"R99\"]}", "{\"sources\":[\"R02\",\"R03\"]}",
				"{\"sources\":[\"R02\",\"R02\"]}", "{\"sources\":\"R02\"}", "{\"sources\":[\"R02\"]} more",
				"{\"answer\":\"bad [R03]\",\"sources\":[\"R02\"]}")) {
			var output = new RegistrationRules(this.retriever, prompt -> response(invalid)).answer("有效期");
			assertThat(output.answer()).doesNotContain("bad");
			assertThat(output.sources()).doesNotContain(SESSION);
			assertThat(output.status()).isIn("evidence", "abstained");
		}
	}

	@Test
	void correctIdCannotAuthorizeAnInventedDeadlineOrAPartialQuote() {
		when(this.retriever.search(anyString())).thenReturn(new Result("hybrid", List.of(EXPIRY)));
		for (String bad : List.of("草稿有效期为 30 分钟。", "0 分钟。", "已经保存到数据库。")) {
			var service = new RegistrationRules(this.retriever, prompt -> response("""
					{"answer":"%s","sources":["R02"]}
					""".formatted(bad)));
			var result = service.answer("多久过期？");
			assertThat(result.status()).isEqualTo("evidence");
			assertThat(result.answer()).doesNotContain(bad);
			assertThat(result.sources()).containsExactly(EXPIRY);
		}
	}

	@Test
	void selectionCanAbstainDespiteHavingCandidates() {
		when(this.retriever.search(anyString())).thenReturn(new Result("hybrid", List.of(EXPIRY)));
		var service = new RegistrationRules(this.retriever, prompt -> response("{\"sources\":[]}"));
		var output = service.answer("怎么删除草稿？");
		assertThat(output.status()).isEqualTo("abstained");
		assertThat(output.sources()).isEmpty();
	}

	@Test
	void unavailableModelLeavesHandbookAccessible() {
		when(this.retriever.search(anyString())).thenReturn(new Result("lexical", List.of(EXPIRY)));
		var output = new RegistrationRules(this.retriever, prompt -> {
			throw new IllegalStateException("offline");
		}).answer("有效期");
		assertThat(output.status()).isEqualTo("evidence");
		assertThat(output.sources()).containsExactly(EXPIRY);
	}

	@Test
	void toolCallbackReturnsCitedPolicyWithoutRegistrationTools() {
		when(this.retriever.search(anyString())).thenReturn(new Result("hybrid", List.of(EXPIRY)));
		var callbacks = ToolCallbacks
			.from(new RegistrationRules(this.retriever, prompt -> response("{\"sources\":[\"R02\"]}")));
		assertThat(callbacks).hasSize(1);
		assertThat(callbacks[0].getToolDefinition().name()).isEqualTo("lookupRegistrationRules");
		assertThat(callbacks[0].call("{\"question\":\"有效期\"}")).contains("R02", "10 分钟");
	}

	@Test
	void invalidQuestionsNeverReachRetrieval() {
		ChatModel model = mock(ChatModel.class);
		var service = new RegistrationRules(this.retriever, model);
		for (String question : List.of(" ", "a".repeat(301))) {
			assertThatExceptionOfType(ResponseStatusException.class).isThrownBy(() -> service.answer(question))
				.satisfies(error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
		}
		verifyNoInteractions(this.retriever, model);
	}

	private static ChatResponse response(String json) {
		return new ChatResponse(List.of(new Generation(new AssistantMessage(json))));
	}

}
