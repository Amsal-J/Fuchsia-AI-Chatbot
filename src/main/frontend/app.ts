// FuchsiaAI page (TypeScript source): the File Upload tab and the File Review tab
//
// This file is compiled to app.js by `mvn compile` (npm run build). Edit this file, never
// the generated app.js. The browser only runs the compiled JavaScript.
//
// Flow: click "Deposit File" -> OS file explorer opens (starting in Downloads where the
// browser allows it) -> each chosen file is listed in green -> each file is sent to the
// server one at a time -> the line stays green on success or turns red on failure.

// ---------- Integration point ----------
// Where the page sends files. Each file goes in its own request (matches the unary gRPC upload).
// Request:  POST UPLOAD_URL
//           Content-Type: application/octet-stream
//           X-File-Name: <file name, URI-encoded>
//           body = raw file bytes
// Response: any 2xx = uploaded. Anything else = failed; the response body text (if any)
//           is shown to the user as the reason, e.g. 409 "A file named 'x' already exists".
// Served and handled by fuchsia.WebServer, which forwards each file to the gRPC server.
const UPLOAD_URL = "/api/upload";

// Matches FileIngestionClient.MAX_FILE_BYTES (50 MB, enough for emails with photo attachments).
// Checked here so oversized files are rejected before they are sent.
const MAX_FILE_BYTES = 50 * 1024 * 1024;

// ---------- Types ----------

type MessageKind = "ok" | "error";

type UploadResult =
  | { ok: true }
  | { ok: false; reason: string };

// showOpenFilePicker isn't in TypeScript's built-in browser types (only Chrome and Edge
// have it), so describe the part this page uses. Optional because other browsers lack it.
interface OpenFilePickerOptions {
  startIn?: "desktop" | "documents" | "downloads" | "music" | "pictures" | "videos";
  multiple?: boolean;
}

interface Window {
  showOpenFilePicker?: (options?: OpenFilePickerOptions) => Promise<FileSystemFileHandle[]>;
}

// ---------- Page elements ----------

// Looks up an element and fails loudly if index.html and this file ever drift apart.
function requireElement<T extends HTMLElement>(id: string, type: new () => T): T {
  const element = document.getElementById(id);
  if (!(element instanceof type)) {
    throw new Error(`Missing #${id} (expected ${type.name}) in index.html`);
  }
  return element;
}

const depositButton = requireElement("deposit-button", HTMLButtonElement);
const fileInput = requireElement("file-input", HTMLInputElement);
const statusList = requireElement("status", HTMLUListElement);

// ---------- Choosing files ----------

// showOpenFilePicker is the only browser API that can ask the file explorer to start in
// Downloads. Chrome and Edge have it (on https or localhost). Firefox and Safari don't,
// so they use the hidden <input type="file">, which opens where the OS last left off.
depositButton.addEventListener("click", async () => {
  const showOpenFilePicker = window.showOpenFilePicker;
  if (showOpenFilePicker === undefined) {
    fileInput.click();
    return;
  }

  try {
    const handles = await showOpenFilePicker({
      startIn: "downloads",
      multiple: true
      // File type filters go here once valid types are decided (the "types" option).
    });
    const files = await Promise.all(handles.map((handle) => handle.getFile()));
    await depositFiles(files);
  } catch (err) {
    if (err instanceof DOMException && err.name === "AbortError") {
      return; // user closed the file explorer without choosing anything
    }
    const message = err instanceof Error ? err.message : String(err);
    showMessage("Could not open the file explorer: " + message, "error");
  }
});

fileInput.addEventListener("change", async () => {
  const files = Array.from(fileInput.files ?? []);
  fileInput.value = ""; // reset so choosing the same file again still fires "change"
  await depositFiles(files);
});

// ---------- Uploading ----------

