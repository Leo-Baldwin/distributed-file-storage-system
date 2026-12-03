// The dashboard page: fetches the latest reading every 2 s and redraws. Read-only.
// Everything from the cluster is inserted as text (never as HTML).
"use strict";

const REFRESH_MS = 2000;
const $ = (id) => document.getElementById(id);

function el(tag, attrs, ...children) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (k === "class") e.className = v; else e.setAttribute(k, v);
  }
  for (const c of children) e.append(c instanceof Node ? c : document.createTextNode(String(c)));
  return e;
}

function bytes(n) {
  const units = ["B", "KiB", "MiB", "GiB", "TiB"];
  let u = 0;
  while (n >= 1024 && u < units.length - 1) { n /= 1024; u++; }
  return (u === 0 ? n : n.toFixed(1)) + " " + units[u];
}

function ago(ms, now) {
  const s = Math.max(0, Math.round((now - ms) / 1000));
  if (s < 5) return "just now";
  if (s < 90) return s + " s ago";
  const m = Math.round(s / 60);
  if (m < 90) return m + " min ago";
  const h = Math.round(m / 60);
  if (h < 36) return h + " h ago";
  return Math.round(h / 24) + " days ago";
}

function clock(ms) {
  return new Date(ms).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit" });
}

function verdict(st) {
  const s = st.status;
  if (!st.leader) return ["bad", st.problem || "No coordinator is leading right now"];
  if (!s) return ["warn", st.problem || "Waiting for the leader's first figures…"];
  if (s.unavailable > 0) return ["bad", s.unavailable + " chunk(s) have no reachable copy right now"];
  const down = s.nodes.filter((n) => n.state !== "UP").length;
  if (s.underReplicated > 0) return ["warn", "Repairing: " + s.underReplicated + " chunk(s) are short of copies. Everything is still readable"];
  if (down > 0) return ["warn", down + " node(s) down. Every chunk still has all its copies"];
  if (st.problem) return ["warn", st.problem];
  if (s.chunks === 0) return ["good", "Cluster healthy. Nothing stored yet"];
  return ["good", "All data healthy: " + s.chunks.toLocaleString() + " chunks, each with all its copies"];
}

function render(st) {
  const now = Date.now();
  const [level, text] = verdict(st);
  $("verdict").className = "verdict " + level;
  $("verdict-text").textContent = text;
  const stale = st.statusEpochMs && st.updatedEpochMs - st.statusEpochMs > 3 * REFRESH_MS;
  $("updated").textContent = "Updated " + clock(st.updatedEpochMs)
    + (stale ? " · figures from " + ago(st.statusEpochMs, now) : "");

  $("coordinators").replaceChildren(...st.coordinators.map((c) => {
    const lvl = c.role === "leader" ? "good" : c.role === "follower" ? "" : "bad";
    return el("li", { class: c.role }, el("span", { class: "dot " + lvl }),
      el("span", { class: "mono" }, c.address), el("span", { class: "role" }, c.role));
  }));

  const s = st.status;
  const nodes = s ? s.nodes : [];
  $("nodes").replaceChildren(...(nodes.length ? nodes.map((n) => {
    const lvl = n.state === "UP" ? "good" : n.state === "DOWN" ? "warn" : "bad";
    const used = Math.max(0, n.capacityBytes - n.freeBytes);
    const pct = n.capacityBytes > 0 ? Math.min(100, (100 * used) / n.capacityBytes) : 0;
    const fill = el("span", {});
    fill.style.width = pct.toFixed(1) + "%"; // via the style object: the page's security policy forbids inline styles
    const bar = el("span", { class: "bar" }, fill);
    return el("tr", {},
      el("td", { class: "state" }, el("span", { class: "dot " + lvl }), n.state.toLowerCase()),
      el("td", {}, n.failureDomain),
      el("td", { class: "mono", title: n.nodeId + " at " + n.host + ":" + n.port }, n.nodeId.slice(0, 8)),
      el("td", { class: "num" }, n.chunks.toLocaleString()),
      el("td", {}, bar, n.capacityBytes > 0 ? bytes(used) + " of " + bytes(n.capacityBytes) : "—"),
      el("td", { class: "muted" }, n.lastSeenEpochMs ? ago(n.lastSeenEpochMs, now) : "—"));
  }) : [el("tr", {}, el("td", { colspan: "6", class: "muted" }, "No figures yet"))]));

  if (s) {
    const fig = (value, label, lvl) => el("div", { class: "figure " + (lvl || "") },
      el("div", { class: "value" }, value.toLocaleString()), el("div", { class: "label" }, label));
    $("health").replaceChildren(
      fig(s.chunks, "chunks stored"),
      fig(s.healthy, "with all their copies"),
      fig(s.underReplicated, "short of copies", s.underReplicated ? "warn" : ""),
      fig(s.unavailable, "unreadable now", s.unavailable ? "bad" : ""));
    $("activity").textContent = s.tasksInFlight + " cop" + (s.tasksInFlight === 1 ? "y" : "ies")
      + " being made now · " + s.repairsCompleted.toLocaleString() + " repaired and "
      + s.movesCompleted.toLocaleString() + " moved since the leader took over"
      + (s.catalogBackupWarning ? " · Warning: " + s.catalogBackupWarning : "");
  }

  const snaps = st.snapshots;
  if (snaps) {
    $("snapshots-summary").textContent = snaps.count === 0 ? "No snapshots yet"
      : snaps.count + " snapshot" + (snaps.count === 1 ? "" : "s") + " · newest " + ago(snaps.recent[0].createdEpochMs, now)
        + " (names are encrypted, so only times are shown)";
    $("snapshots").replaceChildren(...snaps.recent.map((x) => el("li", {},
      new Date(x.createdEpochMs).toLocaleString(), el("span", { class: "muted" },
        " · " + x.chunks.toLocaleString() + " chunks · " + x.copies + " copies"))));
  }

  $("events").replaceChildren(...st.events.map((e) => el("li", {},
    el("time", {}, clock(e.epochMs)), el("span", { class: "dot " + e.level }), el("span", {}, e.text))));
}

async function tick() {
  try {
    const r = await fetch("api/state", { cache: "no-store" });
    if (!r.ok) throw new Error("HTTP " + r.status);
    render(await r.json());
  } catch (e) {
    $("verdict").className = "verdict bad";
    $("verdict-text").textContent = "Can't reach the dashboard program. Is 'dfs dashboard' still running?";
  }
  setTimeout(tick, REFRESH_MS);
}
tick();
