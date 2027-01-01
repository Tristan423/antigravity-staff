"use strict";

const $ = id => document.getElementById(id);
const canvas = $("frame"), ctx = canvas.getContext("2d");
const fields = ["x", "y", "width", "height"];
const presets = {
  production_panel: "生产面板", prod_item: "商品 / 钉子", free_slot: "空槽", next_arrow: "下一座",
  network_retry: "网络重试", close_x: "关闭弹窗", daily_bonus: "每日奖励", tax_bubble: "税收气泡"
};
let token = "", catalog, current, picture, outline, origin, analysis, observer, busy = false;
let session = new AbortController();
const sampleURL = id => "/frames/" + id;
const clock = ms => new Date(ms).toLocaleTimeString("zh-CN", {hour12: false});
const stateNames = {
  RECOVERY: "异常恢复", POPUP_CLEAR: "关闭弹窗", TIMED_REWARD: "领取奖励",
  PRODUCTION_CYCLE: "生产排程", COOLDOWN_SLEEP: "冷却等待", UNKNOWN: "未识别，等待"
};
const activeName = () => $("name").value || $("custom").value.trim();

function disconnect() {
  session.abort();
  session = new AbortController();
  token = $("token").value = "";
  observer?.disconnect();
  current = picture = catalog = analysis = origin = outline = null;
  canvas.width = canvas.height = 0;
  $("workspace").hidden = $("logout").hidden = $("message").hidden = true;
  $("login").hidden = false;
  $("film").replaceChildren();
  $("name").replaceChildren();
  $("custom").value = "";
  for (const id of ["meta", "score", "hits", "json", "drafts", "message"]) $(id).textContent = "";
}

async function api(path, method = "GET", body, asImage = false) {
  const response = await fetch("/v1/admin" + path, {
    method, headers: {Authorization: "Bearer " + token, ...(body && {"Content-Type": "application/json"})},
    body: body ? JSON.stringify(body) : undefined, signal: session.signal,
    cache: "no-store", credentials: "omit", redirect: "error"
  });
  if (response.status === 401 || response.status === 403) {
    disconnect();
    throw Error("鉴权失败，请核对服务端 API Token。");
  }
  if (!response.ok) {
    const detail = (await response.json().catch(() => ({}))).detail;
    throw Error(typeof detail === "string" ? detail : "操作失败，请检查输入或刷新样张。");
  }
  if (response.status === 204) return;
  return asImage ? response.blob() : response.json();
}

async function run(task) {
  if (busy) return;
  busy = true;
  $("message").hidden = true;
  $("busy").hidden = false;
  $("workspace").inert = true;
  try { await task(); }
  catch (error) {
    if (error.name !== "AbortError") {
      $("message").textContent = error instanceof TypeError ? "连接中断，请检查网络并刷新。" : error.message;
      $("message").hidden = false;
    }
  } finally {
    busy = false;
    $("workspace").inert = false;
    $("busy").hidden = true;
  }
}

async function imageFor(frame) {
  const blob = await api(sampleURL(frame.id), "GET", null, true);
  const url = URL.createObjectURL(blob);
  try {
    const image = new Image();
    image.alt = "";
    image.src = url;
    await image.decode();
    return image;
  } finally { URL.revokeObjectURL(url); }
}

function filmstrip() {
  observer?.disconnect();
  $("film").replaceChildren();
  observer = new IntersectionObserver(entries => {
    for (const item of entries) {
      if (!item.isIntersecting) continue;
      observer.unobserve(item.target);
      const slot = item.target;
      const frame = catalog.frames.find(f => f.id === slot.dataset.id);
      if (frame?.width) imageFor(frame).then(image => slot.replaceChildren(image))
        .catch(() => { slot.textContent = "无法预览"; });
    }
  }, {root: $("film")});
  for (const frame of catalog.frames) {
    const button = document.createElement("button");
    const slot = document.createElement("span");
    slot.className = "thumb";
    slot.dataset.id = button.dataset.id = frame.id;
    slot.textContent = frame.width ? "…" : "无效样张";
    button.append(slot, clock(frame.timestamp_ms));
    button.onclick = () => run(() => select(frame));
    $("film").append(button);
    observer.observe(slot);
  }
}

function templateOptions() {
  const previous = $("name").value;
  const list = new Set([...Object.keys(presets), ...catalog.live, ...catalog.drafts]);
  $("name").replaceChildren();
  for (const name of list) {
    const title = presets[name] ? presets[name] + " · " + name : name;
    $("name").add(new Option(title, name));
  }
  $("name").add(new Option("自定义名称", ""));
  if (list.has(previous)) $("name").value = previous;
  $("drafts").textContent = catalog.drafts.length
    ? "仅供离线回放的草稿：" + catalog.drafts.join("、")
    : "草稿只参与离线回放，不影响在线操作。";
  displayROI();
}