// Lists every chosen file, then uploads them one after another.
async function depositFiles(files: File[]): Promise<void> {
  if (files.length === 0) {
    return;
  }

  statusList.replaceChildren(); // clear messages from the previous deposit
  depositButton.disabled = true;

  const lines = files.map((file) =>
    showMessage("Selected: " + file.name + " (" + formatSize(file.size) + ") - uploading...", "ok")
  );

  try {
    for (const [i, file] of files.entries()) {
      const line = lines[i];

      if (file.size > MAX_FILE_BYTES) {
        setMessage(line, file.name + " did not upload: file is too large (max 50 MB).", "error");
        continue;
      }

      const result = await uploadFile(file);
      if (result.ok) {
        setMessage(line, file.name + " uploaded successfully.", "ok");
      } else {
        setMessage(line, file.name + " did not upload: " + result.reason, "error");
      }
    }
  } finally {
    depositButton.disabled = false;
  }
}

// Sends one file to the server. This is the only function that talks to the backend.
async function uploadFile(file: File): Promise<UploadResult> {
  let response: Response;
  try {
    response = await fetch(UPLOAD_URL, {
      method: "POST",
      headers: {
        "Content-Type": "application/octet-stream",
        "X-File-Name": encodeURIComponent(file.name)
      },
      body: file
    });
  } catch {
    return { ok: false, reason: "could not reach the server." };
  }

  if (response.ok) {
    return { ok: true };
  }

  let reason = "";
  try {
    reason = (await response.text()).trim();
  } catch {
    // ignore, fall back to the status code below
  }
  if (reason === "") {
    reason = "server responded with status " + response.status + ".";
  }
  return { ok: false, reason };
}

// ---------- Helpers ----------

function showMessage(text: string, kind: MessageKind): HTMLLIElement {
  const line = document.createElement("li");
  setMessage(line, text, kind);
  statusList.appendChild(line);
  return line;
}

function setMessage(line: HTMLLIElement, text: string, kind: MessageKind): void {
  line.textContent = text; // textContent, never innerHTML: file names are untrusted
  line.className = kind === "ok" ? "status-ok" : "status-error";
}

function formatSize(bytes: number): string {
  if (bytes < 1024) return bytes + " B";
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + " KB";
  return (bytes / (1024 * 1024)).toFixed(1) + " MB";
}
// ======================================================================
// Tabs
// ======================================================================

type TabName = "upload" | "review" | "approved" | "chat";

// Each tab: its button, its section, and what to load when it opens
const tabs: Record<TabName, { button: HTMLButtonElement; section: HTMLElement; onOpen?: () => Promise<void> }> = {
  upload: {
    button: requireElement("tab-upload", HTMLButtonElement),
    section: requireElement("upload-section", HTMLElement)
  },
  review: {
    button: requireElement("tab-review", HTMLButtonElement),
    section: requireElement("review-section", HTMLElement),
    onOpen: () => loadReview()
  },
  approved: {
    button: requireElement("tab-approved", HTMLButtonElement),
    section: requireElement("approved-section", HTMLElement),
    onOpen: () => loadApproved()
  },
  chat: {
    button: requireElement("tab-chat", HTMLButtonElement),
    section: requireElement("chat-section", HTMLElement),
    // Puts the cursor in the chat box
    onOpen: async () => document.querySelector<HTMLTextAreaElement>(".fc-input")?.focus()
  }
};

function showTab(name: TabName): void {
  for (const [key, tab] of Object.entries(tabs) as [TabName, (typeof tabs)[TabName]][]) {
    const active = key === name;
    tab.section.hidden = !active;
    tab.button.classList.toggle("tab-active", active);
    if (active) {
      tab.button.setAttribute("aria-current", "page");
    } else {
      tab.button.removeAttribute("aria-current");
    }
  }
  void tabs[name].onOpen?.();
}

for (const name of Object.keys(tabs) as TabName[]) {
  tabs[name].button.addEventListener("click", () => showTab(name));
}

