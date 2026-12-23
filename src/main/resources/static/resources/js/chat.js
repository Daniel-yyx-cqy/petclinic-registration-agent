<!-- JavaScript for handling chatbox interaction -->
<!-- Author : Odedia Shopen -->
function appendMessage(message, type, chatMessages = document.getElementById('chatbox-messages')) {
    const messageElement = document.createElement('div');
    messageElement.classList.add('chat-bubble', type);

    messageElement.textContent = message;
    messageElement.style.whiteSpace = 'pre-wrap';

    chatMessages.appendChild(messageElement);

    // Scroll to the bottom of the chatbox to show the latest message
    chatMessages.scrollTop = chatMessages.scrollHeight;
    return messageElement;
}

function toggleChatbox(button) {
    const minimized = document.getElementById('chatbox').classList.toggle('minimized');
    button.setAttribute('aria-expanded', String(!minimized));
}

function selectChatMode(selected) {
    for (const button of document.querySelectorAll('.chatbox-modes button')) {
        const panel = document.getElementById(button.getAttribute('aria-controls'));
        panel.hidden = button !== selected;
        button.setAttribute('aria-pressed', String(!panel.hidden));
        if (!panel.hidden) panel.querySelector('input').focus();
    }
}

function fillRuleExample(button) {
    const input = document.querySelector('#rules-panel input');
    input.value = button.textContent;
    input.focus();
}

async function askRegistrationRule(form) {
    const input = form.elements.question;
    const submit = form.querySelector('button');
    const question = input.value.trim();
    if (!question || submit.disabled) return;

    const messages = document.getElementById('rules-messages');
    submit.disabled = true;
    input.value = '';
    appendMessage(question, 'user', messages);
    const reply = appendMessage('正在查询登记规则…', 'bot', messages);
    try {
        const response = await fetch('/chat/registration-rules', {
            method: 'POST',
            headers: {'Content-Type': 'text/plain;charset=UTF-8'},
            body: question,
        });
        if (!response.ok) throw new Error('Rule lookup failed');
        const {answer, mode, sources} = await response.json();
        reply.textContent = answer;
        const label = document.createElement('small');
        label.textContent = mode === 'hybrid' ? '混合检索 · 关键词与向量' : '关键词检索';
        reply.append(label);
        for (const source of sources) {
            const details = document.createElement('details');
            const summary = document.createElement('summary');
            summary.textContent = `[${source.id}] ${source.title}`;
            details.append(summary, document.createTextNode(source.text));
            reply.append(details);
        }
    } catch (error) {
        reply.textContent = '规则查询失败，请稍后重试。';
        if (!input.value) input.value = question;
    } finally {
        submit.disabled = false;
        messages.scrollTop = messages.scrollHeight;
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
    const response = await fetch(url, {cache: 'no-store'});
    if (!response.ok) throw new Error('The registration draft is unavailable');
    renderRegistrationDraft(await response.json());
}

function renderRegistrationDraft(draft) {
    // Page recovery and a new chat response can observe the same pending draft.
    const elementId = 'registration-' + draft.id;
    if (document.getElementById(elementId)) return;
    const url = '/chat/pet-registrations/' + encodeURIComponent(draft.id);
    const chatMessages = document.getElementById('chatbox-messages');
    const preview = document.createElement('div');
    preview.id = elementId;
    preview.classList.add('chat-bubble', 'bot', 'registration-card');
    const deadline = document.createElement('small');
    deadline.textContent = 'Review before ' + new Date(draft.expiresAt).toLocaleTimeString();
    preview.append(deadline, document.createElement('br'));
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
            if ([404, 409, 410].includes(confirmation.status)) {
                deadline.textContent = 'Review unavailable';
                const reason = confirmation.status === 409 ? 'Details changed or duplicate name.'
                    : confirmation.status === 410 ? 'Draft expired.' : 'Draft unavailable in this session.';
                button.replaceWith(document.createTextNode(reason + ' Check the record before starting again.'));
                return;
            }
            if (!confirmation.ok) throw new Error('Confirmation failed. You can retry.');
            const result = await confirmation.json();
            deadline.textContent = 'Registration confirmed';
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

// Restore actionable cards only from the session-checked server response.
function saveChatMessages() {
    const messages = document.querySelectorAll('#chatbox-messages .chat-bubble');
    const history = Array.from(messages)
        .filter(message => !message.classList.contains('registration-card') && !message.querySelector('button'))
        .map(message => [message.textContent, message.classList.contains('user') ? 'user' : 'bot']);
    sessionStorage.setItem('petclinicChatHistoryV2', JSON.stringify(history));
}

async function loadChatMessages() {
    try {
        const history = JSON.parse(sessionStorage.getItem('petclinicChatHistoryV2') || '[]');
        for (const [message, type] of history) {
            appendMessage(message, type);
        }
    } catch {
        // Storage can be disabled. The server can still restore pending reviews.
    }
    try {
        const response = await fetch('/chat/pet-registrations/pending', {cache: 'no-store'});
        if (!response.ok) throw new Error('Pending drafts unavailable');
        const drafts = await response.json();
        for (const draft of drafts.reverse()) renderRegistrationDraft(draft);
    } catch {
        const notice = appendMessage('Could not load pending drafts. Refresh to retry.', 'bot');
        notice.classList.add('registration-card');
    }
}
