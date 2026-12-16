"use strict";

const $ = (id) => document.getElementById(id);
const readStorage = (storage, key) => { try { return window[storage].getItem(key) || ""; } catch { return ""; } };
const saveStorage = (storage, key, value) => { try { window[storage].setItem(key, value); } catch { /* 浏览器禁用存储时，本次页面仍可操作。 */ } };
const fragmentToken = new URLSearchParams(location.hash.slice(1)).get("token");
let token = fragmentToken || readStorage("sessionStorage", "ktv-pairing");
if (fragmentToken) {
  saveStorage("sessionStorage", "ktv-pairing", fragmentToken);
  history.replaceState(null, "", location.pathname);
}
$("nickname").value = readStorage("localStorage", "ktv-nickname");
$("nickname").addEventListener("input", () => saveStorage("localStorage", "ktv-nickname", $("nickname").value));
let toastTimer, queryTimer, searchGeneration = 0, songs = [], queueSnapshot = "";

function notify(message) {
  clearTimeout(toastTimer);
  $("toast").textContent = message;
  $("toast").hidden = false;
  toastTimer = setTimeout(() => { $("toast").hidden = true; }, 3200);
}
function connection(ok, message) {
  $("connection").textContent = message || (ok ? "已连接电视" : "连接中断");
  $("connection").classList.toggle("offline", !ok);
}
async function api(path, method = "GET", body) {
  if (!token) throw new Error("请重新扫描电视二维码配对");
  const abort = new AbortController();
  const timer = setTimeout(() => abort.abort(), 35000);
  try {
    const response = await fetch("/api/" + path, {
      method, headers: { Authorization: "Bearer " + token, "Content-Type": "application/json" },
      body: body === undefined ? undefined : JSON.stringify(body), signal: abort.signal, cache: "no-store",
    });
    const result = await response.json();
    if (response.status === 401) {
      token = "";
      saveStorage("sessionStorage", "ktv-pairing", "");
      $("pairing-error").hidden = false;
      connection(false, "请重新扫码");
    }
    if (!response.ok) throw new Error(result.error || "请求失败");
    connection(true);
    return result;
  } catch (error) {
    if (error.name === "AbortError" || error instanceof TypeError) {
      connection(false);
      throw new Error("无法连接电视，请检查网络或服务是否开启");
    }
    throw error;
  } finally { clearTimeout(timer); }
}
async function act(button, task) {
  if (button.disabled) return;
  button.disabled = true;
  try { await task(); } catch (error) { notify(error.message); } finally { button.disabled = false; }
}
function element(tag, text, className) {
  const node = document.createElement(tag);
  if (text != null) node.textContent = text;
  if (className) node.className = className;
  return node;
}
function button(text, action) {
  const node = element("button", text);
  node.type = "button";
  node.addEventListener("click", () => act(node, action));
  return node;
}
function time(ms) {
  const seconds = Math.floor(Math.max(0, ms || 0) / 1000);
  return String(Math.floor(seconds / 60)).padStart(2, "0") + ":" + String(seconds % 60).padStart(2, "0");
}
function formatSpeed(bps) {
  if (bps === null || bps === undefined) return "";
  if (bps <= 0) return "0 KB/s";
  if (bps >= 1024 * 1024) return (bps / (1024 * 1024)).toFixed(1) + " MB/s";
  if (bps >= 10 * 1024) return Math.round(bps / 1024) + " KB/s";
  return Math.max(0.1, bps / 1024).toFixed(1) + " KB/s";
}
// 持续下载状态：与原生端 DownloadProgress 一致——先判完整缓存，再看速率。
// null 表示没有下载会话（本地曲目等），0 表示有会话但此刻无传输。
function downloadStatus(state) {
  if (state.downloadError) return { text: "缓存未完成 · " + state.downloadError, warn: true };
  // 完整缓存必须优先：此时 downloadBytesPerSec 已经为 null（没有网络会话），
  // 若先判速率会把“已缓存”整条吞掉，用户看到的是没有任何下载提示。
  if (state.songBytes > 0 && state.cachedBytes >= state.songBytes) return { text: "已缓存", warn: false };
  var speed = formatSpeed(state.downloadBytesPerSec);
  if (!speed) return null;
  return { text: "下载 " + speed, warn: false };
}
function songRow(song, detail) {
  const row = element("article", null, "song glass");
  const cover = element("span", "♪", "cover");
  cover.setAttribute("aria-hidden", "true");
  const info = element("div", null, "song-info");
  info.append(element("h3", song.title), element("p", detail));
  row.append(cover, info);
  return row;
}
async function search(append = false) {
  const generation = ++searchGeneration;
  const offset = append ? songs.length : 0;
  const rows = await api("songs?q=" + encodeURIComponent($("query").value.trim()) + "&limit=100&offset=" + offset);
  if (generation !== searchGeneration) return;
  songs = append ? songs.concat(rows) : rows;
  $("song-list").replaceChildren();
  $("search-count").textContent = "已显示 " + songs.length + " 首";
  $("more").hidden = rows.length < 100;
  if (!songs.length) $("song-list").append(element("p", "还没有匹配歌曲。试试拼音首字母，或到数据源中导入音乐。", "empty"));
  for (const song of songs) {
    const row = songRow(song, (song.artist || "未知歌手") + " · " + song.format + (song.hasLyrics ? " · 内嵌歌词" : ""));
    row.append(button("+ 点歌", async () => {
      const result = await api("queue", "POST", { songId: song.id, singer: $("nickname").value.trim() });
      notify("已点《" + song.title + "》，排在第 " + result.position + " 位");
      await refresh();
    }));
    $("song-list").append(row);
  }
}
async function refresh() {
  if (!token || document.hidden) return;
  const [state, queue] = await Promise.all([api("state"), api("queue")]);
  $("now-title").textContent = state.title || "还未开始";
  const speedText = formatSpeed(state.downloadBytesPerSec);
  const status = downloadStatus(state);
  const base = state.error || (state.buffering ? (speedText ? "正在缓冲 · " + speedText : "正在缓冲…") : state.artist || "从曲库中点一首喜欢的歌");
  $("now-artist").textContent = status ? base + " · " + status.text : base;
  $("now-artist").className = status && status.warn ? "warn" : "";
  $("pause").textContent = state.playing ? "暂停" : "播放";
  // 下载、准备与失败均以播放器状态为准，不能仅凭偏好开关认定伴奏已经生效。
  const vocalStatus = state.vocalStatus || (state.vocalCut ? "消人声准备中" : "原唱");
  const strength = Number(state.vocalStrength);
  const strengthLabel = state.vocalCut && (strength === 0.75 || strength === 1)
    ? " · " + Math.round(strength * 100) + "%"
    : "";
  $("mode").textContent = vocalStatus + strengthLabel;
  const shownStrength = strength === 0.75 || strength === 1 ? strength : 1;
  const nextStrength = shownStrength === 1 ? 0.75 : 1;
  $("vocal-strength").textContent = "消人声强度 · " + (shownStrength === 0.75 ? "轻度 75%" : "标准 100%");
  $("vocal-strength").title = "切换为" + (nextStrength === 0.75 ? "轻度 75%" : "标准 100%");
  $("vocal-strength").dataset.nextStrength = String(nextStrength);
  $("time").textContent = time(state.positionMs) + " / " + time(state.durationMs);
  $("offset").textContent = "偏移 " + state.lyricOffsetMs + "ms · 正值提前";
  $("queue-count").textContent = queue.length;
  const snapshot = JSON.stringify([queue, state.queueId]);
  if (snapshot === queueSnapshot) return;
  queueSnapshot = snapshot;
  $("queue-list").replaceChildren();
  if (!queue.length) $("queue-list").append(element("p", "歌单还空着，去点一首吧。", "empty"));
  queue.forEach((song, index) => {
    const current = song.id === state.queueId;
    const row = songRow(song, (current ? "当前演唱 · " : "第 " + (index + 1) + " 首 · ") + (song.singer || "电视") + " 点");
    const actions = element("div", null, "actions");
    if (index > 0 && !current) actions.append(button("置顶", async () => { await api("queue/" + song.id + "/top", "POST", {}); await refresh(); }));
    actions.append(button("移除", async () => {
      if (current && !confirm("移除正在演唱的歌曲并进入下一首？")) return;
      await api("queue/" + song.id, "DELETE"); await refresh();
    }));
    row.append(actions);
    $("queue-list").append(row);
  });
}