function displayROI() {
  if (analysis) reset();
  $("custom").hidden = Boolean($("name").value);
  const roi = catalog.templates.find(t => t.name === activeName())?.roi;
  $("roi").textContent = roi ? "虚线框为搜索区域，请在框内选择。" : "搜索整张画面。";
  draw();
}

async function refresh(preferred = current?.id) {
  catalog = await api("/frames");
  $("workspace").hidden = $("logout").hidden = false;
  $("login").hidden = true;
  const {configured, enabled, limit, frames, live} = catalog;
  const full = configured && frames.length >= limit;
  $("state").textContent = !configured ? "未配置保存目录" : !enabled ? "已暂停保存" : full ? "样张已满" : "样张保存已开启";
  $("counts").textContent = "样张 " + frames.length + " / " + limit + "　在线模板 " + live.length;
  $("toggle").disabled = !configured;
  $("toggle").textContent = enabled ? "暂停保存" : "开启保存";
  $("hint").textContent = !configured ? "请在服务端设置 DEBUG_SAVE_FRAMES_DIR 和正数上限。"
    : full ? "请先清理废片，已有样张不会自动覆盖。" : "开关只影响新样张。服务重启后恢复配置。";
  $("empty").hidden = frames.length > 0;
  $("studio").hidden = frames.length === 0;
  filmstrip();
  templateOptions();
  await select(frames.find(f => f.id === preferred) || frames[0]);
}

function reset() {
  origin = outline = analysis = null;
  $("result").hidden = $("score").hidden = true;
  for (const field of fields) $(field).value = "";
  $("caption").textContent = "在图上拖动框选，或直接离线回放。";
  draw();
}

async function select(frame) {
  current = frame;
  picture = null;
  reset();
  canvas.hidden = true;
  $("broken").hidden = false;
  $("replay").disabled = true;
  if (!frame) return;
  $("position").textContent = (catalog.frames.indexOf(frame) + 1) + " / " + catalog.frames.length;
  for (const button of $("film").children) {
    const selected = button.dataset.id === frame.id;
    button.setAttribute("aria-pressed", String(selected));
    if (selected) button.scrollIntoView({block: "nearest", inline: "nearest"});
  }
  $("meta").textContent = new Date(frame.timestamp_ms).toLocaleDateString("zh-CN") + " " +
    clock(frame.timestamp_ms) + " · " + frame.width + "×" + frame.height + " · " +
    Math.ceil(frame.bytes / 1024) + " KB";
  if (!frame.width) return;
  const image = await imageFor(frame);
  if (current !== frame) return;
  picture = image;
  canvas.width = picture.naturalWidth;
  canvas.height = picture.naturalHeight;
  canvas.classList.toggle("portrait", canvas.height > canvas.width);
  canvas.hidden = false;
  $("broken").hidden = true;
  $("replay").disabled = false;
  draw();
}

function rect(box, color, width) {
  const [x,y,r,b] = box;
  ctx.strokeStyle = color;
  ctx.lineWidth = width;
  ctx.strokeRect(x*canvas.width, y*canvas.height, (r-x)*canvas.width, (b-y)*canvas.height);
}

function actionMark(action, scale) {
  const to = action.end || action.pos;
  if (!to) return;
  const [x,y] = [to[0]*canvas.width, to[1]*canvas.height];
  ctx.strokeStyle = ctx.fillStyle = "#ffac42";
  ctx.lineWidth = 2.5*scale;
  if (action.start) {
    const a = action.start[0]*canvas.width, b = action.start[1]*canvas.height;
    const angle = Math.atan2(y-b, x-a);
    ctx.beginPath(); ctx.moveTo(a,b); ctx.lineTo(x,y); ctx.stroke();
    ctx.beginPath(); ctx.moveTo(x,y);
    for (const delta of [-.52,.52]) ctx.lineTo(x-12*scale*Math.cos(angle+delta), y-12*scale*Math.sin(angle+delta));
    ctx.closePath(); ctx.fill();
  } else {
    ctx.beginPath(); ctx.arc(x,y,7*scale,0,Math.PI*2); ctx.stroke();
  }
}

function draw() {
  $("roi").hidden = Boolean(analysis);
  $("save").disabled = !picture || !outline || outline.width < 4 || outline.height < 4;
  if (!picture) return;
  ctx.drawImage(picture, 0, 0);
  const scale = canvas.width / Math.max(1, canvas.clientWidth);
  if (analysis) {
    for (const hit of analysis.matches) rect(hit.bbox_norm, "#51ffa2", 2*scale);
    for (const action of analysis.decision.actions) actionMark(action, scale);
    return;
  }
  const roi = catalog.templates.find(t => t.name === activeName())?.roi;
  if (roi) {
    ctx.setLineDash([4*scale, 4*scale]);
    rect(roi, "#fff", 1.5*scale);
    ctx.setLineDash([]);
  }
  if (outline) {
    const {x,y,width,height} = outline;
    ctx.fillStyle = "rgba(0,20,22,.52)";
    ctx.fillRect(0,0,canvas.width,canvas.height);
    ctx.drawImage(picture,x,y,width,height,x,y,width,height);
    ctx.strokeStyle = "#7efbc2";
    ctx.lineWidth = 2*scale;
    ctx.strokeRect(x,y,width,height);
    $("caption").textContent = "已选 " + width + " × " + height + " 像素，可在下方微调。";
  }
}

