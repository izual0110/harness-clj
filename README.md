# harness-clj

Clojure console app with a synchronous OpenAI-compatible LLM client.

Requires JDK 27 and [Clojure CLI](https://clojure.org/guides/install_clojure), or use `.devcontainer/`.

## Commands

```sh
clojure -M:run Ada     # Run
clojure -M:lint        # Lint src, test and dev with clj-kondo
clojure -M:test        # Test (no Ollama required)
clojure -M:build       # AOT-compile to target/classes
clojure -M:nrepl       # Start nREPL with CIDER middleware
clojure -M:outdated    # Check dependency updates
```

## Configuration

- LLM: `resources/harness.edn`. `:host` is the API base URL including its version path. Model parameters are under `:parameters`. Only non-streaming chat is supported.
- Local Ollama is the default. For Groq, replace the `:llm` section with:

```clojure
{:host "https://api.groq.com/openai/v1"
 :api-key-env "GROQ_API_KEY"
 :timeout-ms 120000
 :model "openai/gpt-oss-120b"
 :parameters {:temperature 0.2}}
```

Set `GROQ_API_KEY` in the environment before starting the application. Do not commit the key. Cloud providers receive prompts and tool results (including repository contents); use only with authorized data. Native Ollama `keep_alive` is no longer supported. `reasoning_effort` support depends on the provider and model.
- Logging: `resources/log4j2.xml`; console + `logs/harness-clj.log`.
- `harness-clj.*`: `DEBUG` (includes prompts); others: `INFO` (`LOG_LEVEL`).
