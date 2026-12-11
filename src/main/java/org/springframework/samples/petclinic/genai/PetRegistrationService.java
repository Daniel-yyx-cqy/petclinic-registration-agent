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

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.samples.petclinic.owner.Owner;
import org.springframework.samples.petclinic.owner.OwnerRepository;
import org.springframework.samples.petclinic.owner.Pet;
import org.springframework.samples.petclinic.owner.PetType;
import org.springframework.samples.petclinic.owner.PetTypeRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PetRegistrationService {

	private static final Duration DRAFT_LIFETIME = Duration.ofMinutes(10);

	private static final String FIND_DRAFT = """
			SELECT * FROM pet_registration_drafts WHERE id = ? AND session_id = ?
			""";

	private final JdbcTemplate jdbc;

	private final OwnerRepository owners;

	private final PetTypeRepository types;

	private final Clock clock;

	@Autowired
	public PetRegistrationService(JdbcTemplate jdbc, OwnerRepository owners, PetTypeRepository types) {
		this(jdbc, owners, types, Clock.systemUTC());
	}

	PetRegistrationService(JdbcTemplate jdbc, OwnerRepository owners, PetTypeRepository types, Clock clock) {
		this.jdbc = jdbc;
		this.owners = owners;
		this.types = types;
		this.clock = clock;
	}

	@Transactional
	public Preview createDraft(String sessionId, int ownerId, String name, int typeId, LocalDate birthDate) {
		String petName = name == null ? "" : name.strip();
		if (petName.isBlank() || petName.length() > 30 || birthDate == null
				|| birthDate.isAfter(LocalDate.now(this.clock)) || birthDate.getYear() < 1900) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Provide a valid pet name and birth date");
		}
		Owner owner = requireOwner(ownerId);
		PetType type = requireType(typeId);
		if (owner.getPet(petName) != null) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "Owner already has a pet with that name");
		}
		UUID id = UUID.randomUUID();
		String ownerName = owner.getFirstName() + " " + owner.getLastName();
		Instant expiresAt = this.clock.instant().plus(DRAFT_LIFETIME).truncatedTo(ChronoUnit.MILLIS);
		this.jdbc.update("""
				INSERT INTO pet_registration_drafts
				(id, session_id, owner_id, owner_name, pet_name, type_id, type_name, birth_date, expires_at_ms)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
				""", id.toString(), sessionId, ownerId, ownerName, petName, typeId, type.getName(), birthDate,
				expiresAt.toEpochMilli());
		return new Preview(id, ownerId, ownerName, petName, typeId, type.getName(), birthDate, expiresAt);
	}

	@Transactional(readOnly = true)
	public Preview getPreview(UUID id, String sessionId) {
		Draft draft = loadDraft(FIND_DRAFT, id, sessionId);
		checkExpiry(draft.preview());
		return draft.preview();
	}

	@Transactional
	public Confirmation confirm(UUID id, String sessionId) {
		Draft draft = loadDraft(FIND_DRAFT + " FOR UPDATE", id, sessionId);
		if (draft.petId() != null) {
			return new Confirmation(draft.petId());
		}
		Preview preview = draft.preview();
		checkExpiry(preview);
		Owner owner = requireOwner(preview.ownerId());
		PetType type = requireType(preview.typeId());
		String ownerName = owner.getFirstName() + " " + owner.getLastName();
		if (!ownerName.equals(preview.ownerName()) || !type.getName().equals(preview.typeName())
				|| owner.getPet(preview.petName()) != null) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "Registration changed. Create a new draft.");
		}
		Pet pet = new Pet();
		pet.setName(preview.petName());
		pet.setType(type);
		pet.setBirthDate(preview.birthDate());
		owner.addPet(pet);
		Owner savedOwner = this.owners.saveAndFlush(owner);
		Pet savedPet = Objects.requireNonNull(savedOwner.getPet(preview.petName(), true),
				"Persisted owner is missing the registered pet");
		this.jdbc.update("UPDATE pet_registration_drafts SET pet_id = ? WHERE id = ?", savedPet.getId(), id.toString());
		return new Confirmation(savedPet.getId());
	}

	private Draft loadDraft(String sql, UUID id, String sessionId) {
		return this.jdbc.query(sql, this::readDraft, id.toString(), sessionId)
			.stream()
			.findFirst()
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Draft not found"));
	}

	private Draft readDraft(ResultSet row, int rowNumber) throws SQLException {
		Preview preview = new Preview(UUID.fromString(row.getString("id")), row.getInt("owner_id"),
				row.getString("owner_name"), row.getString("pet_name"), row.getInt("type_id"),
				row.getString("type_name"), row.getObject("birth_date", LocalDate.class),
				Instant.ofEpochMilli(row.getLong("expires_at_ms")));
		return new Draft(preview, row.getObject("pet_id", Integer.class));
	}

	private void checkExpiry(Preview preview) {
		if (!preview.expiresAt().isAfter(this.clock.instant())) {
			throw new ResponseStatusException(HttpStatus.GONE, "Draft expired");
		}
	}

	private Owner requireOwner(int ownerId) {
		return this.owners.findById(ownerId)
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Owner not found"));
	}

	private PetType requireType(int typeId) {
		return this.types.findById(typeId)
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown pet type"));
	}

	public record Preview(UUID id, int ownerId, String ownerName, String petName, int typeId, String typeName,
			LocalDate birthDate, Instant expiresAt) {
	}

	public record Confirmation(int petId) {
	}

	private record Draft(Preview preview, Integer petId) {
	}

}
