/*
 * Copyright 2026 Ariel Weisberg
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

// The whole page. Everything that comes from YouTube or from Claude (titles, names, transcripts, summaries)
// is put into the document as text nodes, never parsed as HTML, and the page's content policy lets it run
// no script but this file.

const main = document.getElementById("main");
const PLAYER = "https://www.youtube-nocookie.com";
let leave = () => {};   // what the current view must stop when another replaces it

// ---- helpers ---------------------------------------------------------------------------------------

function el(tag, attrs = {}, ...children) {
    const node = document.createElement(tag);
    for (const [name, value] of Object.entries(attrs)) {
        if (value === null || value === undefined || value === false) continue;
        if (name === "class") node.className = value;
        else if (name.startsWith("on")) node.addEventListener(name.slice(2), value);
        else node.setAttribute(name, value === true ? "" : value);
    }
    node.append(...children.flat().filter(c => c !== null && c !== undefined && c !== false));
    return node;
}

// An error from here is a sentence to show. `unreached` marks one where no answer came at all, which
// may pass; `status` is the answer's, when there was one.
async function api(path, body, method = body === undefined ? "GET" : "POST") {
    let response;
    try {
        response = await fetch(path, {
            method,
            headers: {"X-Ytsum": "1", ...(body === undefined ? {} : {"Content-Type": "application/json"})},
            body: body === undefined ? undefined : JSON.stringify(body),
        });
    } catch {
        throw Object.assign(new Error("The summarizer could not be reached."), {unreached: true});
    }
    const answer = await response.json().catch(() => ({}));
    if (!response.ok) {
        throw Object.assign(new Error(answer.error || `The summarizer answered ${response.status}.`),
            {status: response.status});
    }
    return answer;
}

function clock(seconds) {
    const h = Math.floor(seconds / 3600), m = Math.floor(seconds % 3600 / 60), s = seconds % 60;
    const two = n => String(n).padStart(2, "0");
    return h > 0 ? `${h}:${two(m)}:${two(s)}` : `${m}:${two(s)}`;
}

function secondsOf(stamp) {
    return stamp.split(":").reduce((total, part) => total * 60 + Number(part), 0);
}

const when = iso => new Date(iso).toLocaleString(undefined, {dateStyle: "medium", timeStyle: "short"});
const watchUrl = (id, seconds) => `https://www.youtube.com/watch?v=${id}` + (seconds ? `&t=${seconds}s` : "");
const thumb = id => el("img", {src: `https://i.ytimg.com/vi/${id}/mqdefault.jpg`, alt: "", loading: "lazy",
    referrerpolicy: "no-referrer"});

function videoFacts(video) {
    return [video.channel, video.published, clock(video.durationSeconds),
        video.captions === "auto" ? "automatic captions" : "uploader's captions"].filter(Boolean).join(" · ");
}

// ---- the summary's Markdown, as DOM nodes ----------------------------------------------------------

const STAMP = String.raw`(?:\d{1,2}:)?\d{1,2}:\d{2}`;
const CITES = new RegExp(String.raw`^\[\s*${STAMP}(?:\s*[-–,;&]\s*${STAMP})*\s*\]$`);
const INLINE = /\*\*([^*]+(?:\*(?!\*)[^*]*)*)\*\*|\*([^*\s][^*]*)\*|`([^`]+)`|(\[[^\]\n]{1,80}\])/g;

/** Text with **bold**, *italic*, `code` and [12:34] citations; anything else stays as written. */
function inline(text, cite) {
    const out = [];
    let last = 0;
    for (const m of text.matchAll(INLINE)) {
        if (m.index > last) out.push(text.slice(last, m.index));
        last = m.index + m[0].length;
        if (m[1] !== undefined) out.push(el("strong", {}, inline(m[1], cite)));
        else if (m[2] !== undefined) out.push(el("em", {}, inline(m[2], cite)));
        else if (m[3] !== undefined) out.push(el("code", {}, m[3]));
        else if (CITES.test(m[4])) {
            for (const part of m[4].slice(1, -1).split(new RegExp(`(${STAMP})`))) {
                if (new RegExp(`^${STAMP}$`).test(part)) out.push(cite(secondsOf(part), part));
                else if (part.trim()) out.push(part);
                else if (part) out.push(" ");
            }
        } else out.push(m[4]);
    }
    if (last < text.length) out.push(text.slice(last));
    return out;
}

