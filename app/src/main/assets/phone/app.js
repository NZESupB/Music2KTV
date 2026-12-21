"use strict";

const $ = (id) => document.getElementById(id);
const all = (selector) => document.querySelectorAll(selector);
const readStorage = (storage, key) => { try { return window[storage].getItem(key) || ""; } catch { return ""; } };
const saveStorage = (storage, key, value) => { try { window[storage].setItem(key, value); } catch { /* 浏览器禁用存储时，本次页面仍可操作。 */ } };
const fragmentToken = new URLSearchParams(location.hash.slice(1)).get("token");
let token = fragmentToken || readStorage("sessionStorage", "ktv-pairing");
if (fragmentToken) {
  saveStorage("sessionStorage", "ktv-pairing", fragmentToken);
  history.replaceState(null, "", location.pathname);
}

const pages = { songs: "手机点歌", queue: "演唱队列", tools: "播放控制", more: "更多", sources: "数据源" };
const pageSize = 100;
let nickname = readStorage("localStorage", "ktv-nickname");
let page = "songs", connected = false, busy = false;
let state = {}, queue = [], queueSnapshot = "", positions = new Map();
let toastTimer, queryTimer, pollTimer, refreshGeneration = 0, searchGeneration = 0;
let songCount = 0, libraryLoaded = false, reloadLibrary = false;

function notify(message) {
  clearTimeout(toastTimer);
  $("toast").textContent = message;
  $("toast").hidden = false;
  toastTimer = setTimeout(() => { $("toast").hidden = true; }, 3200);
}

function connection(status, detail) {
  connected = status === "online";
  document.querySelector("main").hidden = !connected;
  document.querySelector("footer").hidden = !connected;
  $("pairing-error").hidden = connected;
  $("page-title").textContent = connected ? pages[page] : "Music2KTV";
  $("connection").classList.toggle("offline", !connected);
  if (connected) {
    $("connection").textContent = "已连接电视";
    return;
  }
  if ($("sheet").open) $("sheet").close("cancel");
  const offline = status === "offline";
  $("retry").hidden = !offline;
  $("connection-icon").setAttribute("href", offline ? "#icon-wifi" : "#icon-qr");
  $("connection").textContent = offline ? "连接中断" : status === "expired" ? "配对失效" : "等待扫码";
  $("connection-title").textContent = offline ? "暂时连不上电视" : status === "expired" ? "请重新扫码" : "扫描电视二维码";
  $("connection-detail").textContent = detail;
}

class ConnectionError extends Error {}

function handleConnectionError(error) {
  if (token && error instanceof ConnectionError) connection("offline", error.message);
}

async function api(path, method = "GET", body) {
  if (!token) throw new Error("请重新扫描电视二维码配对");
  const abort = new AbortController();
  const timer = setTimeout(() => abort.abort(), method === "GET" ? 10000 : 35000);
  try {
    const response = await fetch("/api/" + path, {
      method, headers: { Authorization: "Bearer " + token, "Content-Type": "application/json" },
      body: body === undefined ? undefined : JSON.stringify(body), signal: abort.signal, cache: "no-store",
    });
    if (response.status === 401) {
      token = "";
      saveStorage("sessionStorage", "ktv-pairing", "");
      const message = "配对已失效，请重新扫描电视二维码。";
      connection("expired", message);
      throw new Error(message);
    }
    const result = await response.json();
    if (!response.ok) {
      const error = new Error(result.error || "请求失败，请稍后重试");
      error.code = result.code || "request_failed";
      throw error;
    }
    return result;
  } catch (error) {
    if (error.name === "AbortError" || error instanceof TypeError || error instanceof SyntaxError) {
      const message = "请检查手机和电视是否在同一局域网，并确认电视上的手机点歌仍然开启。";
      throw new ConnectionError(method === "GET" ? message : "操作结果未知，重新连接后请先核对电视状态。");
    }
    throw error;
  } finally { clearTimeout(timer); }
}

function element(tag, text, className) {
  const node = document.createElement(tag);
  if (text != null) node.textContent = text;
  if (className) node.className = className;
  return node;
}

