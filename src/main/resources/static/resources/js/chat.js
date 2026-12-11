<!-- JavaScript for handling chatbox interaction -->
<!-- Author : Odedia Shopen -->
function appendMessage(message, type) {
    const chatMessages = document.getElementById('chatbox-messages');
    const messageElement = document.createElement('div');
    messageElement.classList.add('chat-bubble', type);

    messageElement.textContent = message;
    messageElement.style.whiteSpace = 'pre-wrap';

    chatMessages.appendChild(messageElement);

    // Scroll to the bottom of the chatbox to show the latest message
    chatMessages.scrollTop = chatMessages.scrollHeight;
}

function toggleChatbox() {
    const chatbox = document.getElementById('chatbox');
    const chatboxContent = document.getElementById('chatbox-content');

    if (chatbox.classList.contains('minimized')) {
        chatbox.classList.remove('minimized');
        chatboxContent.style.height = '400px'; // Set to initial height when expanded
    } else {
        chatbox.classList.add('minimized');
        chatboxContent.style.height = '40px'; // Set to minimized height
    }
}

async function sendMessage() {
    const input = document.getElementById('chatbox-input');
    const query = input.value;
    if (!query.trim()) return;
    input.value = '';
    appendMessage(query, 'user');

    try {
        const response = await fetch('/chat', {
            method: 'POST',
            headers: {'Content-Type': 'application/json'},
            body: JSON.stringify(query),
        });
        if (!response.ok) throw new Error('Chat request failed');
        appendMessage(await response.text(), 'bot');
        const draftId = response.headers.get('X-Pet-Registration-Draft');
        if (draftId) await showRegistrationDraft(draftId);
    } catch (error) {
        appendMessage(error.message, 'bot');
    }
}

async function showRegistrationDraft(draftId) {
    const url = '/chat/pet-registrations/' + encodeURIComponent(draftId);
    const response = await fetch(url);
    if (!response.ok) throw new Error('The registration draft is unavailable');
    const draft = await response.json();
    const chatMessages = document.getElementById('chatbox-messages');
    const preview = document.createElement('div');
    preview.classList.add('chat-bubble', 'bot');
    preview.append(document.createTextNode(
        `Register ${draft.petName} (${draft.typeName}), born ${draft.birthDate}, to ${draft.ownerName} (#${draft.ownerId})? `
    ));
    const button = document.createElement('button');
    button.type = 'button';
    button.textContent = 'Confirm registration';
    button.addEventListener('click', async () => {
        button.disabled = true;
        try {
            const confirmation = await fetch(url + '/confirm', {
                method: 'POST',
                headers: {'Content-Type': 'application/json'},
                body: '{}',
            });
            if (confirmation.status === 409 || confirmation.status === 410 || confirmation.status === 404) {
                button.replaceWith(document.createTextNode('Draft unavailable. Start a new registration.'));
                return;
            }
            if (!confirmation.ok) throw new Error('Confirmation failed. You can retry.');
            const result = await confirmation.json();
            button.replaceWith(document.createTextNode(`Registered pet #${result.petId}.`));
        } catch (error) {
            appendMessage(error.message || 'Confirmation failed. You can retry.', 'bot');
            button.disabled = false;
        }
    });
    preview.append(button);
    chatMessages.append(preview);
    chatMessages.scrollTop = chatMessages.scrollHeight;
}

function handleKeyPress(event) {
    if (event.key === "Enter") {
        event.preventDefault(); // Prevents adding a newline
        sendMessage(); // Send the message when Enter is pressed
    }
}

// Store text only. Draft buttons belong to the current page.
function saveChatMessages() {
    const messages = document.querySelectorAll('#chatbox-messages .chat-bubble');
    const history = Array.from(messages)
        .filter(message => !message.querySelector('button'))
        .map(message => [message.textContent, message.classList.contains('user') ? 'user' : 'bot']);
    sessionStorage.setItem('petclinicChatHistoryV2', JSON.stringify(history));
}

function loadChatMessages() {
    const history = JSON.parse(sessionStorage.getItem('petclinicChatHistoryV2') || '[]');
    for (const [message, type] of history) {
        appendMessage(message, type);
    }
}
