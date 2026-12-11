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

import java.time.LocalDate;
import java.time.format.DateTimeParseException;

import org.springframework.ai.tool.annotation.Tool;

final class PetRegistrationTool {

	private final PetRegistrationService registrations;

	private final String sessionId;

	private PetRegistrationService.Preview draft;

	PetRegistrationTool(PetRegistrationService registrations, String sessionId) {
		this.registrations = registrations;
		this.sessionId = sessionId;
	}

	@Tool(description = "Prepare a pet registration draft for user confirmation. Use an ISO date YYYY-MM-DD.")
	public synchronized PetRegistrationService.Preview draftPetRegistration(int ownerId, String name, int typeId,
			String birthDate) {
		if (this.draft != null) {
			return this.draft;
		}
		LocalDate date;
		try {
			date = LocalDate.parse(birthDate);
		}
		catch (DateTimeParseException ex) {
			throw new IllegalArgumentException("Use a birth date in YYYY-MM-DD format", ex);
		}
		this.draft = this.registrations.createDraft(this.sessionId, ownerId, name, typeId, date);
		return this.draft;
	}

	synchronized PetRegistrationService.Preview draft() {
		return this.draft;
	}

}
