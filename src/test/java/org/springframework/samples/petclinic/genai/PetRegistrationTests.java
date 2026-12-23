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

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import org.springframework.ai.support.ToolCallbacks;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.samples.petclinic.genai.PetRegistrationService.Confirmation;
import org.springframework.samples.petclinic.genai.PetRegistrationService.Preview;
import org.springframework.samples.petclinic.owner.OwnerRepository;
import org.springframework.samples.petclinic.owner.PetTypeRepository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

@DataJpaTest
@Import(PetRegistrationService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PetRegistrationTests {

	private static final int OWNER_ID = 1;

	private static final LocalDate BIRTH_DATE = LocalDate.of(2020, 5, 1);

	private final String session = "A" + UUID.randomUUID();

	private final String otherSession = "B" + UUID.randomUUID();

	private final String name = "Pet" + UUID.randomUUID().toString().substring(0, 12);

	@Autowired
	private PlatformTransactionManager transactions;

	@Autowired
	private PetRegistrationService registrations;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private OwnerRepository owners;

	@Autowired
	private PetTypeRepository types;

	@AfterEach
	void removeCommittedRegistrations() {
		this.jdbc.update("""
				DELETE FROM pets WHERE id IN
				(SELECT pet_id FROM pet_registration_drafts WHERE session_id IN (?, ?))
				""", this.session, this.otherSession);
		this.jdbc.update("DELETE FROM pet_registration_drafts WHERE session_id IN (?, ?, ?)", this.session,
				this.otherSession, this.session.toLowerCase(Locale.ROOT));
	}

	@Test
	void aToolDraftDoesNotWriteAPetAndConcurrentConfirmationsReturnOnePet() throws Exception {
		PetRegistrationTool tool = new PetRegistrationTool(this.registrations, this.session);
		var callback = ToolCallbacks.from(tool)[0];
		String output = callback.call("""
				{"ownerId": 1, "name": "%s", "typeId": 2, "birthDate": "2020-05-01"}
				""".formatted(this.name));
		var draft = tool.draft();
		assertThat(output).contains(draft.id().toString());
		assertThat(this.registrations.getPreview(draft.id(), this.session)).isEqualTo(draft);
		assertThat(petsNamed(OWNER_ID)).isZero();

		var results = confirmTogether(draft, this.session, draft, this.session);
		assertThat(results.get(0)).isPresent().isEqualTo(results.get(1));
		assertThat(petsNamed(OWNER_ID)).isEqualTo(1);
	}

	@Test
	void pendingExcludesOtherSessionsExpiredAndConfirmedDrafts() {
		var pending = this.registrations.createDraft(this.session, OWNER_ID, this.name, 2, BIRTH_DATE);
		var expired = this.registrations.createDraft(this.session, OWNER_ID, this.name + "Old", 2, BIRTH_DATE);
		this.jdbc.update("UPDATE pet_registration_drafts SET expires_at_ms = 0 WHERE id = ?", expired.id().toString());
		var confirmed = this.registrations.createDraft(this.session, OWNER_ID, this.name + "Done", 2, BIRTH_DATE);
		this.registrations.confirm(confirmed.id(), this.session);
		var other = this.registrations.createDraft(this.otherSession, OWNER_ID, this.name, 2, BIRTH_DATE);

		assertThat(this.registrations.pending(this.session)).containsExactly(pending);
		assertThat(this.registrations.pending(this.otherSession)).containsExactly(other);
		this.registrations.confirm(pending.id(), this.session);
		assertThat(this.registrations.pending(this.session)).isEmpty();
	}

	@Test
	void pendingReturnsTenNewestMatchingDraftsWithStableTieBreaks() {
		var drafts = new ArrayList<Preview>();
		var now = Instant.now();
		for (int i = 0; i < 12; i++) {
			// Pairs share the same expiry. The newest row belongs to a similar session.
			var clock = Clock.fixed(now.plusSeconds(i / 2), ZoneOffset.UTC);
			var service = new PetRegistrationService(this.jdbc, this.owners, this.types, clock);
			String token = i == 11 ? this.session.toLowerCase(Locale.ROOT) : this.session;
			drafts.add(service.createDraft(token, OWNER_ID, this.name + i, 2, BIRTH_DATE));
		}
		var expected = drafts.subList(0, 11)
			.stream()
			.sorted(Comparator.comparing(Preview::expiresAt).reversed().thenComparing(draft -> draft.id().toString()))
			.limit(10)
			.toList();
		assertThat(this.registrations.pending(this.session)).containsExactlyElementsOf(expected);
		assertThat(this.registrations.pending(this.session.toLowerCase(Locale.ROOT))).containsExactly(drafts.get(11));
	}

	@Test
	void concurrentDraftsForTheSameOwnerIgnoreCaseAndOnlyOneCommits() throws Exception {
		var first = this.registrations.createDraft(this.session, OWNER_ID, this.name, 2, BIRTH_DATE);
		var second = this.registrations.createDraft(this.otherSession, OWNER_ID, this.name.toUpperCase(Locale.ROOT), 1,
				BIRTH_DATE);
		var results = confirmTogether(first, this.session, second, this.otherSession);
		assertThat(results).containsOnlyOnce(Optional.empty());
		assertThat(petsNamed(OWNER_ID)).isEqualTo(1);
		assertThat(savedPet(first)).isEqualTo(results.get(0));
		assertThat(savedPet(second)).isEqualTo(results.get(1));
	}

	@Test
	void concurrentDraftsForDifferentOwnersCanUseTheSameName() throws Exception {
		var first = this.registrations.createDraft(this.session, OWNER_ID, this.name, 2, BIRTH_DATE);
		var second = this.registrations.createDraft(this.otherSession, 2, this.name, 2, BIRTH_DATE);
		var results = confirmTogether(first, this.session, second, this.otherSession);
		assertThat(results).allMatch(Optional::isPresent).doesNotHaveDuplicates();
		assertThat(petsNamed(OWNER_ID)).isEqualTo(1);
		assertThat(petsNamed(2)).isEqualTo(1);
	}

	@Test
	void retryAfterLostResponseReturnsOriginalIdEvenAfterTheDraftExpires() {
		var draft = this.registrations.createDraft(this.session, OWNER_ID, this.name, 2, BIRTH_DATE);
		var confirmation = this.registrations.confirm(draft.id(), this.session);
		this.jdbc.update("UPDATE pet_registration_drafts SET expires_at_ms = 0 WHERE id = ?", draft.id().toString());
		assertThat(this.registrations.confirm(draft.id(), this.session)).isEqualTo(confirmation);
		assertThat(petsNamed(OWNER_ID)).isEqualTo(1);
	}

	@Test
	void rolledBackConfirmationLeavesTheDraftRetryable() {
		var draft = this.registrations.createDraft(this.session, OWNER_ID, this.name, 2, BIRTH_DATE);
		new TransactionTemplate(this.transactions).executeWithoutResult(status -> {
			this.registrations.confirm(draft.id(), this.session);
			status.setRollbackOnly();
		});
		assertThat(savedPet(draft)).isEmpty();
		assertThat(petsNamed(OWNER_ID)).isZero();
		var retry = this.registrations.confirm(draft.id(), this.session);
		assertThat(savedPet(draft)).contains(retry);
		assertThat(petsNamed(OWNER_ID)).isEqualTo(1);
	}

	@Test
	void anotherSessionCannotReadOrConfirmTheDraft() {
		var draft = this.registrations.createDraft(this.session, OWNER_ID, this.name, 2, BIRTH_DATE);
		for (String other : List.of(this.otherSession, this.session.toLowerCase(Locale.ROOT))) {
			assertThatExceptionOfType(ResponseStatusException.class)
				.isThrownBy(() -> this.registrations.getPreview(draft.id(), other))
				.satisfies(error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
			assertThatExceptionOfType(ResponseStatusException.class)
				.isThrownBy(() -> this.registrations.confirm(draft.id(), other))
				.satisfies(error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
		}
		assertThat(petsNamed(OWNER_ID)).isZero();
	}

	@Test
	void expiredDraftCannotBeConfirmed() {
		var fixed = Clock.fixed(Instant.parse("2021-01-01T00:00:00Z"), ZoneOffset.UTC);
		var past = new PetRegistrationService(this.jdbc, this.owners, this.types, fixed);
		var draft = past.createDraft(this.session, OWNER_ID, this.name, 2, BIRTH_DATE);
		assertThatExceptionOfType(ResponseStatusException.class)
			.isThrownBy(() -> this.registrations.confirm(draft.id(), this.session))
			.satisfies(error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.GONE));
		assertThat(petsNamed(OWNER_ID)).isZero();
	}

	private List<Optional<Confirmation>> confirmTogether(Preview first, String firstSession, Preview second,
			String secondSession) throws Exception {
		var workers = Executors.newFixedThreadPool(2);
		var ready = new CountDownLatch(2);
		try {
			var left = workers.submit(() -> tryConfirm(first, firstSession, ready));
			var right = workers.submit(() -> tryConfirm(second, secondSession, ready));
			return List.of(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS));
		}
		finally {
			workers.shutdownNow();
		}
	}

	private Optional<Confirmation> tryConfirm(Preview draft, String sessionId, CountDownLatch ready) {
		try {
			return Optional.of(new TransactionTemplate(this.transactions).execute(status -> {
				// Both transactions must be open before either calls the service.
				ready.countDown();
				try {
					assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					throw new AssertionError(ex);
				}
				return this.registrations.confirm(draft.id(), sessionId);
			}));
		}
		catch (ResponseStatusException ex) {
			assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
			return Optional.empty();
		}
	}

	private Optional<Confirmation> savedPet(Preview draft) {
		Integer petId = this.jdbc.queryForObject("SELECT pet_id FROM pet_registration_drafts WHERE id = ?",
				Integer.class, draft.id().toString());
		return Optional.ofNullable(petId).map(Confirmation::new);
	}

	private int petsNamed(int ownerId) {
		return this.jdbc.queryForObject("SELECT COUNT(*) FROM pets WHERE owner_id = ? AND LOWER(name) = LOWER(?)",
				Integer.class, ownerId, this.name);
	}

}
