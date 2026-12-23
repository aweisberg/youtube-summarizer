# Video summaries

A self-hosted YouTube video summarizer for one person. Paste a video's address and Claude writes a summary
from its captions, with citations that jump the embedded player, and the transcript beside it, to the moment
being cited.

## What it looks like

![A summary with citations, beside the video's player and its transcript with the cited line marked](docs/screenshots/summary.png)

A summary of an hour-long documentary, written to the request shown under the title. Each time in the
text is a citation: it plays the video from there and marks that line of the transcript.

![The form for a new summary: address, model, effort, length and a request of one's own, above the recent summaries](docs/screenshots/ask.png)

Asking for a summary: the model, the effort, the length, and what you want to know.

![The history, searched for two words, with the passages that contain them marked under the video](docs/screenshots/history.png)

The history, searched as you type. Under each video are the moments and the parts of its summaries that
answer the search, with the words found marked. Each is a link to that moment.

![A search in everyday words that finds a passage none of whose words were typed](docs/screenshots/meaning.png)

A search that describes what was said, not the words used. The passages with a dotted edge were found
by what they are about: the first is the answer, and none of its words were typed.

<img src="docs/screenshots/phone.png" width="300" alt="The same summary on a phone, in dark mode, with the player on top and the cited line under it"> <img src="docs/screenshots/phone-search.png" width="300" alt="The history searched on a phone">

On a phone: the player stays at the top as the summary scrolls, with the line being said or cited under
it. The videos in these pictures are NASA's.

## What it does

- **Summaries on your terms.** Each request picks the model, the effort level and the length (brief,
  standard, detailed, exhaustive), and can carry a request of your own, such as "list every tool he
  recommends and what he says against each".
- **A model that declines is not the end.** Claude's safety checks sometimes stop a model on a harmless
  video, about security or medicine for instance. The `claude` program then turns by itself to the model
  Anthropic names for that kind of refusal (from Fable 5.2, say, to Opus 4.8 for security), which need
  not be one of the models offered here. Should that end in a refusal too, the other models offered are
  asked in turn. The summary says who declined, the reason given, and who wrote it.
- **A usage limit is yours to answer.** When your Claude plan's limit stops a summary, the page says so
  in Claude's own words, with when the limit lifts, and opens the form to ask again. Nothing is switched
  for you: waiting and asking another model are both reasonable.
- **Citations.** Claude cites the points worth checking as times, like `12:34`. Clicking one plays the
  embedded video from there and highlights that line of the transcript. Every transcript line's time is a
  link too, and the line being played is marked as the video runs.
- **Transcripts kept.** A video's captions and details are stored when it is first summarized, so the
  transcript stays readable and searchable whatever later happens to the video, and summarizing it again
  never goes back to YouTube.
- **History.** Browse by time or by creator, and narrow to one creator or a range of dates.
- **Search, by words and by meaning.** Results appear as you type, best match first. Words are found in
  any of their forms (`brewing` finds `brewed`), a `"phrase in quotes"` is found exactly, and the word
  you are still typing is found by its start. An embedding model run inside the program also finds
  passages by what they are about, whatever words they use. Look in everything, or only in transcripts,
  summaries, titles and creators, or titles. Each result shows the passages found, as links to the moment.
- **Removing.** A summary, or a video with its transcript and all its summaries, can be removed for good.
- **Made for Safari, on macOS and iOS.** That is what it targets and what it is tried in: on a Mac, and on
  an iPhone held either way. Upright, the player stays at the top with the line being said under it;
  on its side, the player and transcript sit beside the summary. Other browsers are not kept out, and
  may well work, but they are unsupported.

It uses the captions of the language spoken in the video: the uploader's when there are any, and
YouTube's speech recognition of the original sound otherwise, never a translation or the captions of a
dubbed sound track. A video with no captions at all cannot be summarized.

## Security

This is built to sit on the public internet, on IPv4 and IPv6, on a machine at home. The aim is that a
stranger cannot reach the program at all, and that a break-in would lead nowhere. Keeping the service up
under attack is not an aim.

**Who can connect.** The only login is a TLS client certificate from a private authority that you run.
The server speaks TLS 1.3 only and demands the certificate in the handshake, before it reads any request.
Someone without it reaches the Java runtime's TLS code and nothing of this program. There is one user and
no passwords.

**What it is made of.** One Java program: the JDK's own HTTPS server and two libraries (Jackson for JSON,
Apache Lucene for search). There is no database, no template engine, no logging framework and no native
code in the process. The embedding model is a file of numbers, fetched at a fixed revision and checked
against checksums; the arithmetic that runs it is a few hundred lines of this program's own Java, so no
machine-learning runtime is loaded either.
The page is three static files; it runs no script but its own, and whatever comes from YouTube or from
Claude is put on the page as text, never as markup.

**Your browser cannot be turned against you.** Safari presents the certificate to any site that asks it to
load this address, so every call to the API must come from the summarizer's own page and carry a header no
other site's page can add. Anything else gets a 403.

**A transcript cannot give orders.** Captions are text written by strangers, and may be written to
manipulate the model. Claude is run in a text-only mode: no tools, no connectors, no skills, no settings
files. The `claude` program reports what it started with, and the summarizer stops it unless that list is
empty. The worst a malicious transcript can do is make a summary wrong.

**The other programs.** Captions are fetched by `yt-dlp`, which is run with a checked eleven-character
video id and nothing else from the request, with its configuration files ignored. Programs are started
from argument lists, never through a shell.

**A locked-down container.** The standard way to run the summarizer is in a container, which on a Mac
means inside a Linux virtual machine. The part the internet reaches holds nothing worth taking away:

- The container holds the summarizer, `yt-dlp` and `deno`: what answers the internet and reads what
  YouTube sends. Of the host it sees `data/`, and `secrets/` read-only, which is its TLS key. The
  authority's private key is not there, and neither is the Claude login.
- Everything in it runs as an unprivileged user with no capabilities, on a read-only file system.
- A firewall inside the container, set before privileges are dropped and unchangeable afterwards, lets
  it connect to the internet and to nothing with a private or local address: not the machines of your
  home network, not the Mac it runs on. Connections coming in are unaffected, so it works from home too.
  If the firewall cannot be set, the container does not start.

**The Claude login is outside it.** The `claude` program and its login are on the host, with a small
runner (`scripts/claude-runner`, the same Java) that listens to nothing: it connects to a port the
container publishes on the host's loopback only, and waits to be asked. What the summarizer can send it
is a JSON object with a model's name, an effort and the text to answer. The runner checks the first two
against what a summary can ask for and passes the text to Claude's input unread; the instructions Claude
works under and the flags it is run with are the runner's own. What comes back is text. Someone who took
over the summarizer could have summaries written on your subscription while they were there. To take the
login, or to reach the host, they would need a second way in: through that request, or out of the
container and then out of the virtual machine. The runner is the one process on the host that takes
input from the container, which is why it is this narrow.

**What this does not protect against.** Someone who obtains the client certificate and its key is you.
Denial of service is out of scope, but for one cheap limit: a client has 30 seconds to send a request,
and a connection that sends nothing is closed within a minute.

## Running it

You need a Mac that stays on, a Docker runtime on it (Docker Desktop, or Colima), a JDK 25 for the
certificate script and the Claude runner, the `claude` program, and a Claude subscription. Everything
the container needs is built into the image, the embedding model included (a download of 1.3 GB when
the image is built). Give the runtime's virtual machine 2 GB of memory and every processor you have: an
idle one costs nothing, and they decide how soon a new video can be searched by meaning.

Where the memory goes: Java is held to a heap of 1 GB, of which the embedding model takes about 700 MB
(its weights are kept at half precision) and the library the rest; the container was measured at
about 0.8 GB at rest and 1.1 GB at its highest, while a 55-minute video was indexed, and the rest of a
2 GB virtual machine is for Linux and the Docker runtime. The Claude runner, on the host, takes about
100 MB more, and the `claude` program a few hundred while a summary is written. The library's share grows by very roughly 1 MB for each hour of video kept. When that runs
out, set `YTSUM_HEAP` (say `1500m`) in the environment `docker compose` is run from, and give the
virtual machine as much again.

**First, narrow what the Docker runtime shares.** Both runtimes share your whole home folder with their
virtual machine unless told otherwise. A container sees only what is mounted into it, but the virtual
machine is the second wall, and it should not have your files on its side. Share the two folders the
container uses and nothing else, the secrets read-only: with Colima,
`colima start --mount ~/ytsum/data:w --mount ~/ytsum/secrets`; with Docker Desktop, under Settings >
Resources > File sharing.

With Colima, `brew install colima docker docker-compose docker-buildx` gives you everything, and the
compose command is spelled `docker-compose`. Colima forwards the published port on IPv4 only.

1. **Certificates.** On a machine you trust, not necessarily the one that serves:

   ```sh
   scripts/pki ca ~/ytsum-pki                                    # once: your private authority
   scripts/pki server ~/ytsum-pki ~/ytsum/secrets summaries.example.org 203.0.113.7
   scripts/pki client ~/ytsum-pki phone                          # once per device, or one for all
   ```

   Name every DNS name and address you will type into Safari. Install `ca.pem` and the client's `.p12` on
   each device; for an iPhone, see below. `~/ytsum-pki` holds the authority's key: keep it off the serving
   machine if you can. If you already run an authority, put its `ca.p12`, `ca.pass` and `ca.pem` in a
   folder and use that. The authority and the client certificates run a hundred years. A server
   certificate runs 825 days, because Apple's platforms refuse a longer one whoever signed it. In its
   last 60 days every page says so at the top; make a new one before it ends, or Safari will not open
   the site at all.

2. **Start it.** On the serving machine, with `~/ytsum/secrets` in place:

   ```sh
   mkdir -p ~/ytsum/data
   docker compose up -d --build
   docker compose logs -f        # "listening bind=:: port=8444"
   ```

   Set `YTSUM_HOME` to use a folder other than `~/ytsum`.

3. **Claude.** On the serving machine, outside the container. Run `claude setup-token` on any machine
   where you are logged in to Claude Code, save the token it prints as `~/ytsum-runner/claude.token`,
   and start the runner:

   ```sh
   scripts/claude-runner         # "answering the summarizer at 127.0.0.1:8445"
   ```

   The folder must not be one the Docker runtime shares with its virtual machine: the point of the
   runner is that the login is out of the container's reach. Until the runner is connected, asking for
   a summary says that it is not. To have it start with the machine, give `launchd` a job that runs
   the script, with `RunAtLoad` and `KeepAlive` set and `CLAUDE` in its environment naming the `claude`
   program if that is not on the job's `PATH`. The runner needs none of your files: an account of its
   own keeps it away from them.

4. **Open it up.** On your router, forward TCP port 443 from outside to port 8444 on the serving machine,
   and for IPv6 allow that port through the router's firewall. Then open `https://summaries.example.org/`
   in Safari and choose the certificate when asked. If the router offers hairpin NAT, turn it on, so the
   same address works at home. Port 80 stays closed: there is nothing to serve without the certificate.

**Certificates on an iPhone or iPad.** Two files go to the phone: `ca.pem` and the client's `.p12`
(`scripts/pki client` prints its password). Do this once for each file:

1. On the Mac that has the file, select it in Finder, choose Share > AirDrop, and pick the phone.
   Accept it on the phone, which answers "Profile Downloaded".
2. On the phone, open Settings. "Profile Downloaded" is near the top (or look under General > VPN &
   Device Management). Tap it, then Install, and give the phone's passcode. For the `.p12`, give its
   password when asked.

Then, once, tell the phone to trust the authority for web sites: Settings > General > About >
Certificate Trust Settings, and switch it on. The first time Safari opens the site it asks which
certificate to use, and remembers the answer.

**Updating.** `yt-dlp` has to keep up with YouTube, so rebuild the image every few weeks, and whenever
fetching captions starts to fail:

```sh
docker compose build --pull --no-cache && docker compose up -d
```

That also brings in the current JDK and `deno`. Update the Docker runtime itself as it asks, and
restart the runner after the summarizer's source changes. Keep the `claude` program current: which
model takes over from one that declines is its to decide, and changes with its versions.

**Backing up.** Copy `~/ytsum/data`. It is plain JSON files, one per video and one per summary. The
`vectors` folder can be left out: what is missing from it is made again.

## How search works

The library is small enough to hold in memory, so the search index is built there at each start, from
the JSON files, in a second or two.

**Words** are Lucene's work. Every word of a search has to be somewhere in the video: its title, its
creator, its transcript or a summary of it. Text is indexed twice, as written and reduced to English
word stems, and a match as written counts for more, as does one in the title.

**Meaning** is an embedding model's: `snowflake-arctic-embed-l` (Apache 2.0), chosen for the quality of
what it finds over speed. Transcripts and summaries are cut into passages of a few sentences, and the
model turns each into a list of 1024 numbers such that passages about the same thing get similar lists.
A search is turned into numbers the same way and compared with every passage. Passages are read on one
background thread as videos and summaries arrive, at something like a minute or two for an hour of
video; until then a video is found by words only, and the history says how much is still being read.
The numbers are kept in `data/vectors`, at about 4 kB a passage.

The two rankings of videos are merged, so what both agree on comes first. Under a video its passages
are shown surest first: those holding every word of the search, then those the model found, then those
holding some of the words. Their limits differ. Words find only the words typed. Meaning always finds
the passages nearest to a search, and when no video talks about the subject the nearest are not near,
which is why what was found by meaning alone has a dotted edge. Both are for English.

## Settings

Inside the container the settings are `docker/ytsum.properties`. The ones worth changing:

| Setting | Meaning | Default |
|---|---|---|
| `models` | The models offered, as names the `claude` program accepts; also the order in which the others are asked when one declines and the `claude` program's own fallback has too | `opus,sonnet,haiku,fable` |
| `default_model`, `default_effort` | What the form starts with | `opus`, `high` |
| `claude.timeout_minutes` | How long one summary may take. With the runner it is the runner's to enforce: set `YTSUM_CLAUDE_MINUTES` where `scripts/claude-runner` is started | `15` |
| `port` | The port listened on | `8444` |
| `claude.runner_port` | The port the Claude runner connects to. Without it, set `claude` to run the program in the same place as the summarizer | `8445` |
| `embed.model` | The folder of the embedding model. Without the setting, search is by words alone | in the image |
| `embed.query_prefix` | What the model's makers say to put before a search | the model's |
| `embed.least_likeness` | The likeness below which a passage is held to have nothing to do with a search | `0.25` |

`scripts/fetch-model` fetches the model, and says in its first lines how to change to another. A change
of model makes every passage be read again.

## Working on it

```sh
./mvnw test          # all tests; needs JDK 25
scripts/run-dev      # https://localhost:8444/ with throwaway certificates under target/dev
```

`scripts/run-dev` runs outside any container, as you, with your own `yt-dlp`, `deno` and `claude`
(`brew install yt-dlp deno`). It prints where the throwaway client certificate is, and on its first run
fetches the embedding model into your cache folder.

| Where | What |
|---|---|
| `src/main/java/ytsum/Tls.java`, `WebServer.java` | The login, the request checks, the API |
| `Claude.java`, `Prompts.java` | Running Claude text-only, and what it is told |
| `ClaudeRunner.java`, `ClaudeLink.java` | The runner that holds the Claude login outside the container, and the summarizer's end of the line to it |
| `YtDlp.java`, `Captions.java`, `Transcript.java` | Fetching captions and turning them into a transcript |
| `Library.java`, `Jobs.java` | What is kept, and summaries in progress |
| `Index.java` | Search: Lucene for words, passage vectors for meaning, and the merging of the two |
| `Bert.java`, `WordPiece.java` | Running the embedding model |
| `src/main/resources/web/` | The page |
| `Dockerfile`, `docker/`, `compose.yaml`, `scripts/claude-runner` | The container, and the runner beside it |

## License

Apache License, Version 2.0. See [`LICENSE`](LICENSE).
