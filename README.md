# Fuchsia AI Chatbot
 
Turns answered customer emails into reviewed question/answer pairs, then uses them to answer new customer questions. Built with Temporal workflows, gRPC, PostgreSQL (pgvector) and a swappable AI provider.
Containerized using Docker and through VSCode's Dev Container Extension.
 
## Architecture
 
```
browser ──HTTP :8080──▶ web server ──gRPC :50051──▶ gRPC server ──▶ folder1 ──Temporal sync──▶ PostgreSQL (documents)
                         test client ──gRPC :50051──┘
```
 
```
documents ──workflow 2: split──▶ qa_entries ──reviewer approves──▶ workflow 3: embed (AI provider) ──▶ qa_embeddings
```
 
```
Chatbot tab ──POST /api/ask──▶ web server ──▶ workflow 4: find similar pairs in qa_embeddings ──▶ AI provider writes the reply
                                                          └── nothing close enough ──▶ support form link
```
 
- **Web UI** (`fuchsia.WebServer`): serves the admin page at http://localhost:8080. Browsers can't speak to the gRPC server or Temporal directly, so this server translates between them. It never touches the database itself. The page files live in `src/main/resources/static/`, and the page has four tabs:
  - **File Upload**: sends files to the gRPC server with the same `UploadFile` call the test client uses.
  - **File Review**: approve a question/answer pair, or reject it, which deletes the whole email, every pair from it and their embeddings.
  - **Approved**: the pairs already approved. **Delete pair** removes one and its embedding, so the chatbot stops using it. To get it back, re-upload the email and approve it again.
  - **Chatbot**: ask questions the way a customer would. Each one goes to `POST /api/ask`, which runs workflow 4. The chat is cleared when the page reloads.
- **gRPC server** (`fuchsia.FileIngestionServer`): accepts file uploads and writes them to `folder1`, tagging each name with its upload time in UTC (`report.pdf` → `report_20261207T214012345.pdf`) so re-uploads of the same name are kept as separate files. Rejects invalid filenames (path separators, leading `.`, over 236 characters), empty files, and files over 50 MB.
- **Temporal worker** (`fuchsia.IngestionWorker`): polls `folder1` every 60s and stores new files in the `documents` table.
- **Test client** (`fuchsia.FileIngestionClient`): uploads files to the gRPC server. Will be replaced by the email inbox in a later phase.
- **Splitting worker** (`fuchsia.SplittingWorker`): every 60s claims up to 10 unscanned documents, splits each email into question/answer pairs with customer details removed, and stores them in `qa_entries` for review.
- **Embedding worker** (`fuchsia.EmbeddingWorker`): every 60s finds up to 10 approved pairs that aren't embedded yet, turns them into vectors with the configured AI provider (1536 numbers per pair, question and answer embedded together) in one request, and stores them in `qa_embeddings` (pgvector). Nothing is flagged, so a batch that fails is simply found again on the next poll. The provider is chosen in one place (`EmbeddingClients`), so changing provider or model doesn't touch the workflow. Its key comes from `.env.ai` (see below); each call's token usage is logged and a daily token cap stops it if something goes wrong.
- **Answer worker** (`fuchsia.AnswerWorker`): answers one customer question at a time. It embeds the question, finds up to 5 approved pairs that are at least 0.6 similar, and has the AI provider write a reply using only those pairs. If nothing is close enough, the pairs don't cover the question or anything fails, the customer gets the support form link instead of a guess. Questions are limited to 300 characters and personal details are removed before anything is stored or sent to the AI provider.
 
The gRPC server and the Temporal sync are independent: they only share `folder1`. Either can run without the other.
 
The page's scripts are written in TypeScript: edit `src/main/frontend/app.ts` (the tabs) or `src/main/frontend/chat.ts` (the chat). `mvn compile` turns them into `app.js` and `chat.js` automatically (the first build downloads Node into `target/node`, so it takes a bit longer).
 
The chat can also run on another website: a page that loads `chat.css` and `chat.js` gets a floating chat bubble instead of a tab. That page's address has to be in `CHAT_ALLOWED_ORIGINS` (in `Shared.java`), and its script tag needs `data-api` set to this server's address.
 
The .env file requires creation and population with the info you choose to use for the database. Currently formed locally, use .env.example as a template for the .env file. Populate the password using `openssl rand -base64 24`.
 
### Setting up the AI provider key
 
The AI provider's key lives in its own file, `.env.ai`, so only the embedding and answer workers ever see it. Copy the template and paste the key in:
```bash
cp .env.ai.example .env.ai
```
`.env.ai` is gitignored and dockerignored: never commit it, and never paste the key into an issue, a PR or a chat. Which provider and models are used is set in the config file, not in code.
 
