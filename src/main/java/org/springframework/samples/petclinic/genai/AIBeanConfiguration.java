/*
 * Copyright 2012-2024 the original author or authors.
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

import com.fasterxml.jackson.annotation.JsonValue;

import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.ThinkOption;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.boot.restclient.RestClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;

/**
 * A Configuration class for beans used by the Chat Client.
 *
 * @author Oded Shopen
 */
@Configuration
public class AIBeanConfiguration {

	@Bean
	VectorStore vectorStore(EmbeddingModel embeddingModel) {
		return SimpleVectorStore.builder(embeddingModel).build();
	}

	// Spring AI M1's ThinkOption serializer targets Jackson 2. The Jackson 3 HTTP
	// client would send {"enabled":false} where Ollama expects a scalar boolean.
	@Bean
	RestClientCustomizer ollamaRequestFormat() {
		return client -> client
			.configureMessageConverters(converters -> converters.registerDefaults().configureMessageConverters(c -> {
				if (c instanceof JacksonJsonHttpMessageConverter json) {
					var mapper = json.getMapper().rebuild().addMixIn(ThinkOption.class, ThinkValue.class).build();
					json.registerMappersForType(OllamaApi.ChatRequest.class,
							types -> types.put(MediaType.APPLICATION_JSON, mapper));
				}
			}));
	}

	private interface ThinkValue {

		@JsonValue
		Object toJsonValue();

	}

}
