// The customer chat widget: a bubble in the corner that opens a chat panel.
// Each question goes to POST /api/ask on its own. The chat only lives in this page: a reload clears it.

const MAX_CHARS = 300; // same as Shared.MAX_QUESTION_CHARS
// Backend address from the script tag's data-api; empty means the same server that sent this file
const API_BASE = (document.currentScript as HTMLScriptElement | null)?.dataset.api ?? "";
const CAP_MESSAGE = "Character cap reached, please shorten your question or split it into multiple messages.";
const ERROR_MESSAGE = "Sorry, I can't answer right now. Please reach out to our team here: "
    + "https://fuchsiashoes.com/pages/contact-us";

interface AskReply {
    answered: boolean;
    text: string;
}

/** Creates an element with a class, and optional text set safely (never as HTML). */
function el<K extends keyof HTMLElementTagNameMap>(tag: K, className: string, text?: string): HTMLElementTagNameMap[K] {
    const node = document.createElement(tag);
    node.className = className;
    if (text !== undefined) {
        node.textContent = text;
    }
    return node;
}

/** Adds text to a bubble, turning https:// links into clickable links. No innerHTML, so nothing can inject markup. */
function appendWithLinks(bubble: HTMLElement, text: string): void {
    const pattern = /https?:\/\/[^\s<>"]+[^\s<>".,!?)]/g;
    let last = 0;
    for (const match of text.matchAll(pattern)) {
        const start = match.index ?? 0;
        bubble.append(text.slice(last, start));
        const link = el("a", "fc-link", match[0]);
        link.href = match[0];
        link.target = "_blank";
        link.rel = "noopener noreferrer";
        bubble.append(link);
        last = start + match[0].length;
    }
    bubble.append(text.slice(last));
}

function buildWidget(): void {
    // ---------- the bubble ----------
    const launcher = el("button", "fc-launcher");
    launcher.type = "button";
    launcher.setAttribute("aria-label", "Chat with us");
    launcher.setAttribute("aria-expanded", "false");
    launcher.innerHTML = '<svg viewBox="0 0 24 24" width="28" height="28" aria-hidden="true">'
        + '<path fill="currentColor" d="M4 3h16a2 2 0 0 1 2 2v11a2 2 0 0 1-2 2H8l-5 4V5a2 2 0 0 1 2-2z"/></svg>';

    // ---------- the panel ----------
    const panel = el("section", "fc-panel");
    panel.hidden = true;
    panel.setAttribute("aria-label", "Fuchsia support chat");

    const header = el("header", "fc-header");
    const title = el("p", "fc-title", "Fuchsia Support");
    const close = el("button", "fc-close", "\u00d7");
    close.type = "button";
    close.setAttribute("aria-label", "Close chat");
    header.append(title, close);

    const messages = el("div", "fc-messages");
    messages.setAttribute("role", "log");
    messages.setAttribute("aria-live", "polite");

    const form = el("form", "fc-form");
    const input = el("textarea", "fc-input");
    input.rows = 2;
    input.maxLength = MAX_CHARS;
    input.placeholder = "Ask about sizing, shipping, returns...";
    input.setAttribute("aria-label", "Your question");
    const send = el("button", "fc-send", "Send");
    send.type = "submit";
    const row = el("div", "fc-row");
    row.append(input, send);

    const footer = el("div", "fc-footer");
    const capNote = el("p", "fc-cap", CAP_MESSAGE);
    capNote.hidden = true;
    const counter = el("p", "fc-counter", `0/${MAX_CHARS}`);
    footer.append(capNote, counter);
    form.append(row, footer);

    panel.append(header, messages, form);
    // The admin page has a Chatbot tab, so the chat sits open inside it. Any other page gets the floating bubble.
    const chatTab = document.getElementById("chat-section");
    if (chatTab !== null) {
        panel.classList.add("fc-in-tab");
        panel.hidden = false;
        close.remove(); // nothing to close: the tab buttons show and hide it
        chatTab.append(panel);
    } else {
        document.body.append(panel, launcher);
    }

    // ---------- behaviour ----------
    function addMessage(who: "bot" | "me", text: string): HTMLElement {
        const bubble = el("div", `fc-msg fc-${who}`);
        appendWithLinks(bubble, text);
        messages.append(bubble);
        messages.scrollTop = messages.scrollHeight;
        return bubble;
    }

    function setOpen(open: boolean): void {
        panel.hidden = !open;
        launcher.setAttribute("aria-expanded", String(open));
        if (open) {
            input.focus();
        }
    }

    function updateCounter(): void {
        const length = input.value.length;
        counter.textContent = `${length}/${MAX_CHARS}`;
        const atCap = length >= MAX_CHARS;
        capNote.hidden = !atCap;
        counter.classList.toggle("fc-counter-full", atCap);
    }

    let waiting = false;

    async function ask(question: string): Promise<void> {
        waiting = true;
        send.disabled = true;
        const typing = addMessage("bot", "Typing\u2026");
        typing.classList.add("fc-typing");
        try {
            const response = await fetch(`${API_BASE}/api/ask`, {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ question }),
            });
            typing.remove();
            if (response.status === 400) {
                addMessage("bot", await response.text()); // e.g. too long or blank
            } else if (!response.ok) {
                addMessage("bot", ERROR_MESSAGE);
            } else {
                const reply = (await response.json()) as AskReply;
                addMessage("bot", reply.text);
            }
        } catch {
            typing.remove();
            addMessage("bot", ERROR_MESSAGE);
        } finally {
            waiting = false;
            send.disabled = false;
            input.focus();
        }
    }

    launcher.addEventListener("click", () => setOpen(panel.hidden !== false)); // hidden can also be "until-found"
    close.addEventListener("click", () => setOpen(false));
    input.addEventListener("input", updateCounter);

    // Enter sends, Shift+Enter makes a new line
    input.addEventListener("keydown", (event) => {
        if (event.key === "Enter" && !event.shiftKey) {
            event.preventDefault();
            form.requestSubmit();
        }
    });

    form.addEventListener("submit", (event) => {
        event.preventDefault();
        const question = input.value.trim();
        if (question === "" || waiting) {
            return;
        }
        addMessage("me", question);
        input.value = "";
        updateCounter();
        void ask(question);
    });

    addMessage("bot", "Hi! I'm Fuchsia's assistant. Ask me about sizing, shipping, returns or our shoes.");
}

// Only one widget, even if the script is included twice
if (!document.querySelector(".fc-panel")) {
    buildWidget();
}