function button(text, action, className) {
  const node = element("button", text, className);
  node.type = "button";
  node.addEventListener("click", action);
  return node;
}

function sheet(title, detail, ok, edit = false, info = false) {
  const dialog = $("sheet");
  $("sheet-title").textContent = title;
  $("sheet-detail").textContent = detail;
  $("nickname").hidden = !edit;
  $("nickname").value = nickname;
  $("cancel").hidden = info;
  $("confirm").textContent = ok;
  dialog.returnValue = "cancel";
  dialog.showModal();
  $(edit ? "nickname" : info ? "confirm" : "cancel").focus();
  return new Promise((resolve) => {
    dialog.addEventListener("close", () => resolve(dialog.returnValue === "ok"), { once: true });
  });
}
$("cancel").addEventListener("click", () => $("sheet").close("cancel"));
$("confirm").addEventListener("click", () => $("sheet").close("ok"));

function updateNickname() {
  all("[data-nickname] span").forEach((label) => { label.textContent = nickname || "昵称选填"; });
}
all("[data-nickname]").forEach((node) => node.addEventListener("click", async () => {
  if (await sheet("点歌昵称", "只用于标注接下来点的歌，其他人也能看到。", "完成", true)) {
    nickname = $("nickname").value.trim();
    saveStorage("localStorage", "ktv-nickname", nickname);
    updateNickname();
  }
}));
updateNickname();

function setTheme(light) {
  document.documentElement.dataset.theme = light ? "light" : "dark";
  $("theme-name").textContent = light ? "浅色" : "深色";
  document.querySelector('meta[name="theme-color"]').content = light ? "#f4f1fb" : "#100d23";
}
setTheme(readStorage("localStorage", "ktv-theme") === "light");
$("theme").addEventListener("click", () => {
  setTheme(document.documentElement.dataset.theme !== "light");
  saveStorage("localStorage", "ktv-theme", document.documentElement.dataset.theme);
});
$("help").addEventListener("click", () => sheet("连接帮助", "手机和电视请连接同一局域网。换网后如果无法连接，请在电视上打开「手机点歌」，确认服务已开启，再扫描当前二维码。", "知道了", false, true));

function time(ms) {
  if (ms == null || ms < 0) return "--:--";
  const seconds = Math.floor(Math.max(0, ms || 0) / 1000);
  return String(Math.floor(seconds / 60)).padStart(2, "0") + ":" + String(seconds % 60).padStart(2, "0");
}

function setCover(node, id) {
  node.className = "cover v" + (id % 6);
}

function songRow(song, detail) {
  const row = element("article", null, "song");
  const art = element("span");
  setCover(art, song.songId ?? song.id);
  art.setAttribute("aria-hidden", "true");
  const info = element("div", null, "song-info");
  info.append(element("h3", song.title), element("p", detail));
  row.append(art, info);
  return row;
}

function empty(text, label, action) {
  const hint = element("div", text, "empty");
  hint.append(button(label, action, "primary"));
  return hint;
}

function markSong(node, position) {
  const label = position ? `✓ 第 ${position} 位` : "＋ 点歌";
  node.textContent = label;
  node.classList.toggle("marked", Boolean(position));
  node.setAttribute("aria-label", `${position ? "已点" : "点歌"} ${node.dataset.title}${position ? `，第 ${position} 位` : ""}`);
}

async function addSong(song, node) {
  await refresh();
  if (!connected) return;
  const position = positions.get(song.id);
  let allowDuplicate = false;
  if (position && !await sheet("再点一次？", `《${song.title}》已经在第 ${position} 位。再次点歌会追加到队尾。`, "再点一次")) return;
  if (position) allowDuplicate = true;
  let result;
  try {
    result = await api("queue", "POST", { songId: song.id, singer: nickname, allowDuplicate });
  } catch (error) {
    if (!(error?.code === "duplicate_queue" || error?.duplicate_queue)) throw error;
    if (!await sheet("再点一次？", `《${song.title}》已在队列中。确认追加到队尾？`, "再点一次")) return;
    result = await api("queue", "POST", { songId: song.id, singer: nickname, allowDuplicate: true });
  }
  markSong(node, result.position);
  notify(`已点《${song.title}》 · 第 ${result.position} 位`);
  await refresh();
}