// ======================================================================
// File Review tab
// ======================================================================
// GET  /api/review                   -> JSON list of pending pairs
// POST /api/review/{entryId}/approve -> marks one pair processed
// POST /api/review/{entryId}/reject  -> deletes the whole email (all its pairs); re-upload after fixing the rules
// Served by fuchsia.WebServer, which forwards to the gRPC ReviewService (the only part that touches the database).

const REVIEW_URL = "/api/review";

interface PendingEntry {
  id: string;
  documentId: string;
  filename: string;
  question: string;
  answer: string;
}

const reviewList = requireElement("review-list", HTMLUListElement);
const reviewStatus = requireElement("review-status", HTMLParagraphElement);
const reviewRefresh = requireElement("review-refresh", HTMLButtonElement);

reviewRefresh.addEventListener("click", () => void loadReview());

async function loadReview(): Promise<void> {
  reviewRefresh.disabled = true;
  setReviewStatus("Loading...", "ok");
  try {
    const response = await fetch(REVIEW_URL);
    if (!response.ok) {
      setReviewStatus("Could not load pending pairs: " + await reasonFrom(response), "error");
      return;
    }
    const entries = (await response.json()) as PendingEntry[];
    reviewList.replaceChildren(...entries.map((entry) => renderEntry(entry, true)));
    setReviewStatus(entries.length === 0
      ? "Nothing to review. New emails show up here after they're split (about a minute after upload)."
      : entries.length + " pair(s) waiting for review.", "ok");
  } catch {
    setReviewStatus("Could not reach the server.", "error");
  } finally {
    reviewRefresh.disabled = false;
  }
}

// withButtons = false for the Approved tab, which adds its own delete button (renderApproved)
function renderEntry(entry: PendingEntry, withButtons: boolean): HTMLLIElement {
  const card = document.createElement("li");
  card.className = "review-card";
  card.dataset.documentId = entry.documentId;

  const source = document.createElement("p");
  source.className = "review-source";
  source.textContent = entry.filename;   // textContent everywhere: this text came from customer emails

  card.append(source, block("Question", entry.question), block("Answer", entry.answer));

  if (!withButtons) {
    return card;
  }

  const actions = document.createElement("div");
  actions.className = "review-actions";
  const approve = button("Approve", "review-approve");
  const reject = button("Reject email", "review-reject");
  const message = document.createElement("span");
  message.className = "review-card-message";
  actions.append(approve, reject, message);
  card.append(actions);

  approve.addEventListener("click", () => act(entry, "approve", card, [approve, reject], message));
  reject.addEventListener("click", () => {
    if (window.confirm("Reject removes the whole email \"" + entry.filename + "\" and every pair from it. "
      + "Re-upload it once the rules are fixed. Continue?")) {
      void act(entry, "reject", card, [approve, reject], message);
    }
  });
  return card;
}

async function act(entry: PendingEntry, action: "approve" | "reject", card: HTMLLIElement,
  buttons: HTMLButtonElement[], message: HTMLSpanElement): Promise<void> {
  buttons.forEach((b) => (b.disabled = true));
  try {
    const response = await fetch(REVIEW_URL + "/" + encodeURIComponent(entry.id) + "/" + action, { method: "POST" });
    if (!response.ok) {
      message.textContent = await reasonFrom(response);
      message.className = "review-card-message status-error";
      buttons.forEach((b) => (b.disabled = false));
      return;
    }
    if (action === "approve") {
      card.remove();
    } else {
      // The whole email is gone, so every card from it goes too
      reviewList.querySelectorAll<HTMLLIElement>("li.review-card").forEach((other) => {
        if (other.dataset.documentId === entry.documentId) other.remove();
      });
    }
    const left = reviewList.children.length;
    setReviewStatus((action === "approve" ? "Approved. " : "Email rejected. ")
      + (left === 0 ? "Nothing left to review." : left + " pair(s) left."), "ok");
  } catch {
    message.textContent = "Could not reach the server.";
    message.className = "review-card-message status-error";
    buttons.forEach((b) => (b.disabled = false));
  }
}