/** Headings, paragraphs and lists, nested by indentation. Nothing in the text can become an element of its own. */
function markdown(text, cite) {
    const root = document.createDocumentFragment();
    let paragraph = [];
    let lists = [];   // open lists, outermost first: {indent, node}
    const endParagraph = () => {
        if (paragraph.length) root.append(el("p", {}, inline(paragraph.join(" "), cite)));
        paragraph = [];
    };
    for (const raw of text.split("\n")) {
        const line = raw.replace(/\s+$/, "");
        const heading = line.match(/^(#{1,4})\s+(.*)$/);
        const item = line.match(/^(\s*)([-*•]|\d+[.)])\s+(.*)$/);
        if (!line.trim()) {
            endParagraph();
        } else if (heading) {
            endParagraph();
            lists = [];
            root.append(el("h" + Math.min(heading[1].length + 1, 4), {}, inline(heading[2], cite)));
        } else if (item) {
            endParagraph();
            const indent = item[1].length;
            while (lists.length && lists.at(-1).indent > indent) lists.pop();
            if (!lists.length || lists.at(-1).indent < indent) {
                const node = el(/\d/.test(item[2]) ? "ol" : "ul");
                (lists.length ? lists.at(-1).node.lastElementChild ?? lists.at(-1).node : root).append(node);
                lists.push({indent, node});
            }
            lists.at(-1).node.append(el("li", {}, inline(item[3], cite)));
        } else if (lists.length && /^\s/.test(line)) {
            lists.at(-1).node.lastElementChild?.append(" ", ...inline(line.trim(), cite));
        } else {
            lists = [];
            paragraph.push(line.trim());
        }
    }
    endParagraph();
    return root;
}

// ---- the form that asks for a summary --------------------------------------------------------------

let loadingOptions = null;

function loadOptions() {
    loadingOptions ??= api("/api/options").catch(e => { loadingOptions = null; throw e; });
    return loadingOptions;
}

// Once the server's certificate has ended Safari refuses the site outright, and no page can say why.
// So the last two months say it on every page.
async function warnOfCertificate() {
    const ends = new Date((await loadOptions()).certificateEnds);
    const days = Math.max(0, Math.ceil((ends - Date.now()) / 86400000));
    if (days > 60) return;
    const when = ends.toLocaleDateString(undefined, {dateStyle: "long"});
    document.querySelector("header.top").after(el("p", {class: "warning"},
        `The server's certificate ends on ${when}, ${days === 1 ? "in 1 day" : `in ${days} days`}. `
        + "After that Safari will not open this site. Make a new one with scripts/pki server and restart the summarizer."));
}

async function askForm(video, preset = {}) {
    const options = await loadOptions();
    const saved = JSON.parse(localStorage.getItem("ask") || "{}");
    const pick = (name, values, labels = {}) => {
        const chosen = preset[name] ?? saved[name] ?? options[name];
        return el("select", {name}, values.map(v => el("option", {value: v, selected: v === chosen}, labels[v] ?? v)));
    };
    const address = el("input", {name: "video", type: "url", required: true, inputmode: "url", autocomplete: "off",
        placeholder: "https://www.youtube.com/watch?v=…", value: video ?? ""});
    const request = el("textarea", {name: "request", maxlength: 4000,
        placeholder: "Optional: what you want to know, or how you want it written."}, preset.request ?? "");
    const problem = el("p", {class: "error"});
    const button = el("button", {type: "submit"}, "Summarize");
    const form = el("form", {class: "ask", onsubmit: async event => {
        event.preventDefault();
        const sent = Object.fromEntries(new FormData(form));
        localStorage.setItem("ask", JSON.stringify({model: sent.model, effort: sent.effort, verbosity: sent.verbosity}));
        button.disabled = true;
        problem.textContent = "";
        try {
            const {id} = await api("/api/summaries", sent);
            location.hash = `#/s/${id}`;
        } catch (e) {
            problem.textContent = e.message;
            button.disabled = false;
        }
    }},
        video ? el("input", {type: "hidden", name: "video", value: video}) : el("label", {}, "Video address", address),
        el("div", {class: "row"},
            el("label", {}, "Model", pick("model", options.models)),
            el("label", {}, "Effort", pick("effort", options.efforts)),
            el("label", {}, "Length", pick("verbosity", options.verbosities))),
        el("label", {}, "Your own request", request),
        el("div", {}, button), problem);
    return form;
}

// ---- lists of summarized videos ---------------------------------------------------------------------

/** A place a search found: the moment or the summary it is in, and its text with the words found marked. */
function hitNode(hit, newest) {
    const text = [];
    let last = 0;
    for (const [from, to] of hit.marks) {
        text.push(hit.text.slice(last, from), el("mark", {}, hit.text.slice(from, to)));
        last = to;
    }
    text.push(hit.text.slice(last));
    return el("li", {class: hit.meaning ? "meant" : null},
        hit.summary ? el("a", {class: "ts", href: `#/s/${hit.summary}`}, "summary")
            : el("a", {class: "ts", href: `${newest}?t=${hit.seconds}`}, clock(hit.seconds)),
        hit.meaning ? el("span", {class: "tag"}, "by meaning") : null,
        text);
}

function itemNode(item) {
    const {video, summaries, hits} = item;
    const newest = `#/s/${summaries[0].id}`;
    const problem = el("span", {class: "error"});
    const node = el("article", {class: "item panel"},
        el("a", {class: "thumb", href: newest}, thumb(video.id)),
        el("div", {},
            el("h3", {}, el("a", {href: newest}, video.title)),
            el("div", {class: "muted small"}, videoFacts(video))),
        el("div", {class: "rest"},
            el("ul", {class: "small"}, summaries.map(s => el("li", {},
                el("a", {href: `#/s/${s.id}`}, when(s.createdAt)),
                el("span", {class: "muted"}, ` · ${s.model} · ${s.effort} · ${s.verbosity}`
                    + (s.request ? ` · “${s.request.length > 90 ? s.request.slice(0, 90) + "…" : s.request}”` : ""))))),
            hits.length ? el("ul", {class: "small hits"}, hits.map(h => hitNode(h, newest))) : null,
            el("div", {class: "small"}, el("button", {class: "link", type: "button", onclick: async () => {
                if (!confirm(`Remove “${video.title}”, its transcript and every summary of it? This cannot be undone.`)) return;
                try {
                    await api(`/api/videos/${video.id}`, undefined, "DELETE");
                    node.remove();
                } catch (e) {
                    problem.textContent = " " + e.message;
                }
            }}, "Remove"), problem)));
    return node;
}

async function newView() {
    document.title = "Video summaries";
    const recent = el("div", {class: "items"});
    main.replaceChildren(
        el("section", {class: "panel"}, el("h1", {}, "Summarize a video"), await askForm()),
        el("h2", {}, "Recent"), recent);
    const page = await api("/api/history");
    recent.replaceChildren(...page.items.slice(0, 10).map(itemNode));
    if (!page.items.length) recent.append(el("p", {class: "muted"}, "Nothing summarized yet."));
}

async function historyView(params) {
    document.title = "History · Video summaries";
    let stopped = false;
    let typing = null;
    leave = () => { stopped = true; clearTimeout(typing); };

    const channels = await api("/api/channels");
    const field = (name, node) => { node.name = name; node.value = params.get(name) ?? node.value; return node; };
    const controls = [
        field("q", el("input", {type: "search", autocomplete: "off", autocapitalize: "off", enterkeyhint: "search",
            placeholder: "Words, a \"phrase in quotes\", or what it was about"})),
        field("in", el("select", {}, el("option", {value: ""}, "Everything"),
            el("option", {value: "transcript"}, "Transcripts"), el("option", {value: "summary"}, "Summaries"),
            el("option", {value: "title_creator"}, "Titles, creators"), el("option", {value: "title"}, "Titles only"))),
        field("channel", el("select", {}, el("option", {value: ""}, "All creators"),
            channels.map(c => el("option", {value: c.id}, `${c.name} (${c.videos})`)))),
        field("from", el("input", {type: "date"})),
        field("to", el("input", {type: "date"})),
        field("sort", el("select", {}, el("option", {value: ""}, "Best match"),
            el("option", {value: "time"}, "Newest"), el("option", {value: "creator"}, "By creator"))),
    ];
    const [q, scope, channel, from, to, sort] = controls;
    const list = el("div", {class: "items"});
    const reading = el("p", {class: "muted small"});
    const more = el("button", {class: "plain", type: "button", hidden: true}, "Show more");
    // On a narrow screen the search comes first and the results straight after it: what narrows them
    // further is folded away, unless it is in use.
    const narrowing = el("details", {open: Boolean(channel.value || from.value || to.value) || !matchMedia("(max-width: 600px)").matches},
        el("summary", {}, "Creator and dates"),
        el("div", {}, el("label", {}, "Creator", channel), el("label", {}, "Summarized from", from), el("label", {}, "to", to)));

    // A day in the page's own time zone: from its first moment to the first moment of the day after.
    const day = (value, add) => { const d = new Date(value + "T00:00:00"); d.setDate(d.getDate() + add); return d.getTime(); };
    let asked = 0;
    let shown = 0;
    let creator = null;
    // The list for what the controls now say, or its next page. An answer that a later search has
    // overtaken is dropped.
    const show = async next => {
        const mine = next ? asked : ++asked;
        const query = new URLSearchParams();
        for (const c of [q, scope, channel, sort]) if (c.value) query.set(c.name, c.value);
        if (from.value) query.set("from", day(from.value, 0));
        if (to.value) query.set("to", day(to.value, 1));
        query.set("offset", next ? shown : 0);
        let page;
        try {
            page = await api("/api/history?" + query);
        } catch (e) {
            if (mine === asked && !stopped) list.replaceChildren(el("p", {class: "error"}, e.message));
            return;
        }
        if (mine !== asked || stopped) return;
        if (!next) {
            list.replaceChildren();
            shown = 0;
            creator = null;
        }
        for (const item of page.items) {
            if (sort.value === "creator" && item.video.channel !== creator) {
                creator = item.video.channel;
                list.append(el("h2", {class: "group"}, creator));
            }
            list.append(itemNode(item));
        }
        shown += page.items.length;
        more.hidden = !page.more;
        if (!shown) list.append(el("p", {class: "muted"}, "Nothing found."));
        reading.textContent = page.reading
            ? `${page.reading === 1 ? "One text is" : page.reading + " texts are"} still being read, `
                + "and until then can be found by words but not by meaning." : "";
    };
    // The address keeps up with the controls, so that it can be kept or gone back to, without the
    // page being drawn again under the person typing.
    const apply = () => {
        const kept = new URLSearchParams();
        for (const c of controls) if (c.value) kept.set(c.name, c.value);
        history.replaceState(null, "", "#/history" + (kept.size ? "?" + kept : ""));
        show(false);
    };
    q.addEventListener("input", () => { clearTimeout(typing); typing = setTimeout(apply, 250); });
    more.addEventListener("click", () => show(true));
    // Return on a phone's keyboard puts the keyboard away, to show what was found.
    const form = el("form", {class: "filters", onsubmit: e => { e.preventDefault(); clearTimeout(typing); q.blur(); apply(); },
            onchange: e => { if (e.target !== q) apply(); }},
        el("div", {}, el("label", {}, "Search", q), el("label", {}, "Look in", scope), el("label", {}, "Order", sort)),
        narrowing);
    main.replaceChildren(el("h1", {}, "History"), form, reading, list, el("p", {}, more));
    await show(false);
}

// ---- one summary, with its video and transcript -----------------------------------------------------

function player(videoId, onTime) {
    const src = extra => `${PLAYER}/embed/${videoId}?enablejsapi=1&playsinline=1&rel=0${extra}`;
    const frame = el("iframe", {src: src(""), title: "Video", allowfullscreen: true,
        allow: "autoplay; encrypted-media; picture-in-picture; fullscreen",
        referrerpolicy: "strict-origin-when-cross-origin"});
    let ready = false;
    const send = message => frame.contentWindow?.postMessage(JSON.stringify(message), PLAYER);
    // The player answers a "listening" message with its state, and from then on takes commands and
    // reports the time as it plays.
    frame.addEventListener("load", () => send({event: "listening", id: "player", channel: "widget"}));
    const heard = event => {
        if (event.origin !== PLAYER || event.source !== frame.contentWindow) return;
        ready = true;
        let data;
        try { data = JSON.parse(event.data); } catch { return; }
        if (typeof data?.info?.currentTime === "number") onTime(Math.floor(data.info.currentTime));
    };
    window.addEventListener("message", heard);
    return {
        node: el("div", {class: "player"}, frame),
        seek(seconds) {
            if (ready) {
                send({event: "command", func: "seekTo", args: [seconds, true]});
                send({event: "command", func: "playVideo", args: []});
            } else {
                ready = false;
                frame.src = src(`&start=${seconds}&autoplay=1`);
            }
        },
        close: () => window.removeEventListener("message", heard),
    };
}

async function summaryView(id, params) {
    let stopped = false;
    let closePlayer = () => {};
    leave = () => { stopped = true; closePlayer(); };

    const title = el("h1", {}, "Summary");
    const facts = el("div", {class: "muted small"});
    const settings = el("div", {class: "muted small meta"});
    const note = el("p", {class: "note small", hidden: ""});
    const body = el("div", {class: "body"});
    const status = el("p", {class: "muted"});
    const again = el("details");
    const others = el("div", {class: "small"});
    const removal = el("div", {class: "removal small"});
    const side = el("div", {class: "side"});
    main.replaceChildren(el("div", {class: "watch"}, side,
        el("section", {class: "summary panel"}, title, facts, settings, note, status, body, again, others, removal)));

    let seek = () => {};
    const cite = (seconds, label) => el("a", {class: "cite", href: "#", title: "Play from " + label,
        onclick: event => { event.preventDefault(); seek(seconds, true); }}, label);

    let videoShown = null;
    const showVideo = async video => {
        videoShown = video.id;
        document.title = video.title + " · Video summaries";
        title.textContent = video.title;
        facts.replaceChildren(videoFacts(video), " · ", el("a", {href: watchUrl(video.id), target: "_blank",
            rel: "noopener noreferrer"}, "on YouTube"));
        const {lines, summaries} = await api(`/api/videos/${video.id}`);
        if (stopped) return;
        const rows = lines.map(line => el("p", {}, el("a", {class: "ts", href: watchUrl(video.id, line.s),
            onclick: event => { event.preventDefault(); seek(line.s, false); }}, clock(line.s)), line.text));
        const transcript = el("section", {class: "transcript panel", "aria-label": "Transcript"}, rows);
        // Where the transcript is not beside the player but far below it, the line being played or
        // cited is shown under the player, and leads to its place in the transcript.
        let shown = null;
        const caption = el("a", {class: "caption small", href: "#", hidden: true, onclick: event => {
            event.preventDefault();
            shown?.scrollIntoView({block: "center", behavior: "smooth"});
        }});
        const lineAt = seconds => { let i = 0; while (i + 1 < lines.length && lines[i + 1].s <= seconds) i++; return i; };
        const mark = (name, seconds, scroll) => {
            transcript.querySelector("." + name)?.classList.remove(name);
            const line = lines[lineAt(seconds)];
            const row = rows[lineAt(seconds)];
            if (!row) return;
            row.classList.add(name);
            shown = row;
            caption.hidden = false;
            caption.replaceChildren(el("span", {class: "ts"}, clock(line.s)), line.text);
            // A third of the way down, with what came before above it; in a box too low for that, at the top.
            const above = Math.max(0, Math.min(transcript.clientHeight / 3, transcript.clientHeight - row.offsetHeight));
            if (scroll) transcript.scrollTo({top: row.offsetTop - transcript.offsetTop - above, behavior: "smooth"});
        };
        const play = player(video.id, seconds => mark("now", seconds, false));
        closePlayer = play.close;
        seek = (seconds, fromSummary) => { play.seek(seconds); mark("cited", seconds, fromSummary); };
        side.replaceChildren(el("div", {class: "stick"}, play.node, caption), transcript);
        again.replaceChildren(el("summary", {}, "Summarize this video again"), await askForm(video.id, last));
        const rest = summaries.filter(s => s.id !== id);
        others.replaceChildren(...(rest.length ? [el("h3", {}, "Other summaries of this video"),
            el("ul", {}, rest.map(s => el("li", {}, el("a", {href: `#/s/${s.id}`}, when(s.createdAt)),
                ` · ${s.model} · ${s.effort} · ${s.verbosity}` + (s.request ? ` · “${s.request}”` : ""))))] : []));
        if (params.get("t")) seek(Number(params.get("t")) || 0, true);
    };

    // Offered once the summary is kept. A video's last summary cannot go alone: nothing would list the video.
    const offerRemoval = async video => {
        const {summaries} = await api(`/api/videos/${video.id}`);
        if (stopped) return;
        const rest = summaries.filter(s => s.id !== id);
        const remove = (label, question, path, next) => el("button", {class: "link", type: "button", onclick: async () => {
            if (!confirm(question + " This cannot be undone.")) return;
            try {
                await api(path, undefined, "DELETE");
                location.hash = next;
            } catch (e) {
                status.hidden = false;
                status.replaceChildren(el("span", {class: "error"}, e.message));
            }
        }}, label);
        removal.replaceChildren(
            ...(rest.length ? [remove("Remove this summary", "Remove this summary?", `/api/summaries/${id}`, `#/s/${rest[0].id}`)] : []),
            remove("Remove this video", `Remove “${video.title}”, its transcript and `
                + (summaries.length === 1 ? "its summary?" : `all ${summaries.length} summaries of it?`),
                `/api/videos/${video.id}`, "#/history"));
    };

    const PHASE = {waiting: "Waiting for a free slot", fetching: "Fetching the video's captions from YouTube",
        summarizing: "Claude is reading the transcript"};
    let last = {};
    let wasWorking = false;
    while (!stopped) {
        let s;
        try {
            s = await api(`/api/summaries/${id}`);
        } catch (e) {
            if (stopped) return;
            // A summary in progress is kept in memory only, so a restart loses it and the id with it.
            const lost = wasWorking && e.status === 404;
            status.hidden = false;
            status.classList.remove("working");
            status.replaceChildren(el("span", {class: "error"}, e.unreached ? `${e.message} Trying again.`
                : lost ? "The summarizer restarted while this summary was being written, and it was lost. Ask for it again."
                : e.message));
            if (!e.unreached) return;
            await new Promise(resolve => setTimeout(resolve, 3000));
            continue;
        }
        if (stopped) return;
        last = {model: s.model, effort: s.effort, verbosity: s.verbosity, request: s.request};
        settings.replaceChildren(...[when(s.createdAt), s.model, `effort ${s.effort}`, s.verbosity,
            s.millis ? `${Math.round(s.millis / 1000)} s` : null, s.request ? `Asked: “${s.request}”` : null]
            .filter(Boolean).map(t => el("span", {}, t)));
        note.hidden = !s.note;
        note.textContent = s.note || "";
        if (s.video && videoShown !== s.video.id) await showVideo(s.video);
        body.replaceChildren(markdown(s.text || "", cite));
        const working = s.status !== "done" && s.status !== "failed";
        wasWorking = working;
        status.classList.toggle("working", working);
        status.hidden = s.status === "done";
        if (s.status === "done") { if (s.video) await offerRemoval(s.video); return; }
        if (s.status === "failed") {
            // At a usage limit the choice is the user's: wait for it to lift, or ask another model here.
            status.replaceChildren(el("span", {class: "error"}, s.error), s.limit && el("span", {},
                ` ${s.limit.resets ? `The limit lifts ${when(s.limit.resets)}. ` : ""}Wait until then, or ask another model below.`));
            if (s.limit) again.open = true;
            return;
        }
        status.textContent = s.text ? "Writing" : PHASE[s.status] ?? s.status;
        await new Promise(resolve => setTimeout(resolve, 1000));
    }
}

// ---- which view the address asks for ---------------------------------------------------------------

async function route() {
    leave();
    leave = () => {};
    const [path, search = ""] = location.hash.slice(1).split("?");
    const params = new URLSearchParams(search);
    const summary = path.match(/^\/s\/([0-9a-f-]{36})$/);
    window.scrollTo(0, 0);
    try {
        if (summary) await summaryView(summary[1], params);
        else if (path === "/history") await historyView(params);
        else await newView();
    } catch (e) {
        main.replaceChildren(el("p", {class: "error"}, e.message));
    }
}

window.addEventListener("hashchange", route);
route();
warnOfCertificate().catch(() => {});
