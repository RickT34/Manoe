import { useEffect, useRef, useState } from "react";
import { createRoot } from "react-dom/client";
import {
  Box, CircleAlert, Download, Eye, File, FolderOpen, Hand, Pencil, Plus, Power,
  RefreshCw, RotateCw, Smartphone, SmartphoneNfc, Trash2, Upload, X, Link2, Unlink,
} from "lucide-react";
import { Screen } from "./screen.jsx";
import { isAdb, supports } from "../devices.mjs";
import "./app.css";

const limit = 8 << 20;
const capabilities = {
  info: "设备信息", tree: "界面树", screenshot: "截图", apps: "应用列表", input: "输入",
  tap: "点按", swipe: "滑动", key: "按键", open: "打开应用",
};

function AgentGuide({ id, close }) {
  return <>
    <p>{id
      ? "可先在手机 Agent 点击「解除配对」；若手机离线，在 Core 主机执行以下命令撤销（撤销后需重新配对）："
      : "先使用 compose.agent.yaml 启用 Agent 模式，再在 Core 主机生成一次性配对链接："}</p>
    <code className="command">docker compose -f compose.yaml -f compose.agent.yaml exec core python -m droidbox.agent_cli {id ? "revoke " + id : "pair"}</code>
    {!id && <p>两分钟内在手机的 DroidBox Agent 中粘贴链接，核对地址与证书指纹后确认配对；配对后需在手机手动开启无障碍服务与会话通知并点击「开始远程会话」。请勿分享链接或截图。</p>}
    <footer><button onClick={close}>关闭</button></footer>
  </>;
}
const errors = {
  404: "设备或地址已移除", 409: "设备忙或状态已变化，请刷新重试", 413: "文件超过 8 MiB",
  422: "请检查输入内容", 423: "设备已被接管，请先释放控制权", 429: "设备繁忙，请稍后重试",
  502: "设备操作异常，结果未知，请刷新确认", 503: "设备离线或 ADB 不可用",
  504: "操作超时，结果未知，请刷新确认",
  "ADB disabled": "当前 Core 已禁用 ADB（DROIDBOX_NO_ADB=1）",
  "unsupported_agent_capability": "当前设备不支持此操作",
  "agent_offline": "Agent 会话未开启或已断开",
  "device busy": "设备正在执行操作，请稍后再试",
  "target is not Web-managed": "该地址来自环境变量，无法在网页中移除",
  "invalid name": "设备名称需为 1–80 个可打印字符",
  "invalid filename": "文件名无效，仅支持字母、数字、中文、空格和 _ . ( ) -",
  "file exists or too large": "文件已存在或超过 8 MiB", "expected host:port": "请输入有效的主机名和端口",
  "Download unavailable": "下载目录不可用", "file missing or too large": "文件不存在或超过 8 MiB",
  "file too large": "文件超过 8 MiB",
};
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
  const response = await fetch("/api" + path, {
    method, mode: "same-origin", redirect: "error", headers: { "X-DroidBox": "1" },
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

function Device({ device: d, show, change, pending }) {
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
    </div>
    <div className="actions">
      {agent && <small className="caps">{ready ? caps.map(key => capabilities[key]).join(" · ") || "暂无可用能力"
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
      {agent && <button title="撤销配对指引" aria-label="撤销配对指引"
        onClick={() => show({ title: "撤销配对 · " + d.name, guide: true, id: d.id })}><Unlink/></button>}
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

  const add = () => show({ title: "添加 TCP 设备", label: "主机或 IP 地址与端口（如 phone:5555）",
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
        <button onClick={() => show({ title: "配对 Agent", guide: true })}><Link2/>配对 Agent</button>
        <button onClick={add} className="primary" disabled={pending}><Plus/>添加设备</button>
      </div>
      <nav>{["全部", "在线", "忙碌", "接管中", "离线", "停用"].map(name =>
        <button key={name} aria-pressed={filter === name} onClick={() => setFilter(name)}>
          {name} <small>{devices.filter(d => name === "全部" || status(d) === name).length}</small>
        </button>)}</nav>
      {(problem || (!dialog && error)) && <p role="alert"><CircleAlert/>{problem || error}</p>}
      {!problem && (loading ? <p className="muted">正在加载设备…</p> : !rows.length ?
        <div className="empty"><SmartphoneNfc/>{devices.length ? "没有符合条件的设备" : "暂无设备"}</div> :
        <section className="list" aria-label="设备列表">
          {rows.map(device => <Device key={device.id} {...{ device, show, change, pending }}/>)}
        </section>)}
    </main>
    {dialog && <Dialog close={close} title={dialog.title || modes[dialog.mode] + " · " + dialog.device.name}>
      {dialog.guide ? <AgentGuide id={dialog.id} close={close}/> :
        dialog.mode === "files" ? <Files device={dialog.device}/> : dialog.mode ?
        <Screen id={dialog.device.id} mode={dialog.mode} close={close}/> :
        <form onSubmit={event => {
          event.preventDefault();
          dialog.save(event.currentTarget.elements.field?.value.trim());
        }}>
          {dialog.confirm ? <p>确认移除 {dialog.confirm}？</p> : <label>{dialog.label}
            <input name="field" autoFocus required maxLength={dialog.value ? 80 : 259} defaultValue={dialog.value}/>
          </label>}
          {error && <p role="alert"><CircleAlert/>{error}</p>}
          <footer><button type="button" onClick={close}>取消</button>
            <button disabled={pending} className={dialog.confirm ? "danger" : "primary"}>{dialog.confirm ? "移除" : "保存"}</button>
          </footer>
        </form>}
    </Dialog>}
  </>;
}

createRoot(document.getElementById("root")).render(<App/>);