function block(label: string, text: string): HTMLDivElement {
  const wrapper = document.createElement("div");
  wrapper.className = "review-block";
  const heading = document.createElement("p");
  heading.className = "review-label";
  heading.textContent = label;
  const body = document.createElement("p");
  body.className = "review-text";
  body.textContent = text;
  wrapper.append(heading, body);
  return wrapper;
}

function button(text: string, className: string): HTMLButtonElement {
  const b = document.createElement("button");
  b.type = "button";
  b.className = className;
  b.textContent = text;
  return b;
}

function setReviewStatus(text: string, kind: MessageKind): void {
  reviewStatus.textContent = text;
  reviewStatus.className = "review-status " + (kind === "ok" ? "status-ok" : "status-error");
}

async function reasonFrom(response: Response): Promise<string> {
  let reason = "";
  try {
    reason = (await response.text()).trim();
  } catch {
    // fall back to the status code below
  }
  return reason === "" ? "server responded with status " + response.status + "." : reason;
}

// ======================================================================
// Approved tab
// ======================================================================
// GET  /api/approved                  -> JSON list of approved pairs, same shape as /api/review
// POST /api/approved/{entryId}/delete -> deletes the pair and its embedding

const APPROVED_URL = "/api/approved";

const approvedList = requireElement("approved-list", HTMLUListElement);
const approvedStatus = requireElement("approved-status", HTMLParagraphElement);
const approvedRefresh = requireElement("approved-refresh", HTMLButtonElement);

approvedRefresh.addEventListener("click", () => void loadApproved());

async function loadApproved(): Promise<void> {
  approvedRefresh.disabled = true;
  setStatus(approvedStatus, "Loading...", "ok");
  try {
    const response = await fetch(APPROVED_URL);
    if (!response.ok) {
      setStatus(approvedStatus, "Could not load approved pairs: " + await reasonFrom(response), "error");
      return;
    }
    const entries = (await response.json()) as PendingEntry[];
    approvedList.replaceChildren(...entries.map(renderApproved));
    setStatus(approvedStatus, entries.length === 0
      ? "No approved pairs yet. Approve some in the File Review tab."
      : entries.length + " approved pair(s).", "ok");
  } catch {
    setStatus(approvedStatus, "Could not reach the server.", "error");
  } finally {
    approvedRefresh.disabled = false;
  }
}

// A read-only card plus a delete button
function renderApproved(entry: PendingEntry): HTMLLIElement {
  const card = renderEntry(entry, false);
  const actions = document.createElement("div");
  actions.className = "review-actions";
  const remove = button("Delete pair", "review-reject");
  const message = document.createElement("span");
  message.className = "review-card-message";
  actions.append(remove, message);
  card.append(actions);

  remove.addEventListener("click", () => {
    if (window.confirm("Delete this pair? The chatbot will stop using it. "
      + "To get it back, re-upload the email and approve it again.")) {
      void deleteApproved(entry, card, remove, message);
    }
  });
  return card;
}

async function deleteApproved(entry: PendingEntry, card: HTMLLIElement,
  remove: HTMLButtonElement, message: HTMLSpanElement): Promise<void> {
  remove.disabled = true; // no double clicks
  try {
    const response = await fetch(APPROVED_URL + "/" + encodeURIComponent(entry.id) + "/delete", { method: "POST" });
    if (response.ok) {
      card.remove();
      setStatus(approvedStatus, "Pair deleted. " + approvedList.children.length + " approved pair(s) left.", "ok");
      return;
    }
    message.textContent = await reasonFrom(response);
  } catch {
    message.textContent = "Could not reach the server.";
  }
  message.className = "review-card-message status-error";
  remove.disabled = false;
}

function setStatus(element: HTMLParagraphElement, text: string, kind: MessageKind): void {
  element.textContent = text;
  element.className = "review-status " + (kind === "ok" ? "status-ok" : "status-error");
}