document.querySelectorAll("[data-tab]").forEach((tab) => tab.addEventListener("click", () => {
  document.querySelectorAll("main>section").forEach((section) => { section.hidden = section.id !== tab.dataset.tab; });
  document.querySelectorAll("[data-tab]").forEach((item) => item.setAttribute("aria-selected", String(item === tab)));
  const task = tab.dataset.tab === "sources" ? loadSources : refresh;
  task().catch((error) => notify(error.message));
}));
document.querySelectorAll("[data-control]").forEach((node) => node.addEventListener("click", () => act(node, async () => {
  const control = node.dataset.control;
  if (control === "next" && !confirm("确定切换到下一首？")) return;
  await api("control/" + control, "POST", node.dataset.delta ? { deltaMs: Number(node.dataset.delta) } : {});
  await refresh();
  if (control.startsWith("lyrics")) notify("已发送歌词更新请求");
})));
$("query").addEventListener("input", () => {
  clearTimeout(queryTimer);
  searchGeneration++;
  queryTimer = setTimeout(() => search().catch((error) => notify(error.message)), 250);
});
$("more").addEventListener("click", () => act($("more"), () => search(true)));
$("queue-refresh").addEventListener("click", () => act($("queue-refresh"), refresh));
$("vocal-strength").addEventListener("click", () => act($("vocal-strength"), async () => {
  const strength = Number($("vocal-strength").dataset.nextStrength || "0.75");
  await api("control/vocal_strength", "POST", { strength });
  await refresh();
}));

