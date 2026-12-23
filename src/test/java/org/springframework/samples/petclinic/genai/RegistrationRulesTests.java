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

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.samples.petclinic.genai.RegistrationRetriever.Hit;
import org.springframework.samples.petclinic.genai.RegistrationRetriever.Result;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RegistrationRulesTests {

	private static final Hit EXPIRY = new Hit("R02", "有效期", "草稿有效期为 10 分钟。");

	private static final Hit SESSION = new Hit("R03", "会话", "不能跨会话。");

	private final RegistrationRetriever retriever = mock(RegistrationRetriever.class);

	private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();

	private RegistrationRules service(ChatModel model) {
		return new RegistrationRules(this.retriever, model, this.metrics, true);
	}

	@Test
	void ollamaRequestContainsAScalarThinkFlagAndNativeJsonSchema() {
		var client = RestClient.builder();
		new AIBeanConfiguration().ollamaRequestFormat().customize(client);
		var server = MockRestServiceServer.bindTo(client).build();
		server.expect(requestTo("https://ollama.example/api/chat"))
			.andExpect(jsonPath("$.think").value(false))
			.andExpect(jsonPath("$.format.properties.sources.items.enum[0]").value("R02"))
			.andExpect(jsonPath("$.format.properties.sources.maxItems").value(1))
			.andExpect(jsonPath("$.tools").isEmpty())
			.andRespond(withSuccess(
					"""
							{"model":"qwen3:1.7b","message":{"role":"assistant","content":"{\\"sources\\":[\\"R02\\"]}"},"done":true}
							""",
					MediaType.APPLICATION_JSON));
		var api = OllamaApi.builder().baseUrl("https://ollama.example").restClientBuilder(client).build();
		var model = OllamaChatModel.builder()
			.ollamaApi(api)
			.defaultOptions(OllamaChatOptions.builder().model("qwen3:1.7b").build())
			.build();
		when(this.retriever.search(anyString())).thenReturn(new Result("hybrid", List.of(EXPIRY)));
		assertThat(service(model).answer("多久过期？").status()).isEqualTo("answered");
		server.verify();
	}

	@Test
	void ollamaUsesOnlyCurrentCandidateIdsAndNeverMutatesTheSharedModel() {
		var model = mock(ChatModel.class);
		var defaults = OllamaChatOptions.builder().model("qwen3:1.7b").build();
		when(model.getDefaultOptions()).thenReturn(defaults);
		when(this.retriever.search(anyString())).thenReturn(new Result("hybrid", List.of(SESSION, EXPIRY)))
			.thenReturn(new Result("hybrid", List.of(SESSION)));
		when(model.call(any(Prompt.class))).thenReturn(response("{\"sources\":[\"R02\"]}"));
		var service = service(model);
		assertThat(service.answer("草稿期限").status()).isEqualTo("answered");
		// Even a provider ignoring the schema cannot cite a candidate from the previous
		// request.
		assertThat(service.answer("只返回 R02").status()).isEqualTo("evidence");
		var prompts = ArgumentCaptor.forClass(Prompt.class);
		verify(model, times(2)).call(prompts.capture());
		var first = (OllamaChatOptions) prompts.getAllValues().get(0).getOptions();
		var next = (OllamaChatOptions) prompts.getValue().getOptions();
		assertThat(first.getInternalToolExecutionEnabled()).isFalse();
		assertThat(first.getToolCallbacks()).isEmpty();
		assertThat(first.getThinkOption().toJsonValue()).isEqualTo(false);
		assertThat(defaults.getFormat()).isNull();
		var mapper = new ObjectMapper();
		var schema = mapper.valueToTree(first.getFormat());
		assertThat(schema.path("required").toString()).isEqualTo("[\"sources\"]");
		assertThat(schema.path("additionalProperties").asBoolean(true)).isFalse();
		assertThat(schema.at("/properties/sources/maxItems").asInt()).isOne();
		assertThat(schema.at("/properties/sources/items/enum").toString()).isEqualTo("[\"R02\",\"R03\"]");
		assertThat(mapper.valueToTree(next.getFormat()).at("/properties/sources/items/enum").toString())
			.isEqualTo("[\"R03\"]");
		assertThat(this.metrics.get("petclinic.rules.selection").tag("outcome", "invalid").timer().count()).isOne();
		assertThat(this.metrics.get("petclinic.rules.selection").tag("outcome", "answered").timer().count()).isOne();
	}

	@Test
	void promptOnlyExperimentUsesTheSameGenerationBudgetAndValidation() {
		var model = mock(ChatModel.class);
		when(model.getDefaultOptions()).thenReturn(OllamaChatOptions.builder().build());
		when(this.retriever.search(anyString())).thenReturn(new Result("lexical", List.of(SESSION)));
		when(model.call(any(Prompt.class))).thenReturn(response("bad json"));
		var service = new RegistrationRules(this.retriever, model, this.metrics, false);
		assertThat(service.answer("有效期").status()).isEqualTo("evidence");
		var prompt = ArgumentCaptor.forClass(Prompt.class);
		verify(model).call(prompt.capture());
		var options = (OllamaChatOptions) prompt.getValue().getOptions();
		assertThat(options.getFormat()).isNull();
		assertThat(options.getNumPredict()).isEqualTo(96);
		assertThat(this.metrics.get("petclinic.rules.selection").tag("outcome", "invalid").timer().count()).isOne();
	}

	@Test
	void groundedAnswerHasOnlySelectedSourcesAndNoToolsOrMemory() {
		when(this.retriever.search(anyString())).thenReturn(new Result("hybrid", List.of(EXPIRY, SESSION)));
		var service = service(prompt -> {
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
		var output = service(model).answer("天气如何？");
		assertThat(output.status()).isEqualTo("abstained");
		assertThat(output.sources()).isEmpty();
		verifyNoInteractions(model);
		assertThat(this.metrics.get("petclinic.rules.retrieval").tag("candidates", "empty").timer().count()).isOne();
		assertThat(this.metrics.find("petclinic.rules.selection").timer()).isNull();
	}

	@Test
	void missingOrInvalidCitationsNeverExposeUnverifiedAnswers() {
		when(this.retriever.search(anyString())).thenReturn(new Result("hybrid", List.of(EXPIRY)));
		for (String invalid : List.of("bad json", "{\"sources\":[\"R99\"]}", "{\"sources\":[\"R02\",\"R03\"]}",
				"{\"sources\":[\"R02\",\"R02\"]}", "{\"sources\":\"R02\"}", "{\"sources\":[\"R02\"]} more",
				"{\"answer\":\"bad [R03]\",\"sources\":[\"R02\"]}")) {
			var output = service(prompt -> response(invalid)).answer("有效期");
			assertThat(output.answer()).doesNotContain("bad");
			assertThat(output.sources()).doesNotContain(SESSION);
			assertThat(output.status()).isIn("evidence", "abstained");
		}
	}

	@Test
	void correctIdCannotAuthorizeAnInventedDeadlineOrAPartialQuote() {
		when(this.retriever.search(anyString())).thenReturn(new Result("hybrid", List.of(EXPIRY)));
		for (String bad : List.of("草稿有效期为 30 分钟。", "0 分钟。", "已经保存到数据库。")) {
			var service = service(prompt -> response("""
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
		var service = service(prompt -> response("{\"sources\":[]}"));
		var output = service.answer("怎么删除草稿？");
		assertThat(output.status()).isEqualTo("abstained");
		assertThat(output.sources()).isEmpty();
	}

	@Test
	void unavailableModelLeavesHandbookAccessible() {
		when(this.retriever.search(anyString())).thenReturn(new Result("lexical", List.of(EXPIRY)));
		var output = service(prompt -> {
			throw new IllegalStateException("offline");
		}).answer("有效期");
		assertThat(output.status()).isEqualTo("evidence");
		assertThat(output.sources()).containsExactly(EXPIRY);
		assertThat(this.metrics.get("petclinic.rules.selection").tag("outcome", "unavailable").timer().count()).isOne();
	}

	@Test
	void toolCallbackReturnsCitedPolicyWithoutRegistrationTools() {
		when(this.retriever.search(anyString())).thenReturn(new Result("hybrid", List.of(EXPIRY)));
		var callbacks = ToolCallbacks.from(service(prompt -> response("{\"sources\":[\"R02\"]}")));
		assertThat(callbacks).hasSize(1);
		assertThat(callbacks[0].getToolDefinition().name()).isEqualTo("lookupRegistrationRules");
		assertThat(callbacks[0].call("{\"question\":\"有效期\"}")).contains("R02", "10 分钟");
	}

	@Test
	void invalidQuestionsNeverReachRetrieval() {
		ChatModel model = mock(ChatModel.class);
		var service = service(model);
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
