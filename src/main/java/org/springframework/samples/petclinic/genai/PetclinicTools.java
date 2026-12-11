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

import com.fasterxml.jackson.core.JsonProcessingException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.samples.petclinic.owner.Owner;
import org.springframework.samples.petclinic.vet.Vet;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * This class defines the tools (also known as function) that the LLM provider will invoke
 * when it requires more Information on a given topic. The currently available tools
 * enable the LLM to get the list of owners and their pets, get information about the
 * veterinarians.
 *
 * @author Oded Shopen
 * @author Antoine Rey
 */
@Component
class PetclinicTools {

	private static final Logger LOGGER = LoggerFactory.getLogger(PetclinicTools.class);

	private final AIDataProvider petclinicAiProvider;

	PetclinicTools(AIDataProvider petclinicAiProvider) {
		this.petclinicAiProvider = petclinicAiProvider;
	}

	@Tool(description = "List the owners that the pet clinic has")
	public List<Owner> listOwners() {
		return petclinicAiProvider.getAllOwners();
	}

	@Tool(description = "List the veterinarians that the pet clinic has")
	public List<String> listVets(Vet vet) {
		try {
			return petclinicAiProvider.getVets(vet);
		}
		catch (JsonProcessingException e) {
			LOGGER.error("Listing Veterinarians failed", e);
			return List.of();
		}
	}

}
