import { useEffect, useRef, useState } from "react";
import { createRoot } from "react-dom/client";
import {
  Box, CircleAlert, Download, Eye, File, FolderOpen, Hand, KeyRound, Pencil, Plus, Power,
  RefreshCw, RotateCw, Smartphone, SmartphoneNfc, Trash2, Upload, X, Link2, Unlink,
  CircleCheck, Copy, Timer, QrCode,
} from "lucide-react";
import { QRCodeSVG } from "qrcode.react";
import { Screen } from "./screen.jsx";
import { isAdb, supports } from "../devices.mjs";
import "./app.css";

const limit = 8 << 20;
const capabilities = {
  info: "设备信息", tree: "界面树", screenshot: "截图", apps: "应用列表", input: "输入",
  tap: "点按", swipe: "滑动", key: "按键", open: "打开应用",
};

function PairDevice({ paired, close }) {
  const [ticket, setTicket] = useState(null);
  const [busy, setBusy] = useState(true);
  const [error, setError] = useState("");
  const [copied, setCopied] = useState(false);
  const [manual, setManual] = useState(false);
  const [now, setNow] = useState(Date.now);
  const active = useRef(null);
  const input = useRef();

  useEffect(() => {
    let current, timer, ended = false, refreshing = false;
    const cancel = id => api("/pairing/" + id, "DELETE").catch(() => {});
    function accept(data, start) {
      if (ended) {
        if (data.status === "pending") cancel(data.id);
        return;
      }
      if (data.status === "paired") {
        current = null;
        paired();
        return;
      }
      const deadline = start + (data.expires_at - data.server_time) * 1000;
      current = { ...data, deadline };
      setNow(Date.now());
      setTicket(current);
      setError("");
      timer = setTimeout(poll, 1000);
    }
    async function poll() {
      const before = current;
      if (!before || ended || refreshing) return;
      try {
        const data = await api("/pairing/" + before.id);
        if (ended || refreshing || current !== before) return;
        if (data.status === "paired") return accept(data);
        setError("");
        if (data.status === "expired") {
          setTicket({ id: before.id, deadline: 0 });
          return;
        }
      } catch {
        if (!ended && !refreshing) setError("暂时无法确认配对状态，正在重新连接");
      }
      if (!ended && !refreshing && current === before) timer = setTimeout(poll, 1200);
    }
    async function issue() {
      if (refreshing || ended) return;
      refreshing = true;
      clearTimeout(timer);
      setBusy(true);
      setTicket(null);
      setManual(false);
      setCopied(false);
      setError("");
      const start = Date.now();
      try {
        const path = current ? "/pairing/" + current.id + "/refresh" : "/pairing";
        accept(await api(path, "POST"), start);
      } catch {
        if (!ended) {
          if (current) await cancel(current.id);
          current = null;
          setError("无法生成二维码，请重新获取");
        }
      } finally {
        refreshing = false;
        if (!ended) setBusy(false);
      }
    }
    function dispose() {
      if (ended) return;
      ended = true;
      clearTimeout(timer);
      if (current) cancel(current.id);
      current = null;
    }
    active.current = issue;
    issue();
    const tick = setInterval(() => setNow(Date.now()), 250);
    window.addEventListener("pagehide", dispose);
    return () => {
      dispose();
      clearInterval(tick);
      window.removeEventListener("pagehide", dispose);
    };
  }, []);

  const seconds = Math.max(0, Math.ceil(((ticket?.deadline || 0) - now) / 1000));
  async function copy() {
    if (!seconds) return;
    try {
      await navigator.clipboard.writeText(ticket.link);
      setCopied(true);
    } catch {
      setManual(true);
    }
  }
  useEffect(() => {
    if (!manual || !input.current) return;
    input.current.select();
    try {
      if (document.execCommand("copy")) {
        setCopied(true);
        setManual(false);
      }
    } catch { /* Keep the selected link for manual copying. */ }
  }, [manual]);
  return <>
    <div className="pair">
      <strong>使用手机上的 DroidBox Agent 扫码配对</strong>
      <div className="qr">
        {seconds > 0 ? <QRCodeSVG className="pair-code" value={ticket.link} size={256} level="M" marginSize={4}
          title="一次性配对二维码"/> : <><QrCode/>{busy ? "正在生成…" : ticket ? "二维码已过期" : "二维码暂不可用"}</>}
      </div>
      {seconds > 0 && <span className="clock"><Timer/>{seconds} 秒后过期</span>}
      <small>仅限一台设备使用，请勿分享截图或配对链接。</small>
      {manual && seconds > 0 && <input ref={input} aria-label="手动复制配对链接" readOnly
        value={ticket.link} onFocus={e => e.target.select()}/>}
    </div>
    {error && <p role="alert"><CircleAlert/>{error}</p>}
    <footer>
      <button onClick={close}>取消</button>
      <button disabled={!seconds} onClick={copy}><Copy/>{copied ? "已复制" : "复制链接"}</button>
      <button disabled={busy} onClick={() => active.current()} className={seconds ? "" : "primary"}><RefreshCw/>刷新二维码</button>
    </footer>
  </>;
}
const errors = {
  404: "设备或地址已移除", 409: "设备忙或状态已变化，请刷新重试", 413: "文件超过 8 MiB",
  422: "请检查输入内容", 423: "设备已被接管，请先释放控制权", 429: "请求过多或已达上限，请稍后重试",
  502: "设备操作异常，结果未知，请刷新确认", 503: "设备离线或 ADB 不可用",
  504: "操作超时，结果未知，请刷新确认",
  "ADB disabled": "当前 Core 已禁用 ADB（DROIDBOX_NO_ADB=1）",
  "unsupported_agent_capability": "当前设备不支持此操作",
  "agent_offline": "Agent 会话未开启或已断开",
  "device busy": "设备正在执行操作，请稍后再试",
  "target is not Web-managed": "该地址来自环境变量，无法在网页中移除",
  "invalid name": "设备名称需为 1–80 个可打印字符",
  "invalid key name": "密钥名称需为 1–80 个可打印字符",
  "invalid key ttl": "密钥有效期无效",
  "too many keys": "密钥数量已达上限（最多 64 个），请先撤销不再使用的密钥",
  "invalid filename": "文件名无效，仅支持字母、数字、中文、空格和 _ . ( ) -",
  "file exists or too large": "文件已存在或超过 8 MiB", "expected host:port": "请输入有效的主机名和端口",
  "Download unavailable": "下载目录不可用", "file missing or too large": "文件不存在或超过 8 MiB",
  "file too large": "文件超过 8 MiB",
};

