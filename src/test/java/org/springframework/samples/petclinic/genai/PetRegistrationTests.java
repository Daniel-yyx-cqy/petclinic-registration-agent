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
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import org.springframework.ai.support.ToolCallbacks;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.samples.petclinic.owner.OwnerRepository;
import org.springframework.samples.petclinic.owner.PetTypeRepository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

@DataJpaTest
@Import(PetRegistrationService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PetRegistrationTests {

	private static final int OWNER_ID = 1;

	private static final LocalDate BIRTH_DATE = LocalDate.of(2020, 5, 1);

	@Autowired
	private PetRegistrationService registrations;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private OwnerRepository owners;

	@Autowired
	private PetTypeRepository types;

	@Test
	void aToolDraftDoesNotWriteAPetAndConcurrentConfirmationsReturnOnePet() throws Exception {
		String session = UUID.randomUUID().toString();
		String name = "Pet" + UUID.randomUUID().toString().substring(0, 12);
		PetRegistrationTool tool = new PetRegistrationTool(this.registrations, session);
		var callback = ToolCallbacks.from(tool)[0];
		String output = callback.call("""
				{"ownerId": 1, "name": "%s", "typeId": 2, "birthDate": "2020-05-01"}
				""".formatted(name));
		var draft = tool.draft();
		assertThat(output).contains(draft.id().toString());
		assertThat(this.registrations.getPreview(draft.id(), session)).isEqualTo(draft);
		assertThat(petsNamed(name)).isZero();

		var workers = Executors.newFixedThreadPool(2);
		var release = new CountDownLatch(1);
		try {
			var first = workers.submit(() -> {
				release.await();
				return this.registrations.confirm(draft.id(), session);
			});
			var second = workers.submit(() -> {
				release.await();
				return this.registrations.confirm(draft.id(), session);
			});
			release.countDown();
			assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(second.get(10, TimeUnit.SECONDS));
			assertThat(petsNamed(name)).isEqualTo(1);
		}
		finally {
			workers.shutdownNow();
		}
	}

	@Test
	void anotherSessionCannotReadOrConfirmTheDraft() {
		var draft = this.registrations.createDraft("creator", OWNER_ID, "WrongSession", 2, BIRTH_DATE);
		assertThatExceptionOfType(ResponseStatusException.class)
			.isThrownBy(() -> this.registrations.getPreview(draft.id(), "other"))
			.satisfies(error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
		assertThatExceptionOfType(ResponseStatusException.class)
			.isThrownBy(() -> this.registrations.confirm(draft.id(), "other"))
			.satisfies(error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
		assertThat(petsNamed("WrongSession")).isZero();
	}

	@Test
	void expiredDraftCannotBeConfirmed() {
		var fixed = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
		var past = new PetRegistrationService(this.jdbc, this.owners, this.types, fixed);
		var draft = past.createDraft("creator", OWNER_ID, "ExpiredDraft", 2, BIRTH_DATE);
		assertThatExceptionOfType(ResponseStatusException.class)
			.isThrownBy(() -> this.registrations.confirm(draft.id(), "creator"))
			.satisfies(error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.GONE));
		assertThat(petsNamed("ExpiredDraft")).isZero();
	}

	private int petsNamed(String name) {
		return this.jdbc.queryForObject("SELECT COUNT(*) FROM pets WHERE owner_id = ? AND name = ?", Integer.class,
				OWNER_ID, name);
	}

}