function songResult(song) {
  const detail = [song.artist || "未知歌手", song.format, song.durationMs ? time(song.durationMs) : "", song.hasLyrics ? "歌词" : "", song.source].filter(Boolean).join(" · ");
  const row = songRow(song, detail);
  const node = button("", () => act(() => addSong(song, node)));
  node.dataset.songId = song.id;
  node.dataset.title = song.title;
  markSong(node, positions.get(song.id));
  row.append(node);
  return row;
}

async function search(append = false) {
  const generation = ++searchGeneration;
  const query = $("query").value.trim();
  const offset = append ? songCount : 0;
  const status = $("search-status");
  $("load-more").hidden = true;
  status.hidden = false;
  status.className = "";
  status.textContent = append ? "正在加载更多…" : query ? "正在搜索…" : "正在加载曲库…";
  if (!append) {
    $("song-list").replaceChildren();
    $("results").scrollTop = 0;
    $("search-count").textContent = query ? "搜索结果" : "全部歌曲";
    libraryLoaded = false;
  }
  try {
    const rows = await api(`songs?q=${encodeURIComponent(query)}&limit=${pageSize}&offset=${offset}`);
    if (generation !== searchGeneration || !token) return;
    songCount = offset + rows.length;
    $("song-list").append(...rows.map(songResult));
    if (query) $("search-count").textContent = `搜索结果 · ${songCount}${rows.length === pageSize ? "+" : ""} 首`;
    status.hidden = true;
    $("load-more").hidden = rows.length < pageSize;
    if (!songCount) {
      const noSongs = query ? empty("未找到歌曲，试试首字母", "清空搜索", () => {
        $("query").value = "";
        $("query").focus();
        search();
      }) : empty("曲库为空，请添加数据源或在扫描完成后刷新。", "添加数据源", () => showPage("sources"));
      if (!query) noSongs.append(button("刷新曲库", () => search()));
      $("song-list").append(noSongs);
    }
    libraryLoaded = true;
  } catch (error) {
    if (generation !== searchGeneration || !token) return;
    if (page === "songs") handleConnectionError(error);
    status.className = "error";
    status.replaceChildren(empty(error.message, "重新加载", () => search(append)));
  }
}

$("query").addEventListener("input", () => {
  clearTimeout(queryTimer);
  searchGeneration++;
  libraryLoaded = false;
  $("load-more").hidden = true;
  $("song-list").replaceChildren();
  $("search-status").hidden = false;
  $("search-status").textContent = "正在搜索…";
  queryTimer = setTimeout(() => search(), 250);
});
$("load-more").addEventListener("click", () => search(true));

function nextSong() {
  return queue.find((song) => song.id !== state.queueId);
}

function confirmRemoval(song, skip) {
  const next = nextSong();
  const suffix = song.id !== state.queueId ? "" : next ? `下一首是《${next.title}》。` : "队列中没有下一首。";
  return sheet(skip ? "切到下一首？" : "移除歌曲？", `${skip ? "即将切掉" : "将从队列移除"}《${song.title}》。${suffix}`, skip ? "切歌" : "移除");
}

