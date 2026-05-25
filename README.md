# pdf-mcp

A small **Model Context Protocol** server that exposes one or more PDFs as a semantically searchable knowledge base. Built with **Spring AI 1.1** on **Spring Boot 3.5 / Java 25**, it runs fully offline: PDFs are parsed, chunked, and embedded locally with a Transformers/ONNX model, then stored in an in-memory vector store with JSON file persistence.

The server speaks MCP over **Streamable-HTTP** (single endpoint, `POST /mcp`) and is meant to run as one long-lived process shared by every [Claude Code](https://claude.com/claude-code) session — no per-session JVM, no duplicated in-memory copies.

---

## What it gives you

One MCP tool:

| Tool | Arguments | Returns |
|---|---|---|
| `search_knowledge_base` | `query` (string), `topK` (optional int, 1–20, default 5) | List of `{source, page, text}` snippets ranked by semantic similarity |

---

## Quick start

### 1. Prerequisites

- **JDK 25** (or any JDK 17+). Spring AI 1.1.x is tested against Java 17–25.
- **Maven 3.9+**.
- A PDF to ingest (drop it into `./pdfs/` — that folder is in `.gitignore`, so your files stay local).

### 2. Build

> ⚠️ Always pass `-s settings.xml`. It pins the local Maven repo to `./.m2-local/` so this project does not share state with the system-wide `~/.m2/settings.xml`.

```bash
export JAVA_HOME=/path/to/your/jdk
export PATH="$JAVA_HOME/bin:$PATH"

mvn -s settings.xml -DskipTests package
```

Produces `target/pdf-mcp-0.1.0.jar` (a Spring Boot fat jar, ~150 MB — it bundles the ONNX runtime).

### 3. Drop your PDF(s) in `./pdfs/`

```bash
cp ~/Downloads/my-spec.pdf ./pdfs/
```

### 4. Run

From the project root:

```bash
PDF_MCP_HOME="$(pwd)"
java -Xmx4g --enable-native-access=ALL-UNNAMED \
     -jar  "$PDF_MCP_HOME/target/pdf-mcp-0.1.0.jar" \
     --pdfmcp.pdf-dir="$PDF_MCP_HOME/pdfs" \
     --pdfmcp.persistence-file="$PDF_MCP_HOME/vector-store.json"
```

Pass absolute paths so the server does not depend on whatever working directory it inherits. Override the port with `--server.port=9090` or the `PDFMCP_PORT` env var.

The first run will:

1. Download the embedding model (`sentence-transformers/all-MiniLM-L6-v2`, ~80 MB) to your temp dir.
2. Read each PDF, split into chunks, and embed in page-batches.
3. Persist the result to `vector-store.json`.
4. Stand up Tomcat on `:8080` and start serving `POST /mcp`.

Subsequent runs load `vector-store.json` and skip ingestion entirely (~1 s for a 100 MB store).

Application logs go to `./logs/pdf-mcp.log` via `logback-spring.xml`. Quick smoke test:

```bash
curl -s -X POST http://localhost:8080/mcp \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{},"clientInfo":{"name":"probe","version":"1.0"}}}'
```

You should see a JSON response with `serverInfo.name = pdf-mcp`.

### 5. Plug it into Claude Code

Register the HTTP URL with the `http` transport — once, scoped to your user so every project sees it:

```bash
claude mcp add --transport http pdf-mcp http://localhost:8080/mcp -s user
```

If you previously registered the old stdio version, drop it first:

```bash
claude mcp remove pdf-mcp -s project    # or -s user, wherever it was
```

Now every Claude Code session in every project talks to the same JVM — one ingest, one in-memory copy, sub-second `search_knowledge_base` calls. Ask things like *"What does the spec say about retry semantics? Use search_knowledge_base."* and the model will call the tool and answer from the returned snippets.

#### `mcp.json` form for other clients

`claude mcp add` just writes a JSON entry under the hood; the same shape works for any MCP-aware client that reads an `mcp.json` / `mcpServers` config — no auth or special headers required:

```json
{
  "mcpServers": {
    "pdf-mcp": {
      "type": "http",
      "url": "http://localhost:8080/mcp"
    }
  }
}
```

Drop that block into the appropriate file for your client:

| Client | Config file |
|---|---|
| Claude Code (project scope) | `.mcp.json` at the repo root — commit it if the whole team should auto-pick it up |
| Claude Code (user scope) | `~/.claude.json` (or just use the CLI command above) |
| Claude Desktop (macOS) | `~/Library/Application Support/Claude/claude_desktop_config.json` |
| Claude Desktop (Windows) | `%APPDATA%\Claude\claude_desktop_config.json` |
| Cursor | `~/.cursor/mcp.json` (global) or `.cursor/mcp.json` (per project) |
| Other MCP-aware clients | look for their equivalent `mcpServers` / `servers` block |

Restart the client after editing the file. If you ever serve the JVM from a different host, change `localhost` to that host's name — and put something authenticated in front of it; see "Limitations" below, the endpoint trusts every caller.

---

## Configuration

Defaults live in `src/main/resources/application.properties` and can be overridden via env vars (`PDFMCP_PDF_DIR=...`) or CLI flags (`--pdfmcp.pdf-dir=...`).

| Property | Default | Purpose |
|---|---|---|
| `pdfmcp.pdf-dir` | `./pdfs` | Folder scanned at startup for `*.pdf` |
| `pdfmcp.persistence-file` | `./vector-store.json` | Where the vector store is saved/loaded |
| `pdfmcp.force-reindex` | `false` | If true, ignore the persistence file and rebuild |
| `pdfmcp.pages-per-batch` | `100` | Pages embedded per batch (smaller = less memory, more progress logs) |
| `server.port` | `8080` (env: `PDFMCP_PORT`) | HTTP port Tomcat binds; the MCP endpoint is `POST /mcp` on this port |
| `spring.ai.mcp.server.protocol` | `STREAMABLE` | Transport protocol. Other valid values: `SSE`, `STATELESS` |

To re-ingest after changing the PDF set: stop the server, `rm vector-store.json`, restart.

---

## Architecture

```
   ┌──────────────────────────┐        ┌──────────────────────────┐
   │ Claude Code session A    │        │ Claude Code session B    │
   │ ~/projects/project-a     │        │ ~/projects/project-b     │
   └──────────┬───────────────┘        └──────────────┬───────────┘
              │  HTTP POST /mcp                       │  HTTP POST /mcp
              │  (Streamable-HTTP JSON-RPC)           │
              └─────────────────┬─────────────────────┘
                                ▼
              ┌────────────────────────────────────┐
              │   pdf-mcp HTTP service  (:8080)    │
              │   spring-ai-starter-mcp-server-    │
              │           webmvc                   │
              └────────────────┬───────────────────┘
                               │ @Tool callbacks
                               ▼
              ┌────────────────────────────┐    ┌────────────────────┐
              │  KnowledgeBaseTools        │───▶│   VectorStore      │
              │  (search_knowledge_base)   │    │  (SimpleVectorStore│
              └────────────────────────────┘    │   + JSON file)     │
                                                └────────┬───────────┘
                                                         │
                                                ┌────────▼───────────┐
                                                │ Transformers /     │
                                                │ ONNX embeddings    │
                                                │ (all-MiniLM-L6-v2) │
                                                └────────────────────┘
                                                         ▲
                                                         │ ingestion (once)
                                                ┌────────┴───────────┐
                                                │ PdfIngestionService│
                                                │ PagePdfDocumentRdr │
                                                │ TokenTextSplitter  │
                                                └────────────────────┘
                                                         ▲
                                                         │ on startup
                                                         │
                                                    ./pdfs/*.pdf
```

Five source files under `src/main/java/pro/xpst/pdfmcp/`:

- `PdfMcpApplication` — Spring Boot entry point.
- `VectorStoreConfig` — `SimpleVectorStore` bean.
- `PdfIngestionService` — loads `vector-store.json`, or scans `./pdfs/`, parses, batch-embeds, and persists.
- `KnowledgeBaseTools` — the `@Tool` method exposed over MCP.
- `ToolsConfig` — registers the tool callbacks with the MCP server.

---

## Limitations

- **Scanned PDFs are not OCR'd.** `PagePdfDocumentReader` extracts text via PDFBox only — image-only pages produce empty chunks and will silently miss content. Add an OCR step (e.g. Tesseract) if you need it.
- **SimpleVectorStore is not for production.** It's fully in-memory and persisted as one JSON file. Fine for a single-tenant local knowledge base; for shared/large-scale use, swap in PgVector, Qdrant, Redis, etc. (all available via Spring AI starters).
- **First-run cost.** Embedding a multi-thousand-page PDF on CPU takes several minutes. Tail `logs/pdf-mcp.log` to watch progress.
- **Heap.** Always pass `-Xmx4g` (or more for very large corpora). The vector store and the persisted JSON file are fully materialised in memory.
- **Native access flag.** Pass `--enable-native-access=ALL-UNNAMED` to silence the JDK 22+ "restricted method" warning emitted when DJL/JNA loads the ONNX native library. JDK 26+ will turn that warning into a hard failure.
- **No auth on the HTTP endpoint.** The server binds `0.0.0.0:8080` and trusts every caller. Fine on a single workstation; not safe to expose on a network without putting something authenticated in front of it.

---

## Layout

```
pdf-mcp/
├── README.md                          # this file
├── LICENSE                            # GNU GPL v3
├── .gitignore                         # excludes target/, .m2-local/, logs/, vector-store.json, pdfs/*.pdf, .claude/, CLAUDE.md
├── .gitattributes
├── pom.xml                            # Spring Boot 3.5.14 + Spring AI 1.1.7
├── settings.xml                       # project-local Maven settings (use with -s)
├── pdfs/
│   └── .gitkeep                       # PDFs you drop here stay local (gitignored)
└── src/main/
    ├── java/pro/xpst/pdfmcp/          # 5 classes — see Architecture
    │   ├── PdfMcpApplication.java
    │   ├── VectorStoreConfig.java
    │   ├── PdfIngestionService.java
    │   ├── KnowledgeBaseTools.java
    │   └── ToolsConfig.java
    └── resources/
        ├── application.properties
        └── logback-spring.xml         # file-only appender; no ConsoleAppender
```

Not in the repo, generated at runtime: `target/` (build), `.m2-local/` (Maven repo), `logs/`, `vector-store.json`.

---

## License

Licensed under the [GNU General Public License v3.0](LICENSE). Modifications and forks must remain under the same license; see `LICENSE` for the full terms.