function point(event) {
  const r = canvas.getBoundingClientRect();
  const pos = n => Math.max(0, Math.min(1,n));
  return [Math.round(pos((event.clientX-r.left)/r.width)*canvas.width),
          Math.round(pos((event.clientY-r.top)/r.height)*canvas.height)];
}
function drag(event) {
  if (!origin || origin.id !== event.pointerId) return;
  const [x,y] = point(event);
  outline = {x: Math.min(x, origin.x), y: Math.min(y, origin.y),
             width: Math.abs(x-origin.x), height: Math.abs(y-origin.y)};
  for (const f of fields) $(f).value = outline[f];
  draw();
}
canvas.onpointerdown = e => {
  if (!e.isPrimary || e.button !== 0 || !picture) return;
  reset();
  const [x,y] = point(e);
  origin = {id: e.pointerId,x,y};
  canvas.setPointerCapture(e.pointerId);
};
canvas.onpointermove = drag;
canvas.onpointerup = e => { if (e.isPrimary) { drag(e); origin = null; } };
canvas.onpointercancel = () => reset();
for (const f of fields) $(f).oninput = () => {
  analysis = null;
  $("result").hidden = $("score").hidden = true;
  const o = Object.fromEntries(fields.map(k => [k, $(k).valueAsNumber]));
  outline = fields.every(k => Number.isInteger(o[k]) && o[k] >= 0)
    && o.x + o.width <= canvas.width && o.y + o.height <= canvas.height ? o : null;
  if (!outline) $("caption").textContent = "请补全选框，确保在原图范围内。";
  draw();
};
$("save").onclick = () => run(async () => {
  const name = activeName();
  if (!/^[a-z][a-z0-9_]{0,47}$/.test(name)) throw Error("名称应为 1 至 48 位小写字母、数字或下划线，以字母开头。");
  const replace = catalog.drafts.includes(name);
  if (replace && !confirm("替换现有草稿 " + name + "？旧版本会保留在服务器。")) return;
  const result = await api(sampleURL(current.id) + "/templates", "POST", {...outline, name, replace});
  if (!replace) catalog.drafts.push(name);
  templateOptions();
  $("name").value = name;
  displayROI();
  $("score").hidden = false;
  $("score").textContent = name + " 已保存。同图得分 " + result.score.toFixed(3) +
    "，阈值 " + result.threshold + "。请另选样张回放，核对是否误识别。";
});
$("replay").onclick = () => run(async () => {
  reset();
  analysis = await api(sampleURL(current.id) + "/replay", "POST");
  draw();
  $("result").hidden = false;
  const label = analysis.decision.state_label;
  $("decision").textContent = stateNames[label] || label;
  $("warning").hidden = !analysis.default_drag_origin;
  $("warning").textContent = analysis.default_drag_origin
    ? "未识别到商品，当前脚本使用了固定拖拽起点。请补采商品模板，核对前不要启动自动循环。" : "";

  $("hits").textContent = analysis.matches.map(m => m.name + "　" + m.score.toFixed(3)).join("\n")
    || "没有模板命中。可先框选一个特征保存，再换图验证。";
  $("json").textContent = JSON.stringify(analysis.decision, null, 2);
  $("caption").textContent = analysis.matches.length + " 个命中 · " + $("decision").textContent + " · 仅模拟";
});
$("toggle").onclick = () => run(async () => {
  await api("/capture", "PUT", {enabled: !catalog.enabled});
  await refresh();
});
$("delete").onclick = () => run(async () => {
  if (!confirm("永久删除 " + $("meta").textContent + " 的这张样张？")) return;
  await api(sampleURL(current.id), "DELETE");
  await refresh();
});
$("refresh").onclick = () => run(() => refresh());
$("clear").onclick = reset;
$("name").onchange = displayROI;
$("custom").oninput = displayROI;
$("login").onsubmit = event => {
  event.preventDefault();
  run(async () => {
    if (!window.isSecureContext) throw Error("请通过 HTTPS 连接控制台。");
    token = $("token").value.trim();
    $("token").value = "";
    if (!token) throw Error("请输入令牌。");
    await refresh();
  });
};
$("logout").onclick = disconnect;
$("message").onclick = () => { $("message").hidden = true; };
window.addEventListener("pagehide", disconnect);
window.addEventListener("resize", draw);
