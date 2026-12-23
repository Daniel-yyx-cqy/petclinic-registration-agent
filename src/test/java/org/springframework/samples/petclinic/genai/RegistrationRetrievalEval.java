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
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.samples.petclinic.genai.RegistrationRetriever.Hit;
import org.springframework.samples.petclinic.genai.RegistrationRetriever.Result;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Opt-in evaluation with a real embedding model, no chat completions. Run explicitly with
 * -Dtest=RegistrationRetrievalEval. Never count a fallback as a hybrid result.
 */
@EnabledIfSystemProperty(named = "test", matches = ".*RegistrationRetrievalEval.*")
@SpringBootTest(properties = "spring.docker.compose.enabled=false")
class RegistrationRetrievalEval {

	@Autowired
	private RegistrationRetriever retriever;

	@Test
	void compareRankings() throws IOException {
		for (String file : List.of("registration-eval.tsv", "registration-holdout.tsv", "registration-challenge.tsv")) {
			System.out.println("DATASET " + file);
			var questions = new ClassPathResource(file).getContentAsString(StandardCharsets.UTF_8)
				.lines()
				.filter(line -> !line.startsWith("#") && !line.isBlank())
				.toList();
			evaluate(questions, "lexical", this.retriever::searchLexical);
			evaluate(questions, "hybrid", this.retriever::search);
		}
	}

	private static void evaluate(List<String> questions, String mode, Function<String, Result> search) {
		int positives = 0;
		int negatives = 0;
		int first = 0;
		int hits = 0;
		int empty = 0;
		double reciprocalRank = 0;
		for (String line : questions) {
			String[] row = line.split("\t");
			String expected = row[0];
			String question = row[1];
			var result = search.apply(question);
			assertThat(result.mode()).as("Check embedding model availability").isEqualTo(mode);
			List<String> ids = result.hits().stream().map(Hit::id).toList();
			System.out.printf("CASE\t%s\t%s\t%s\t%s%n", mode, expected, String.join(",", ids), question);
			if ("-".equals(expected)) {
				negatives++;
				if (ids.isEmpty()) {
					empty++;
				}
				continue;
			}
			positives++;
			int rank = ids.indexOf(expected) + 1;
			if (rank == 1) {
				first++;
			}
			if (rank > 0) {
				hits++;
				reciprocalRank += 1.0 / rank;
			}
		}
		assertThat(positives).isPositive();
		assertThat(negatives).isPositive();
		System.out.printf(Locale.ROOT, "SCORE %s Hit@1=%d/%d Hit@3=%d/%d MRR@3=%.4f empty=%d/%d%n", mode, first,
				positives, hits, positives, reciprocalRank / positives, empty, negatives);
	}

}