const keyTtls = [
  { label: "永不过期", value: "" },
  { label: "10 分钟（测试）", value: "600" },
  { label: "24 小时", value: "86400" },
  { label: "7 天", value: "604800" },
  { label: "30 天", value: "2592000" },
];

function McpKeys() {
  const [keys, setKeys] = useState([]);
  const [name, setName] = useState("");
  const [ttl, setTtl] = useState("");
  const [created, setCreated] = useState(null);
  const [copied, setCopied] = useState(false);
  const [busy, setBusy] = useState(true);
  const [error, setError] = useState("");
  const [confirmId, setConfirmId] = useState(null);
  const secretInput = useRef();

  async function refresh() {
    setBusy(true);
    setError("");
    try {
      const data = await api("/mcp-keys");
      setKeys(data.keys || []);
    } catch (e) { setError(e.message); }
    finally { setBusy(false); }
  }
  useEffect(() => { refresh(); }, []);

  async function create(event) {
    event.preventDefault();
    const label = name.trim();
    if (!label) return;
    setBusy(true);
    setError("");
    setCopied(false);
    try {
      const payload = { name: label };
      if (ttl) payload.ttl_seconds = Number(ttl);
      const item = await api("/mcp-keys", "POST", payload);
      setCreated(item);
      setName("");
      setTtl("");
      await refresh();
    } catch (e) {
      setError(e.message);
      setBusy(false);
    }
  }

  async function revoke(id) {
    setBusy(true);
    setError("");
    try {
      await api("/mcp-keys/" + id, "DELETE");
      if (created?.id === id) setCreated(null);
      setConfirmId(null);
      await refresh();
    } catch (e) {
      setError(e.message);
      setBusy(false);
    }
  }

  async function copyToken() {
    if (!created?.token) return;
    try {
      await navigator.clipboard.writeText(created.token);
      setCopied(true);
    } catch {
      if (secretInput.current) {
        secretInput.current.select();
        try { if (document.execCommand("copy")) setCopied(true); } catch { /* manual select */ }
      }
    }
  }

  const formatTime = ts => ts ? new Date(ts * 1000).toLocaleString("zh-CN") : "—";
  return <div className="keys-panel">
    <p className="muted keys-hint">用于 MCP 客户端连接 <code>/mcp</code>（Header：<code>Authorization: Bearer &lt;密钥&gt;</code>）。CLI 主令牌仍可独立使用。</p>
    <form className="key-form" onSubmit={create}>
      <input name="name" placeholder="密钥名称（如 Claude / Cursor / 自动化脚本）" required maxLength={80}
        value={name} onChange={e => setName(e.target.value)} disabled={busy}/>
      <div className="key-form-row">
        <select aria-label="有效期" value={ttl} onChange={e => setTtl(e.target.value)} disabled={busy}>
          {keyTtls.map(opt => <option key={opt.value} value={opt.value}>{opt.label}</option>)}
        </select>
        <button className="primary" disabled={busy || !name.trim()}><Plus/>创建密钥</button>
      </div>
    </form>
    {created && <div className="secret-box" role="status">
      <strong><CircleCheck/>密钥「{created.name}」已创建（仅展示一次）</strong>
      <div className="secret-row">
        <input ref={secretInput} aria-label="新建 MCP API 密钥" readOnly value={created.token}
          onFocus={e => e.target.select()}/>
        <button type="button" onClick={copyToken}><Copy/>{copied ? "已复制" : "复制"}</button>
      </div>
      <small>关闭窗口后无法再次查看明文，请立即妥善保存。</small>
    </div>}
    {error && <p role="alert"><CircleAlert/>{error}</p>}
    <div className="tools keys-head">
      <span>已创建密钥（{keys.length}）</span>
      <button type="button" disabled={busy} onClick={refresh} title="刷新密钥" aria-label="刷新密钥"><RefreshCw/></button>
    </div>
    {busy && !keys.length ? <p className="muted">正在加载…</p> : !keys.length ?
      <p className="muted">尚未在网页端创建 MCP 密钥。</p> :
      keys.map(k => <div className="key-row" key={k.id}>
        <div className="key-meta">
          <div className="key-title">
            <strong>{k.name}</strong>
            <b data-state={k.expired ? "已过期" : "有效"}>{k.expired ? "已过期" : "有效"}</b>
          </div>
          <small>前缀 <code>{k.prefix}…</code> · 创建于 {formatTime(k.created_at)}</small>
          <small>最近使用：{k.last_used ? formatTime(k.last_used) : "尚未使用"} · 过期：{k.expires_at ? formatTime(k.expires_at) : "永不过期"}</small>
        </div>
        {confirmId === k.id ? <div className="key-actions">
          <button type="button" disabled={busy} onClick={() => setConfirmId(null)}>取消</button>
          <button type="button" className="danger" disabled={busy} onClick={() => revoke(k.id)}>确认撤销</button>
        </div> : <button type="button" disabled={busy} title={"撤销 " + k.name} aria-label={"撤销 " + k.name}
          onClick={() => setConfirmId(k.id)}><Trash2/></button>}
      </div>)}
  </div>;
}
const rpcLabels = { ok: "RPC 正常", unknown: "RPC 待探测", timeout: "RPC 超时", failed: "RPC 异常" };
const adbLabels = {
  offline: "ADB 离线", unauthorized: "等待设备授权",
  recovery: "恢复模式", sideload: "Sideload", bootloader: "引导模式",
};

