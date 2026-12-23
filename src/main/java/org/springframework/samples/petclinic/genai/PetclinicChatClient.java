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

import java.util.List;
import java.util.UUID;

import jakarta.servlet.http.HttpSession;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * This REST controller is being invoked by the in order to interact with the LLM
 *
 * @author Oded Shopen
 */
@RestController
public class PetclinicChatClient {

	// ChatModel is the primary interfaces for interacting with an LLM
	// it is a request/response interface that implements the ModelModel
	// interface. Make suer to visit the source code of the ChatModel and
	// checkout the interfaces in the core spring ai package.
	private final ChatClient chatClient;

	private final PetRegistrationService registrations;

	private final RegistrationRules rules;

	public PetclinicChatClient(ChatClient chatClient, PetRegistrationService registrations, RegistrationRules rules) {
		this.chatClient = chatClient;
		this.registrations = registrations;
		this.rules = rules;
	}

	@PostMapping(path = "/chat/registration-rules", consumes = MediaType.TEXT_PLAIN_VALUE)
	public RegistrationRules.Answer lookupRules(@RequestBody String question) {
		return this.rules.answer(question);
	}

	@PostMapping("/chat")
	public ResponseEntity<String> exchange(@RequestBody String query, HttpSession session) {
		PetRegistrationTool tool = new PetRegistrationTool(this.registrations, session.getId());
		String answer = this.chatClient.prompt()
			.user(user -> user.text(query))
			.advisors(advisors -> advisors.param(ChatMemory.CONVERSATION_ID, session.getId()))
			.tools(tool)
			.call()
			.content();
		var draft = tool.draft();
		if (draft != null) {
			return ResponseEntity.ok()
				.header("X-Pet-Registration-Draft", draft.id().toString())
				.body("Review the details below and click Confirm registration to save.");
		}
		return ResponseEntity.ok(answer);
	}

	@PostMapping(path = "/chat/pet-registrations/{id}/confirm", consumes = MediaType.APPLICATION_JSON_VALUE)
	public PetRegistrationService.Confirmation confirmPetRegistration(@PathVariable UUID id, HttpSession session) {
		return this.registrations.confirm(id, session.getId());
	}

	@GetMapping("/chat/pet-registrations/pending")
	public ResponseEntity<List<PetRegistrationService.Preview>> pendingPetRegistrations(HttpSession session) {
		return ResponseEntity.ok()
			.cacheControl(CacheControl.noStore())
			.body(this.registrations.pending(session.getId()));
	}

	@GetMapping("/chat/pet-registrations/{id}")
	public PetRegistrationService.Preview getPetRegistration(@PathVariable UUID id, HttpSession session) {
		return this.registrations.getPreview(id, session.getId());
	}

}
