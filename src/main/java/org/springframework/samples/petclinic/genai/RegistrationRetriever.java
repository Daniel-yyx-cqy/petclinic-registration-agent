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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

/**
 * Exact in-memory search over a small, trusted registration handbook. No owner or session
 * data is indexed. The embedding provider is optional at query time.
 */
@Component
public final class RegistrationRetriever {

	private static final Logger LOGGER = LoggerFactory.getLogger(RegistrationRetriever.class);

	// Treat common Chinese particles as boundaries, e.g. 天的 is not a useful match
	// between 当天的日期 (the current date) and 明天的天气 (tomorrow's weather).
	private static final Pattern TOKEN = Pattern.compile("[\\p{IsHan}&&[^的了吗呢呀]]+|[a-z]+|[0-9]+");

	private static final Set<String> STOP_WORDS = Set.of("a", "an", "the", "to", "of", "in", "for", "if", "or", "and",
			"is", "it", "are", "be", "can", "how", "what", "when", "do", "does", "this", "my", "i", "your", "you", "on",
			"with", "that", "will", "should", "have", "get", "by", "pet", "pets", "clinic", "宠物", "诊所", "可以", "是否",
			"什么", "怎么", "如何");

	private static final double MIN_BM25 = 0.60;

	private static final int CANDIDATES = 5;

	private static final int TOP_K = 3;

	private final EmbeddingModel model;

	private final Clock clock;

	private final double minSimilarity;

	private final List<Rule> rules;

	private final Map<String, Integer> documentFrequency = new HashMap<>();

	private final double averageLength;

	// Both fields are guarded by this. Only the cold index build calls a model under
	// lock.
	private List<float[]> vectors = List.of();

	private Instant retryAt = Instant.MIN;

	@Autowired
	public RegistrationRetriever(EmbeddingModel model, @Value("classpath:/registration-rules.tsv") Resource source,
			@Value("${petclinic.rules.min-similarity:0.45}") double minSimilarity) throws IOException {
		this(model, source, minSimilarity, Clock.systemUTC());
	}

	RegistrationRetriever(EmbeddingModel model, Resource source, double minSimilarity, Clock clock) throws IOException {
		if (!(minSimilarity > 0 && minSimilarity <= 1)) {
			throw new IllegalArgumentException("Minimum cosine similarity must be in (0, 1]");
		}
		this.model = model;
		this.clock = clock;
		this.minSimilarity = minSimilarity;
		this.rules = readRules(source);
		this.averageLength = this.rules.stream().mapToInt(Rule::length).average().orElseThrow();
		for (Rule rule : this.rules) {
			rule.frequencies().keySet().forEach(term -> this.documentFrequency.merge(term, 1, Integer::sum));
		}
	}

	public Result searchLexical(String question) {
		return search(question, false);
	}

	public Result search(String question) {
		return search(question, true);
	}

	private Result search(String question, boolean includeSemantic) {
		if (question == null || question.isBlank() || question.length() > 1024) {
			return new Result("lexical", List.of());
		}
		List<Hit> lexical = lexicalRanking(question);
		List<float[]> index = includeSemantic ? index() : List.of();
		if (!index.isEmpty()) {
			try {
				return new Result("hybrid", fuse(lexical, semanticRanking(question, index)));
			}
			catch (RuntimeException ex) {
				coolDown(ex);
			}
		}
		return new Result("lexical", lexical.stream().limit(TOP_K).toList());
	}

	private List<Hit> semanticRanking(String question, List<float[]> index) {
		float[] query = normalize(this.model.embed(question));
		Map<Hit, Double> scores = new HashMap<>();
		for (int i = 0; i < index.size(); i++) {
			double similarity = dot(query, index.get(i));
			if (similarity >= this.minSimilarity) {
				scores.put(this.rules.get(i).hit(), similarity);
			}
		}
		return ranked(scores);
	}

	private synchronized List<float[]> index() {
		if (this.clock.instant().isBefore(this.retryAt)) {
			return List.of();
		}
		if (this.vectors.isEmpty()) {
			try {
				var texts = this.rules.stream().map(rule -> rule.hit().title() + "\n" + rule.hit().text()).toList();
				var batch = this.model.embed(texts);
				if (batch.size() != this.rules.size()) {
					throw new IllegalStateException("Incomplete embedding batch");
				}
				this.vectors = batch.stream().map(RegistrationRetriever::normalize).toList();
			}
			catch (RuntimeException ex) {
				coolDown(ex);
			}
		}
		return this.vectors;
	}

	private synchronized void coolDown(RuntimeException ex) {
		this.vectors = List.of();
		this.retryAt = this.clock.instant().plusSeconds(60);
		LOGGER.warn("Registration embeddings unavailable ({}). Using BM25 for 60 seconds.",
				ex.getClass().getSimpleName());
	}