function renderQueue() {
  const snapshot = JSON.stringify([queue, state.queueId]);
  if (snapshot === queueSnapshot) return;
  queueSnapshot = snapshot;
  positions = new Map();
  const next = nextSong();
  const list = $("queue-list");
  const focused = list.contains(document.activeElement) ? document.activeElement : null;
  const focusedId = Number(focused?.dataset.queueId);
  const previousIndex = focused ? Array.from(list.children).indexOf(focused.closest("article")) : -1;
  const scrollTop = list.scrollTop;
  list.replaceChildren();
  $("queue-count").textContent = queue.length;
  $("queue-title").textContent = `已点 ${queue.length} 首`;
  $("pending-count").textContent = `待唱 ${queue.filter((song) => song.id !== state.queueId).length} 首`;
  if (!queue.length) list.append(empty("还没有点歌", "去选歌", () => showPage("songs")));
  queue.forEach((song, index) => {
    if (!positions.has(song.songId)) positions.set(song.songId, index + 1);
    const current = song.id === state.queueId;
    const place = current ? "当前" : song === next ? "下一首" : `第 ${index + 1} 位`;
    const row = songRow(song, `${place} · ${song.singer ? song.singer + " 点" : song.artist || "未署名"}`);
    row.classList.toggle("current", current);
    const actions = element("div", null, "actions");
    if (!current && song !== next) {
      const top = button("置顶", () => act(async () => {
        await api(`queue/${song.id}/top`, "POST", {});
        await refresh();
        if (nextSong()?.id === song.id) notify(`《${song.title}》已排到下一首`);
      }), "cyan");
      top.dataset.queueAction = "top";
      actions.append(top);
    }
    const remove = button("移除", () => act(async () => {
      if (!await confirmRemoval(song, false)) return;
      await api("queue/" + song.id, "DELETE");
      notify(`已移除《${song.title}》`);
      await refresh();
    }));
    remove.dataset.queueAction = "remove";
    actions.append(remove);
    for (const node of actions.children) {
      node.dataset.queueId = song.id;
      node.setAttribute("aria-label", `${node.textContent} ${song.title}`);
    }
    row.append(actions);
    list.append(row);
  });
  all("[data-song-id]").forEach((node) => markSong(node, positions.get(Number(node.dataset.songId))));
  list.scrollTop = scrollTop;
  if (focused) {
    const sameRow = `[data-queue-id="${focusedId}"]`;
    const action = `[data-queue-action="${focused.dataset.queueAction}"]`;
    const sibling = list.children[Math.min(previousIndex, queue.length - 1)];
    (list.querySelector(sameRow + action) || list.querySelector(sameRow) ||
      sibling?.querySelector(action) || sibling?.querySelector("button") || list.querySelector("button")).focus();
  }
}

function updateButtons() {
  all("[data-control]").forEach((node) => {
    const needsCurrent = !["pause", "vocal", "vocal_strength"].includes(node.dataset.control);
    node.disabled = !queue.length || (needsCurrent && state.queueId == null);
  });
}

function renderPlayer() {
  const current = queue.find((song) => song.id === state.queueId);
  const song = current || queue[0];
  $("empty-player").hidden = Boolean(song);
  $("player").hidden = !song;
  $("playbar").hidden = !song || page === "tools";
  if (!song) return;
  const active = state.playing || state.buffering;
  const status = state.error || (state.buffering ? "正在缓冲…" : !current ? "将播放" : state.playing ? "正在唱" : "已暂停");
  const duration = time(state.positionMs) + " / " + time(state.durationMs);
  const download = state.downloadText || "";
  const artist = song.artist || "未知歌手";
  setCover($("bar-cover"), song.songId);
  setCover($("now-cover"), song.songId);
  const upcoming = nextSong();
  const next = current && upcoming ? "下一首 " + upcoming.title : "";
  $("bar-title").textContent = `${song.title} · ${song.singer ? song.singer + " 点" : artist}`;
  $("bar-status").textContent = [status, next || (current ? duration : ""), download].filter(Boolean).join(" · ");
  $("bar-pause").setAttribute("aria-label", active ? "暂停" : "播放");
  $("bar-pause").querySelector("use").setAttribute("href", active ? "#icon-pause" : "#icon-play");
  $("pause").textContent = active ? "暂停" : "播放";
  $("now-title").textContent = song.title;
  $("now-artist").textContent = [artist, download].filter(Boolean).join(" · ");
  $("now-artist").classList.toggle("error", Boolean(state.downloadError));
  $("next-title").hidden = !current && queue.length === 1;
  $("next-title").textContent = current ? "下一首　" + (upcoming?.title || "暂无") : queue[1] ? "随后播放　" + queue[1].title : "";
  $("time").textContent = duration;
  $("play-state").textContent = status;
  $("play-state").classList.toggle("error", Boolean(state.error));
  all("progress").forEach((node) => { node.value = state.durationMs > 0 ? state.positionMs / state.durationMs : 0; });
  const strength = Math.round(state.vocalStrength * 100);
  $("mode").textContent = (state.vocalStatus || (state.vocalCut ? "消人声准备中" : "原唱")) + (state.vocalCut ? ` · ${strength}%` : "");
  $("vocal-strength").textContent = `消人声 · ${strength === 75 ? "轻度" : "标准"} ${strength}%`;
  $("vocal-strength").title = "切换为" + (strength === 75 ? "标准 100%" : "轻度 75%");
  $("offset").textContent = `偏移 ${state.lyricOffsetMs > 0 ? "+" : ""}${state.lyricOffsetMs} ms · 正值提前`;
}