function sourceTypeChanged() {
  const type = $("source-type").value;
  document.querySelectorAll("[data-types]").forEach((node) => {
    node.hidden = !node.dataset.types.split(" ").includes(type);
    node.querySelectorAll("input").forEach((input) => { input.disabled = node.hidden; });
  });
  $("volume-help").hidden = type !== "local";
}
$("source-type").addEventListener("change", sourceTypeChanged);
sourceTypeChanged();
async function loadSources() {
  const data = await api("sources");
  $("source-list").replaceChildren();
  if (!data.sources.length) $("source-list").append(element("p", "添加一个数据源，把音乐带进来。", "empty"));
  data.sources.forEach((source) => {
    const row = songRow({ title: source.name }, source.type + " · " + source.songCount + " 首" + (source.error ? " · " + source.error : ""));
    row.append(button("扫描", async () => { await api("sources/" + source.id + "/scan", "POST", {}); notify("已开始扫描，稍后刷新查看"); }));
    $("source-list").append(row);
  });
  $("volumes").replaceChildren();
  data.volumes.forEach((volume) => {
    const option = element("option", volume.name);
    option.value = volume.path;
    $("volumes").append(option);
  });
}
$("sources-refresh").addEventListener("click", () => act($("sources-refresh"), loadSources));
$("source-form").addEventListener("submit", (event) => {
  event.preventDefault();
  const form = event.currentTarget;
  act(form.querySelector("button[type=submit]"), async () => {
    $("source-result").textContent = "正在测试连接…";
    try {
      const values = Object.fromEntries(new FormData(form));
      if (values.type === "smb") values.port = Number(values.port || 445);
      await api("sources", "POST", values);
      form.elements.password.value = "";
      $("source-result").textContent = "已添加，电视正在扫描歌曲。";
      await loadSources();
      await search();
    } catch (error) { $("source-result").textContent = error.message; throw error; }
  });
});

async function poll() {
  try { await refresh(); } catch { connection(false, token ? "连接中断" : "请重新扫码"); }
  setTimeout(poll, 2000);
}
if (token) {
  search().catch((error) => notify(error.message));
  poll();
} else {
  $("pairing-error").hidden = false;
  connection(false, "等待扫码配对");
}