To see how many tokens have been used:
```sql
SELECT sum(tokens) AS tokens, count(*) AS calls FROM embedding_usage;  -- embedding approved pairs
SELECT sum(tokens) AS tokens, count(*) AS calls FROM answer_usage;     -- answering questions
```
 
## Choosing the AI provider and model
 
Which providers and models are used is set in `src/main/resources/ai.properties` (no secrets in it):
```properties
embedding.provider=gemini
embedding.model=gemini-embedding-2
generation.provider=gemini
generation.model=gemini-3.5-flash-lite
api-key.variable=AI_API_KEY
```
To switch provider or model, change those lines and rebuild: no code changes, as long as the provider has a client (`EmbeddingClients` and `GenerationClients` list them). The vector size isn't a setting: every provider is asked for 1536 numbers to match the `qa_embeddings` column. Changing the embedding model means old and new vectors can't be compared, so empty `qa_embeddings` afterwards; workflow 3 re-embeds every approved pair still in `qa_entries`. Changing the generation model needs no cleanup.
 
## Quick start **WITH** Docker Locally
 
Requires only [Docker Desktop](https://www.docker.com/products/docker-desktop/).
 
```bash
git clone https://github.com/Amsal-J/fuchsia-ai-chatbot.git
cd fuchsia-ai-chatbot
cp .env.example .env         # then fill in the database password
cp .env.ai.example .env.ai   # then paste in the AI provider key
docker compose up --build
```
 
- Drop files into `folder1/`. They're stored in the `documents (filename, content, size_bytes, sha256, content_type)` table on the next poll (every 60s), then removed from `folder1/`.
- Every 60s it claims up to 10 unscanned documents, splits each into question/answer pairs and stores them in `qa_entries` as unprocessed. Duplicate pairs (same fingerprint) are skipped.
- Every 60s it embeds up to 10 approved pairs into `qa_embeddings`. Pairs already embedded (same fingerprint) are skipped, and the splitter never sends an already-embedded pair back to review. Each provider call's token usage is logged in `embedding_usage`; embedding pauses if the last 24 hours pass `EMBEDDING_TOKENS_PER_DAY` (in `Shared.java`).
- The Chatbot tab answers from the pairs in `qa_embeddings`, so approve a few pairs and wait about a minute before trying it. Token usage is logged in `answer_usage`, with its own daily cap, `ANSWER_TOKENS_PER_DAY`.
- Temporal Web UI: http://localhost:8233
- Web UI, including the Chatbot tab: http://localhost:8080 (starts automatically with `docker compose up`)
- gRPC server: `localhost:50051` (starts automatically with `docker compose up`)
- Stop everything: `Ctrl+C`, then `docker compose down`
 
### Sending files through gRPC (Docker)
 
With `docker compose up` running, in a second terminal:
 
```bash
mkdir -p outbox
echo "some text" > outbox/FILENAME.txt
docker compose run --rm client /outbox/some-file.pdf
```
 
- Put files you want to send in `outbox/`, then pass their path as `/outbox/<filename>`.
- The client prints `OK` or `FAIL` with the reason for each file. You can pass several files at once.
- Uploaded files land in `folder1/`, then the Temporal sync stores them in the `documents (filename, content, size_bytes, sha256, content_type)` table on the next poll.
 
## Quick start **WITHOUT** Docker Locally
 
Requires Java 21, Maven, the Temporal CLI and a Postgres database. Each long-running command needs its own terminal window.
 
Download links for the required programs to run locally:
- **Java 21**: [Eclipse Temurin 21](https://adoptium.net/temurin/releases/?version=21) (or [Oracle JDK 21](https://www.oracle.com/java/technologies/downloads/#java21))
- **Maven**: [Download](https://maven.apache.org/download.cgi) · [Install guide](https://maven.apache.org/install.html)
- **Temporal CLI**: [Install guide](https://docs.temporal.io/cli/setup-cli) (macOS: `brew install temporal`)
 
Running the project locally (this covers uploads; for the other workers, use the commands in [Develop in a container](#develop-in-a-container-vs-code)):
 
1. `docker compose up -d postgres` to start the database (or use your own Postgres 18 with pgvector)
2. `temporal server start-dev --db-filename ~/temporal.db` to start the server, will continue indefinitely
3. `set -a; source .env; set +a` to load the database settings. Run this in every terminal that starts a worker or the gRPC server
4. `mvn compile exec:java -Dexec.mainClass="fuchsia.IngestionWorker"` to start the worker, will continue indefinitely
5. `mvn compile exec:java -Dexec.mainClass="fuchsia.IngestionStarter"` to start the workflow, will stop once workflow has started
 
To stop the execution of program being run locally:
1. `Ctrl+C` the worker tab.
2. Run the command `temporal workflow terminate --workflow-id fuchsia-ingestion --reason "stopping sync"` to stop the workflow.
3. Then you may close down the Temporal Server by pressing `Ctrl+C` on that terminal window.
4. If running, `Ctrl+C` the gRPC server tab.
 
### Sending files through the web UI (locally)
 
Uses two more terminal windows:
 
1. `mvn compile exec:java -Dexec.mainClass="fuchsia.FileIngestionServer"` to start the gRPC server on port 50051, will continue indefinitely
2. `mvn compile exec:java -Dexec.mainClass="fuchsia.WebServer"` to start the web UI, will continue indefinitely
3. Open http://localhost:8080 and click **Deposit File**. In Chrome or Edge the file explorer opens in Downloads.
 
The web UI needs the gRPC server running; without it, uploads show "the upload service is not running right now." in red.
 
### Sending files through gRPC (locally)
 
With the gRPC server running, in another terminal:
 
1. `mvn -q compile exec:java -Dexec.mainClass="fuchsia.FileIngestionClient" -Dexec.args="/path/to/file.txt"` to upload a file, will stop once the upload is done
 
Pass several files in `-Dexec.args` separated by spaces to upload them all at once. The gRPC server works on its own: files land in `folder1/` even if the Temporal worker isn't running, and get synced once it is.
 
During local development, `docker compose up -d postgres` can be used to start just the database and to connect to the database you can use `docker compose exec postgres psql -U <your user> -d <your db> -c "SELECT version();"` where the "your user" and "your db" can be filled in using the credentials from your .env file.
 
## Develop in a container (VS Code)
 
Requires [Docker Desktop](https://www.docker.com/products/docker-desktop/), [VS Code](https://code.visualstudio.com/), and the [Dev Containers extension](https://marketplace.visualstudio.com/items?itemName=ms-vscode-remote.remote-containers).
 
1. Clone the repo and open the folder in VS Code
2. Click **Reopen in Container** when prompted (or Cmd/Ctrl+Shift+P → **Dev Containers: Reopen in Container**)
3. Wait for the first build (a few minutes; later opens take seconds)
 
The container includes JDK 21, Maven, the Temporal CLI, a postgreSQL command-line client and the Java extensions, with a Temporal server running alongside it. From the VS Code terminal:
 
```bash
mvn test
mvn compile exec:java -Dexec.mainClass="fuchsia.IngestionWorker"
mvn compile exec:java -Dexec.mainClass="fuchsia.IngestionStarter"
mvn compile exec:java -Dexec.mainClass="fuchsia.SplittingWorker"
mvn compile exec:java -Dexec.mainClass="fuchsia.SplittingStarter"
mvn compile exec:java -Dexec.mainClass="fuchsia.EmbeddingStarter"
```
The embedding and answer workers read the AI provider's key from `.env.ai`, so load it in each of their terminals first:
```bash
set -a; source .env.ai; set +a
mvn compile exec:java -Dexec.mainClass="fuchsia.EmbeddingWorker"
```
```bash
set -a; source .env.ai; set +a
mvn compile exec:java -Dexec.mainClass="fuchsia.AnswerWorker"
```
The answer worker has no starter to run first: each question starts its own workflow. To ask one from the terminal instead of the Chatbot tab:
```bash
mvn -q compile exec:java -Dexec.mainClass="fuchsia.AnswerStarter" -Dexec.args="do you ship to Canada?"
```
To check the configured provider on its own (one tiny request each, no database or Temporal needed):
```bash
set -a; source .env.ai; set +a
mvn -q compile exec:java -Dexec.mainClass="fuchsia.EmbeddingCheck"
mvn -q compile exec:java -Dexec.mainClass="fuchsia.GenerationCheck"
```
With the provider set to `none`, both report `ProviderNotConfigured`.
 
To run the gRPC server and the web UI from the dev container (separate terminals):
 
```bash
mvn compile exec:java -Dexec.mainClass="fuchsia.FileIngestionServer"
mvn compile exec:java -Dexec.mainClass="fuchsia.WebServer"
```
 
Then open http://localhost:8080 on your machine. The Chatbot tab also needs `AnswerWorker` running. To send a file with the test client instead:
 
```bash
mvn -q compile exec:java -Dexec.mainClass="fuchsia.FileIngestionClient" -Dexec.args="/path/to/file.txt"
```
 
Within the dev container, the postgres database will start automatically and can be accessed using the following terminal command line
```bash
psql -h postgres -U <your user> -d <your db>
```
where "your user" and "your db" is going to be filled in with your .env variables. In the dev container you will enter this line and be prompted to enter your password. Once in you can run postgreSQL commands downloaded during the construction of the dev container. "\q" can be used to exit the psql command line client.
 
- Temporal UI: http://localhost:8233
- Web UI: port 8080 is forwarded, so http://localhost:8080 works in your normal browser
- gRPC server: port 50051 is forwarded, so clients on your machine can also reach it at `localhost:50051`
- Don't run this and `docker compose up` at the same time (both use ports 7233/8233)
- The gRPC server also can't run in both at once (both use port 50051)
 
Run the worker and starter in separate terminals (use the split-terminal button in VS Code's terminal panel).
 
To terminate the workflows use (only the ones you started; the answering workflow ends by itself after each question):
```bash
temporal workflow terminate --workflow-id fuchsia-ingestion --reason "testing complete"
temporal workflow terminate --workflow-id fuchsia-splitter --reason "testing complete"
temporal workflow terminate --workflow-id fuchsia-embedder --reason "testing complete"
```
 
If you build while VS Code is also rebuilding, a run can fail with `NoClassDefFoundError` or Flyway saying "no migration could be resolved": both tools are writing to `target/` at once. Wait for VS Code's Java status to finish building, then run again.
 
To exit: click the `><` button in the bottom-left → **Reopen Folder Locally**. This also stops the containers.
 
### Switching between the dev container and your own machine
 
The dev container runs Linux, so it needs its own copies of Node and TypeScript (the ones installed on macOS/Windows won't run there, and vice versa). Whenever you switch between the dev container and building on your own machine, run this first:
 
```bash
rm -rf target/node src/main/frontend/node_modules && mvn test
```
 
This removes only the OS-specific files. The next build downloads the right versions automatically.
 
**Don't use `mvn clean` (`mvn clean compile`, `mvn clean test`) while VS Code has the project open.** VS Code's Java extension rebuilds `target/` at the same time Maven does, which can make `mvn clean` fail or make tests fail at random (e.g. `WebServerTest` returning 404 for the page). Plain `mvn compile` / `mvn test` is enough. If you really need a clean build, quit VS Code first and run it from a regular terminal.
 
## Tests
 
Run `mvn test` from the dev container terminal, or locally if you have Java 21 and Maven installed. Tests also run automatically on every pull request via GitHub Actions.
 
The suite (416 tests) covers:
- **Temporal activities**: scanning `folder1`, storing files in the database, skipping hidden files and duplicates
- **Temporal workflow**: polling interval, retries, failure recovery, continue-as-new (uses Temporal's time-skipping test server)
- **Filename validation**: allowed names, boundaries, path traversal attempts
- **gRPC service**: uploads, rejections, concurrent uploads, disk failures (uses an in-process gRPC server)
- **gRPC server**: start/stop, port handling, the 50 MB message limit
- **gRPC client**: success and failure results, client-side size check
- **Handoff**: files uploaded via gRPC are found and stored by the Temporal sync
- **Web server**: serving the page and its four tabs, forwarding uploads to gRPC, and turning gRPC errors (duplicate, invalid name, empty, too large, server down) into HTTP errors the page shows in red
- **Review**: listing pending and approved pairs, approving one pair, rejecting a whole email, deleting an approved pair, removing embeddings along with their pairs, and the web endpoints in front of them
- **Chat endpoint**: `/api/ask` replies, refused questions (blank, too long, broken), the support form when the workflow fails, and which pages may call it
- **Answering**: finding the closest pairs above the similarity cutoff, the rules given to the model, falling back to the support form, usage and the daily token cap; the answering workflow's retries and failure handling. A fake model stands in for the AI provider
- **Database**: the tables and every rule in them (DatabaseTest), against a throwaway Postgres started by Testcontainers. Docker must be running.
- **Splitting**: claiming documents without handing one out twice, storing pairs, skipping duplicates and already-embedded pairs, unparseable files, all-or-nothing inserts; the splitting workflow's polling and failure handling
- **Embedding**: finding approved pairs that aren't embedded, one client call per batch, using the stored fingerprint, skipping deleted entries, rejecting a wrong number or size of vectors without retries, all-or-nothing inserts, the usage log and daily token cap; the embedding workflow's polling, retries and self-healing on the next poll. A fake client stands in for the AI provider, so tests never need an API key
- **AI provider rules**: which provider failures are retried (rate limits, server errors, network) and which aren't (wrong key, quota used up, bad requests, broken responses), shared by every provider; and that with no provider configured, embedding fails clearly without retries