async function refresh() {
  const generation = ++refreshGeneration;
  try {
    const snapshot = await Promise.all([api("state"), api("queue")]);
    if (generation !== refreshGeneration || !token) return;
    [state, queue] = snapshot;
    const controls = state.controls;
    if (!controls || !Array.isArray(controls.vocalStrengths) || controls.vocalStrengths.length !== 2) throw new Error("电视控制参数无效，请更新后重试");
    $("nickname").maxLength = controls.maxNicknameLength;
    nickname = nickname.slice(0, controls.maxNicknameLength);
    $("source-form").elements.name.maxLength = controls.maxSourceNameLength;
    const port = $("source-form").elements.port;
    if (port.value === port.defaultValue) port.value = controls.smbDefaultPort;
    port.defaultValue = controls.smbDefaultPort;
    all('[data-control="seek"], [data-control="offset"]').forEach((node) => {
      const direction = Math.sign(Number(node.dataset.delta));
      const offset = node.dataset.control === "offset";
      const step = offset ? controls.lyricOffsetStepMs : controls.seekStepMs;
      node.textContent = offset ? `${direction < 0 ? "−" : "+"}${step}ms` : `${direction < 0 ? "快退" : "快进"} ${step / 1000} 秒`;
    });
    updateNickname();
  } catch (error) {
    if (generation !== refreshGeneration || !token) return;
    connection("offline", error.message);
    throw error;
  }
  const joined = !connected;
  if (joined) connection("online");
  renderQueue();
  renderPlayer();
  updateButtons();
  if (joined && !libraryLoaded) search();
  if (joined && page === "sources") loadSources();
}

async function act(task) {
  if (busy || !connected) return;
  busy = true;
  refreshGeneration++;
  document.body.setAttribute("aria-busy", "true");
  try {
    await task();
  } catch (error) {
    if (connected) handleConnectionError(error);
    notify(error.message);
    if (connected && token) {
      try { await refresh(); } catch (syncError) { notify(syncError.message); }
    }
  } finally {
    busy = false;
    document.body.removeAttribute("aria-busy");
  }
}

async function poll(initial = false) {
  clearTimeout(pollTimer);
  if (!token || $("retry").disabled) return;
  if ((initial || !document.hidden) && !busy) {
    $("retry").disabled = true;
    try { await refresh(); } catch (error) { if (token && connected) notify(error.message); }
    finally { $("retry").disabled = false; }
  }
  if (token) pollTimer = setTimeout(poll, 2000);
}
$("retry").addEventListener("click", () => poll(true));
document.addEventListener("visibilitychange", () => { if (!document.hidden) poll(); });
window.addEventListener("hashchange", () => {
  if (new URLSearchParams(location.hash.slice(1)).has("token")) location.reload();
});
$("queue-refresh").addEventListener("click", () => act(refresh));

function showPage(next) {
  page = next;
  $("page-title").textContent = pages[page];
  all("main > section").forEach((section) => { section.hidden = section.id !== page; });
  all("[data-tab]").forEach((tab) => {
    if (tab.dataset.tab === (page === "sources" ? "more" : page)) tab.setAttribute("aria-current", "page");
    else tab.removeAttribute("aria-current");
  });
  $("playbar").hidden = !queue.length || page === "tools";
  if (page === "sources") loadSources();
  if (page === "songs" && (reloadLibrary || !songCount)) {
    reloadLibrary = false;
    search();
  }
}
all("[data-tab], [data-page]").forEach((node) => node.addEventListener("click", () => showPage(node.dataset.tab || node.dataset.page)));