function formatSize(bytes) {
  if (bytes < 1024) return bytes + " B";
  if (bytes < 1 << 20) return (bytes / 1024).toFixed(1) + " KiB";
  return (bytes / (1 << 20)).toFixed(2) + " MiB";
}

async function api(path, method = "GET", data) {
  const response = await fetch("/ui/api" + path, {
    method, mode: "same-origin", redirect: "error", headers: { "X-DroidBox": "1" },
    cache: "no-store", keepalive: method === "DELETE" && path.startsWith("/pairing/"),
    body: method === "PUT" ? data : JSON.stringify(data),
  }).catch(() => { throw new Error("无法连接网页服务"); });
  if (!response.ok) {
    const result = await response.json().catch(() => ({}));
    throw new Error(errors[result.error] || errors[response.status] || "Core 服务不可用，请稍后重试");
  }
  return response.headers.has("Content-Disposition") ? response.blob() : response.json();
}

function Dialog({ title, close, children }) {
  const ref = useRef();
  useEffect(() => { ref.current.showModal(); }, []);
  return <dialog ref={ref} onCancel={close} aria-label={title}>
    <header><h2>{title}</h2><button title="关闭" aria-label="关闭" onClick={close}><X/></button></header>
    {children}
  </dialog>;
}

function Files({ device }) {
  const path = "/devices/" + device.id + "/files";
  const [files, setFiles] = useState([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const input = useRef();
  async function run(action) {
    setBusy(true);
    setError("");
    try {
      await action();
    } catch (e) { setError(e.message); }
    finally { setBusy(false); }
  }
  const refresh = async () => setFiles(await api(path));
  useEffect(() => { run(refresh); }, []);
  async function upload(file) {
    if (file.size > limit) throw new Error(errors[413]);
    await api(path + "/" + encodeURIComponent(file.name), "PUT", file);
    await refresh();
  }
  async function download(name) {
    const blob = await api(path + "/" + encodeURIComponent(name));
    const a = document.createElement("a");
    a.href = URL.createObjectURL(blob);
    a.download = name;
    a.click();
    setTimeout(() => URL.revokeObjectURL(a.href), 30000);
  }
  return <>
    <div className="tools">
      <span>Download · 上限 8 MiB</span>
      <button disabled={busy} onClick={() => run(refresh)} title="刷新文件" aria-label="刷新文件"><RefreshCw/></button>
      <input hidden type="file" ref={input} onChange={event => {
        const file = event.target.files[0];
        if (file) run(() => upload(file));
        event.target.value = "";
      }}/>
      <button disabled={busy} className="primary" onClick={() => input.current.click()}><Upload/>上传</button>
    </div>
    {error && <p role="alert"><CircleAlert/>{error}</p>}
    {busy ? <p className="muted">正在处理…</p> : !files.length && !error && <p className="muted">下载目录中没有可用文件</p>}
    {files.map(({ name, size }) => <div className="file" key={name}>
      <File/><span>{name}</span><small title={size.toLocaleString() + " B"}>{formatSize(size)}</small>
      <button disabled={busy || size > limit} title={size > limit ? errors[413] : "下载 " + name}
        aria-label={"下载 " + name} onClick={() => run(() => download(name))}><Download/></button>
    </div>)}
  </>;
}

function status(d) {
  if (!d.enabled) return "停用";
  if (!d.online) return "离线";
  if (d.takeover) return "接管中";
  return d.busy ? "忙碌" : "在线";
}

function Device({ device: d, show, change, pending, canPair }) {
  const agent = d.driver === "agent" && /^agent_[a-f0-9]{32}$/.test(d.id);
  const adb = isAdb(d);
  const aliases = adb ? (d.aliases ?? []).join(" · ") : d.model;
  const caps = Object.keys(capabilities).filter(key => d.capabilities?.includes(key));
  const path = "/devices/" + d.id;
  const ready = d.online && d.enabled;
  const locked = d.takeover || pending;
  const edit = () => show({ title: "重命名", label: "设备名称", value: d.name,
    save: name => change(path, "PATCH", { name }) });
  const state = status(d);
  const sub = adb ? (d.online ? (rpcLabels[d.rpc] || "RPC " + d.rpc) : (adbLabels[d.adb] || d.adb)) : null;
  return <article>
    <div className="identity">
      <Smartphone/>
      <div><strong>{d.name}</strong><small className="connection">
        <span data-agent={agent}>{agent ? "Agent" : adb ? "ADB" : "未知连接"}</span>{aliases}
      </small></div>
      <button title="重命名" aria-label="重命名" onClick={edit} disabled={pending}><Pencil/></button>
    </div>
    <div className="status">
      <b data-state={state}>{state}</b>
      {sub && <small>{sub}</small>}
      {agent && <small>{d.last_seen ? "最近在线 " + new Date(d.last_seen * 1000).toLocaleString("zh-CN") : "尚未开始会话"}</small>}
    </div>
    <div className="actions">
      {agent && <small className="caps">{caps.length ? (ready ? "" : "上次会话 · ") + caps.map(key => capabilities[key]).join(" · ")
        : d.enabled ? "等待手机连接" : "已暂停连接"}</small>}
      {supports(d, "stream") && <button disabled={!ready} onClick={() => show({ device: d, mode: "view" })}><Eye/>查看</button>}
      {supports(d, "stream") && supports(d, "takeover") &&
        <button disabled={!ready || locked} onClick={() => show({ device: d, mode: "control" })}><Hand/>接管</button>}
      {supports(d, "files") && <button disabled={!ready || locked} onClick={() => show({ device: d, mode: "files" })}><FolderOpen/>文件</button>}
    </div>
    <div className="options">
      {supports(d, "reconnect") && <button title="重新连接" aria-label="重新连接" disabled={locked || d.busy} onClick={() => change(path + "/reconnect", "POST")}><RotateCw/></button>}
      <button title={d.enabled ? "停用" : "启用"} aria-label={d.enabled ? "停用" : "启用"} aria-pressed={d.enabled} disabled={locked}
        onClick={() => change(path, "PATCH", { enabled: !d.enabled })}><Power/></button>
      {agent && canPair && <button title="解除配对" aria-label="解除配对" disabled={pending}
        onClick={() => show({ title: "解除配对", confirm: d.name, revoke: true,
          save: () => change("/pairing/devices/" + d.id, "DELETE") })}><Unlink/></button>}
      {adb && d.removable?.map(address => <button key={address} disabled={locked} title={"移除 " + address} aria-label={"移除 " + address}
        onClick={() => show({ title: "移除 TCP 地址", confirm: address,
          save: () => change("/tcp", "DELETE", { address }) })}><Trash2/></button>)}
    </div>
  </article>;
}

const modes = { view: "仅查看", control: "人工接管", files: "文件" };
function App() {
  const [devices, setDevices] = useState([]);
  const [filter, setFilter] = useState("全部");
  const [loading, setLoading] = useState(true);
  const [problem, setProblem] = useState("");
  const [error, setError] = useState("");
  const [pending, setPending] = useState(false);
  const [dialog, show] = useState(null);
  const [options, setOptions] = useState(null);
  const [notice, setNotice] = useState("");
  const generation = useRef(0);
  async function refresh() {
    const turn = ++generation.current;
    try {
      const rows = await api("/devices");
      if (turn !== generation.current) return;
      setProblem("");
      setDevices(rows);
    } catch (e) {
      if (turn === generation.current) setProblem(e.message);
    } finally { setLoading(false); }
  }
  useEffect(() => {
    api("/pairing/options").then(setOptions).catch(() => setOptions({ adb: true, agent: false }));
    refresh();
    const timer = setInterval(() => { if (!document.hidden) refresh(); }, 5000);
    return () => clearInterval(timer);
  }, []);

  function close() { show(null); setError(""); refresh(); }
  async function change(path, method, data) {
    setPending(true);
    setError("");
    try {
      await api(path, method, data);
      if (path === "/tcp" && method === "POST") setFilter("全部");
      close();
    } catch (e) { setError(e.message); }
    finally { setPending(false); }
  }

  const addTcp = () => show({ title: "添加 TCP 设备", label: "主机或 IP 地址与端口（如 phone:5555）",
    save: address => change("/tcp", "POST", { address }) });
  const rows = devices.filter(d => filter === "全部" || status(d) === filter);
  return <>
    <header className="brand"><Box/>DroidBox
      <small data-state={loading ? "loading" : problem ? "error" : "ok"}>
        {loading ? "连接中" : problem ? "Core 连接失败" : "Core 已连接"}
      </small>
    </header>
    <main>
      <div className="tools device-tools">
        <h1>设备管理</h1>
        <button onClick={refresh} title="刷新设备" aria-label="刷新设备"><RefreshCw/></button>
        {options?.agent && <button onClick={() => show({ title: "MCP API 密钥", mcpKeys: true })}><KeyRound/>MCP 密钥</button>}
        {options?.agent && options.adb && <button onClick={addTcp}><Link2/>添加 ADB</button>}
        <button onClick={() => { setNotice(""); options.agent ? show({ title: "添加设备", pair: true }) : addTcp(); }}
          className="primary" disabled={pending || !options}><Plus/>添加设备</button>
      </div>
      <nav>{["全部", "在线", "忙碌", "接管中", "离线", "停用"].map(name =>
        <button key={name} aria-pressed={filter === name} onClick={() => setFilter(name)}>
          {name} <small>{devices.filter(d => name === "全部" || status(d) === name).length}</small>
        </button>)}</nav>
      {(problem || (!dialog && error)) && <p role="alert"><CircleAlert/>{problem || error}</p>}
      {notice && <p className="notice" role="status"><CircleCheck/>{notice}
        <button aria-label="关闭提示" onClick={() => setNotice("")}><X/></button></p>}
      {!problem && (loading ? <p className="muted">正在加载设备…</p> : !rows.length ?
        <div className="empty"><SmartphoneNfc/>{devices.length ? "没有符合条件的设备" : "暂无设备"}</div> :
        <section className="list" aria-label="设备列表">
          {rows.map(device => <Device key={device.id} canPair={options?.agent} {...{ device, show, change, pending }}/>)}
        </section>)}
    </main>
    {dialog && <Dialog close={close} title={dialog.title || modes[dialog.mode] + " · " + dialog.device.name}>
      {dialog.pair ? <PairDevice close={close} paired={() => {
        setFilter("全部"); setNotice("配对成功。请在手机端开始远程会话。"); close();
      }}/> :
        dialog.mcpKeys ? <McpKeys/> :
        dialog.mode === "files" ? <Files device={dialog.device}/> : dialog.mode ?
        <Screen id={dialog.device.id} mode={dialog.mode} close={close}/> :
        <form onSubmit={event => {
          event.preventDefault();
          dialog.save(event.currentTarget.elements.field?.value.trim());
        }}>
          {dialog.revoke ? <p>确认与「{dialog.confirm}」解除配对？当前会话将立即结束，再次连接需要重新扫码。</p>
            : dialog.confirm ? <p>确认移除 {dialog.confirm}？</p> : <label>{dialog.label}
            <input name="field" autoFocus required maxLength={dialog.value ? 80 : 259} defaultValue={dialog.value}/>
          </label>}
          {error && <p role="alert"><CircleAlert/>{error}</p>}
          <footer><button type="button" onClick={close}>取消</button>
            <button disabled={pending} className={dialog.confirm ? "danger" : "primary"}>{dialog.revoke ? "解除配对" : dialog.confirm ? "移除" : "保存"}</button>
          </footer>
        </form>}
    </Dialog>}
  </>;
}

createRoot(document.getElementById("root")).render(<App/>);