	private List<Hit> lexicalRanking(String question) {
		var terms = tokenize(question).keySet();
		Map<Hit, Double> scores = new HashMap<>();
		for (Rule rule : this.rules) {
			// BM25 with k1 = 1.2, b = 0.75. Count each query term once.
			double norm = 1.2 * (0.25 + 0.75 * rule.length() / this.averageLength);
			double score = 0;
			for (String term : terms) {
				int tf = rule.frequencies().getOrDefault(term, 0);
				if (tf > 0) {
					int df = this.documentFrequency.get(term);
					double idf = Math.log1p((this.rules.size() - df + 0.5) / (df + 0.5));
					score += idf * tf * 2.2 / (tf + norm);
				}
			}
			if (score >= MIN_BM25) {
				scores.put(rule.hit(), score);
			}
		}
		return ranked(scores);
	}

	private static List<Hit> ranked(Map<Hit, Double> scores) {
		return scores.keySet()
			.stream()
			.sorted(Comparator.<Hit>comparingDouble(scores::get).reversed().thenComparing(Hit::id))
			.limit(CANDIDATES)
			.toList();
	}

	private static List<Hit> fuse(List<Hit> lexical, List<Hit> semantic) {
		// RRF combines ranks, not incompatible raw score scales. Lexical wins exact ties.
		Map<Hit, Double> scores = new LinkedHashMap<>();
		for (List<Hit> ranking : List.of(lexical, semantic)) {
			for (int i = 0; i < ranking.size(); i++) {
				scores.merge(ranking.get(i), 1.0 / (60 + i + 1), Double::sum);
			}
		}
		return scores.keySet()
			.stream()
			.sorted(Comparator.comparingDouble(scores::get).reversed())
			.limit(TOP_K)
			.toList();
	}

	private static float[] normalize(float[] vector) {
		double norm = Math.sqrt(dot(vector, vector));
		if (!Double.isFinite(norm) || norm == 0) {
			throw new IllegalArgumentException("Invalid embedding");
		}
		float[] copy = vector.clone();
		for (int i = 0; i < copy.length; i++) {
			copy[i] /= norm;
		}
		return copy;
	}

	private static double dot(float[] left, float[] right) {
		if (left.length != right.length) {
			throw new IllegalArgumentException("Inconsistent embedding dimensions");
		}
		double sum = 0;
		for (int i = 0; i < left.length; i++) {
			sum += (double) left[i] * right[i];
		}
		return sum;
	}

	private static List<Rule> readRules(Resource source) throws IOException {
		List<Rule> rules = new ArrayList<>();
		Set<String> ids = new HashSet<>();
		for (String line : source.getContentAsString(StandardCharsets.UTF_8).lines().toList()) {
			if (line.isBlank() || line.startsWith("#")) {
				continue;
			}
			String[] fields = line.split("\t", -1);
			if (fields.length != 3 || !fields[0].matches("[A-Za-z0-9._-]{1,64}") || !ids.add(fields[0])
					|| fields[1].isBlank() || fields[2].isBlank()) {
				throw new IllegalArgumentException("Invalid or duplicate registration rule");
			}
			var terms = tokenize(fields[1] + " " + fields[2]);
			if (terms.isEmpty()) {
				throw new IllegalArgumentException("Registration rule has no searchable terms: " + fields[0]);
			}
			int length = terms.values().stream().mapToInt(Integer::intValue).sum();
			rules.add(new Rule(new Hit(fields[0], fields[1], fields[2]), terms, length));
		}
		if (rules.isEmpty()) {
			throw new IllegalArgumentException("The registration handbook is empty");
		}
		return List.copyOf(rules);
	}

	private static Map<String, Integer> tokenize(String text) {
		Map<String, Integer> terms = new HashMap<>();
		var matcher = TOKEN.matcher(text.toLowerCase(Locale.ROOT));
		while (matcher.find()) {
			String word = matcher.group();
			if (Character.UnicodeScript.of(word.codePointAt(0)) == Character.UnicodeScript.HAN) {
				int[] chars = word.codePoints().toArray();
				for (int i = 1; i < chars.length; i++) {
					terms.merge(new String(chars, i - 1, 2), 1, Integer::sum);
				}
			}
			else {
				terms.merge(word, 1, Integer::sum);
			}
		}
		terms.keySet().removeAll(STOP_WORDS);
		return terms;
	}

	private record Rule(Hit hit, Map<String, Integer> frequencies, int length) {
	}

	public record Hit(String id, String title, String text) {
	}

	public record Result(String mode, List<Hit> hits) {
	}

}