all("[data-control]").forEach((node) => node.addEventListener("click", () => act(async () => {
  let control = node.dataset.control;
  const controls = state.controls;
  const delta = node.dataset.delta ? Number(node.dataset.delta) : 0;
  let body = node.dataset.delta ? { deltaMs: Math.sign(delta) * (control === "offset" ? controls.lyricOffsetStepMs : controls.seekStepMs) } : {};
  if (control === "next") {
    const current = queue.find((song) => song.id === state.queueId);
    if (!current || !await confirmRemoval(current, true)) return;
    body = { queueId: current.id };
  }
  if (control === "pause") {
    if (state.playing || state.buffering) body = { paused: true };
    else control = "play";
  }
  if (control === "vocal_strength") {
    const strengths = controls.vocalStrengths;
    body = { strength: state.vocalStrength === strengths[0] ? strengths[1] : strengths[0] };
  }
  await api("control/" + control, "POST", body);
  await refresh();
  if (control.startsWith("lyrics")) notify("已发送歌词更新请求");
})));

function sourceTypeChanged() {
  const type = $("source-type").value;
  all("[data-types]").forEach((node) => {
    node.hidden = !node.dataset.types.split(" ").includes(type);
    node.querySelectorAll("input").forEach((input) => { input.disabled = node.hidden; });
  });
  $("volume-help").hidden = type !== "local";
}
$("source-type").addEventListener("change", sourceTypeChanged);
sourceTypeChanged();

async function loadSources() {
  if ($("sources-refresh").disabled) return;
  $("sources-refresh").disabled = true;
  const list = $("source-list");
  list.textContent = "正在加载数据源…";
  try {
    const data = await api("sources");
    list.replaceChildren();
    if (!data.sources.length) list.append(element("p", "添加一个数据源，把音乐带进来。", "empty"));
    data.sources.forEach((source) => {
      const row = songRow({ id: source.id, title: source.name }, `${source.type} · ${source.songCount} 首${source.error ? " · " + source.error : ""}`);
      const scan = button("扫描", async () => {
        scan.disabled = true;
        try {
          await api(`sources/${source.id}/scan`, "POST", {});
          reloadLibrary = true;
          notify("已开始扫描，稍后刷新查看");
        } catch (error) {
          handleConnectionError(error);
          notify(error.message);
        }
        finally { scan.disabled = false; }
      });
      row.append(scan);
      list.append(row);
    });
    $("volumes").replaceChildren();
    data.volumes.forEach((volume) => {
      const option = element("option", volume.name);
      option.value = volume.path;
      $("volumes").append(option);
    });
  } catch (error) {
    if (page === "sources") handleConnectionError(error);
    list.textContent = error.message;
  }
  finally { $("sources-refresh").disabled = false; }
}
$("sources-refresh").addEventListener("click", loadSources);
$("source-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const form = event.currentTarget;
  const submit = form.querySelector("button[type=submit]");
  if (submit.disabled) return;
  submit.disabled = true;
  $("source-result").textContent = "正在测试连接…";
  try {
    const values = Object.fromEntries(new FormData(form));
    if (values.type === "smb") values.port = Number(values.port || state.controls.smbDefaultPort);
    await api("sources", "POST", values);
    form.elements.password.value = "";
    $("source-result").textContent = "已添加，电视正在扫描歌曲。";
    reloadLibrary = true;
    await loadSources();
  } catch (error) {
    handleConnectionError(error);
    $("source-result").textContent = error.message;
  }
  finally { submit.disabled = false; }
});

if (token) poll(true);
else connection("waiting", "请在电视上打开「手机点歌」并开启服务。手机与电视连接同一局域网后，用相机扫描电视二维码，在浏览器中打开即可点歌。");
