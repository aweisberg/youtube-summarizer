# Video summaries: rules for every agent

A single-user YouTube summarizer that faces the public internet from a home machine. One Java 25 program,
a page for Safari, run in a container with the Claude login outside it. `README.md` says what it does
and how it is defended; read its Security section before changing anything.

## Security rules (never break these)
- No new dependency, in Java or in the page, without the user's approval. Everything in `pom.xml` runs
  inside an internet-facing process. The two there are Jackson and Lucene.
- No native code in the process. The embedding model is run by `Bert.java`, in Java; a model is fetched
  only by `scripts/fetch-model`, at a fixed revision and checked against checksums.
- Nothing from a request, from YouTube or from Claude reaches a file name or a command line except as an
  id whose shape has been checked (`VideoId.valid`, `Library.summaryId`) or a value from a fixed list.
- Programs are started from argument lists (`Proc`), never through a shell, with only the environment
  given in the code.
- The Claude login is never in the container. It is held by `ClaudeRunner`, on the host, which listens
  to nothing and connects to the summarizer. What the runner accepts stays a model name, an effort and
  a prompt, each checked there, read by Jackson into a plain tree; what it sends back stays text. It
  never takes a flag, a path, a file name or instructions for Claude from the summarizer.
- A refusal (`stop_reason` `refusal`) is not an error and not an answer: what its model wrote is dropped.
  Which model takes over is the `claude` program's to decide (`switchModelsOnFlag`, and Anthropic's
  routing by category): do not stop it or second-guess it. `Jobs` asks the other models only when the
  program's own attempt ends in a refusal, and the summary's note says who declined and who wrote it.
- A usage limit is passed back whole, with when it lifts (`Assistant.Limited`), and is never a cue to
  ask another model: that choice is the user's.
- Nothing waits without a limit. The `claude` program and `yt-dlp` are stopped past their time; the runner
  and the summarizer each notice within a minute that the other has gone; a summary always ends as kept
  or as failed with a sentence that says why.
- Claude is only ever run text-only: the flags in `Claude.java` stay, and so does the check that stops
  the program when it reports any tool or server.
- The page puts text from YouTube and Claude into the document as text nodes. No `innerHTML`, no inline
  script or style, no script from anywhere but `/app.js`. The content policy in `WebServer` stays strict.
- Every API route goes through `requireOwnPage`. The server stays TLS 1.3 with a client certificate required.
- Every file in the repository must be fit to publish: no real hostnames, DNS names, IP or MAC
  addresses, account names, home paths or references to the user's own machines, and nothing unsafe to
  make public. Examples use `example.org` and documentation addresses. Notes about the user's own
  installation live on that machine, outside the repository.
- Certificates, keys, tokens and anything under `~/ytsum` never enter the repository.
- Never push, and never add or change a git remote. The user decides what is published and when.

## Commands
- `./mvnw test`: all tests. Must pass before work is done. Set `JAVA_HOME` to a JDK 25 yourself
  (`/usr/libexec/java_home -v 25`); the scripts do so on their own.
- `scripts/run-dev`: the app on `https://localhost:8444/` with throwaway certificates under `target/dev`.
- `docker compose up -d --build`, then `scripts/claude-runner` on the host: as it is meant to be run.

## Conventions
- History is linear: never a merge commit.
- Every source file starts with the Apache 2.0 notice the others carry: Java, scripts, the page's files,
  the build and container files.
- Java: records for data, constructor injection, no static mutable state, no reflection frameworks.
- Tests come with the code and use the stand-ins in `Samples` (a video source, an assistant, an
  embedder, scripts in place of `yt-dlp` and `claude`). No test reaches YouTube or Claude, or loads the
  real model: `BertTest` checks the encoder against a reference implementation's output for a tiny
  model in `src/test/resources/tiny-bert`. Examples are invented.
- A change to how text is cut into passages, or to the model, is judged by trying real questions against
  real transcripts, not by reasoning about it.
- Keep comments to what the code cannot say. Messages shown to the user are whole sentences.
