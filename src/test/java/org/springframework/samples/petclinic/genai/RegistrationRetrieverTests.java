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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.core.io.ByteArrayResource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class RegistrationRetrieverTests {

	private static final ByteArrayResource RULES = source("""
			# Rule ID, title, body
			R1	草稿过期	expiry expiry expiry
			R2	确认期限	expiry confirmation time
			R3	出生日期	当天的日期 birth date format
			R4	宠物名字长度	pet name length limit
			R5	重复提交	repeated confirmation
			""");

	@Test
	void lexicalSearchMatchesChineseBigramsAndEnglishWordsWithoutEmbedding() throws IOException {
		var model = new TestModel(text -> {
			throw new AssertionError("Lexical search should not call the model");
		});
		var retriever = new RegistrationRetriever(model, RULES, 0.60);
		assertThat(retriever.searchLexical("出生日期怎么填？").hits()).extracting("id").containsExactly("R3");
		assertThat(retriever.searchLexical("What is the EXPIRY?").hits()).extracting("id").containsExactly("R1", "R2");
		assertThat(retriever.searchLexical("name birth expiry repeated").hits()).hasSize(3);
		assertThat(retriever.searchLexical("周末有雨吗？").hits()).isEmpty();
		assertThat(retriever.searchLexical("明天的天气如何？").hits()).isEmpty();
		assertThat(retriever.searchLexical("Where is the pet clinic?").hits()).isEmpty();
		assertThat(retriever.searchLexical("What is the weather?").hits()).isEmpty();
		assertThat(retriever.search("  ").hits()).isEmpty();
		assertThat(retriever.search("expiry".repeat(500)).hits()).isEmpty();
	}

	@Test
	void reciprocalRankFusionRewardsAgreementAndRejectsLowCosineMatches() throws IOException {
		var model = new TestModel(text -> {
			if (text.startsWith("出生日期")) {
				return new float[] { 1, 0 };
			}
			if (text.startsWith("确认期限")) {
				return new float[] { 8, 6 };
			}
			return text.equals("expiry") ? new float[] { 2, 0 } : new float[] { 10, 100 };
		});
		var retriever = new RegistrationRetriever(model, RULES, 0.60);
		// BM25: R1, R2. Cosine: R3, R2. R2 wins because both lists include it.
		var result = retriever.search("expiry");
		assertThat(result.mode()).isEqualTo("hybrid");
		assertThat(result.hits()).extracting("id").containsExactly("R2", "R1", "R3");
	}

	@Test
	void semanticSearchRecoversParaphrasesButCanReturnNoEvidence() throws IOException {
		var model = new TestModel(text -> {
			if (text.equals("天气预报")) {
				return new float[] { -1, -1 };
			}
			if (text.equals("几时失效") || text.startsWith("草稿过期")) {
				return new float[] { 1, 0 };
			}
			return new float[] { 0, 1 };
		});
		var retriever = new RegistrationRetriever(model, RULES, 0.60);
		assertThat(retriever.searchLexical("几时失效").hits()).isEmpty();
		assertThat(retriever.search("几时失效").hits()).extracting("id").containsExactly("R1");
		assertThat(retriever.search("天气预报").hits()).isEmpty();
		assertThat(model.batches.get()).isEqualTo(1);
	}

	@Test
	void indexFailureFallsBackWithoutRetryingForEveryRequest() throws IOException {
		var model = new TestModel(text -> {
			throw new IllegalStateException("offline");
		});
		var retriever = new RegistrationRetriever(model, RULES, 0.60, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
		assertThat(retriever.search("长度")).isEqualTo(retriever.searchLexical("长度"));
		assertThat(retriever.search("出生日期").hits()).extracting("id").containsExactly("R3");
		assertThat(model.batches.get()).isEqualTo(1);
	}

	@Test
	void badQueryVectorsFallBackInsteadOfReturningInvalidScores() throws IOException {
		for (var bad : List.of(new float[] { 0, 0 }, new float[] { Float.NaN, 0 }, new float[] { 1 })) {
			var model = new TestModel(text -> text.equals("expiry") ? bad : new float[] { 1, 0 });
			var retriever = new RegistrationRetriever(model, RULES, 0.60);
			assertThat(retriever.search("expiry")).isEqualTo(retriever.searchLexical("expiry"));
		}
	}

	@Test
	void concurrentQueriesShareALazilyBuiltIndex() throws Exception {
		var model = new TestModel(text -> new float[] { 1, 0 });
		var retriever = new RegistrationRetriever(model, RULES, 0.60);
		assertThat(model.batches.get()).isZero();
		var executor = Executors.newFixedThreadPool(2);
		var start = new CountDownLatch(1);
		try {
			var first = executor.submit(() -> {
				start.await();
				return retriever.search("birth date");
			});
			var second = executor.submit(() -> {
				start.await();
				return retriever.search("birth date");
			});
			start.countDown();
			assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(second.get(5, TimeUnit.SECONDS));
			assertThat(model.batches.get()).isEqualTo(1);
		}
		finally {
			executor.shutdownNow();
		}
	}

	@Test
	void malformedOrAmbiguousRulesAreRejectedOnLoad() {
		var model = new TestModel(text -> new float[] { 1, 0 });
		for (String invalid : List.of("# empty", "A\tname", "A\tname\t  ", "A\tname\tlength\nA\tdraft\texpiry",
				"<html>\tname\tlength")) {
			assertThatIllegalArgumentException()
				.isThrownBy(() -> new RegistrationRetriever(model, source(invalid), 0.6));
		}
	}

	private static ByteArrayResource source(String text) {
		return new ByteArrayResource(text.getBytes(StandardCharsets.UTF_8));
	}

	// Deterministic vectors isolate ranking logic from any particular model or network.
	private static final class TestModel implements EmbeddingModel {

		private final AtomicInteger batches = new AtomicInteger();

		private final Function<String, float[]> encode;

		private TestModel(Function<String, float[]> encode) {
			this.encode = encode;
		}

		@Override
		public EmbeddingResponse call(EmbeddingRequest request) {
			if (request.getInstructions().size() > 1) {
				this.batches.incrementAndGet();
			}
			var results = new ArrayList<Embedding>();
			for (String text : request.getInstructions()) {
				results.add(new Embedding(this.encode.apply(text), results.size()));
			}
			return new EmbeddingResponse(results);
		}

		@Override
		public float[] embed(Document document) {
			return this.encode.apply(document.getText());
		}

	}

}
