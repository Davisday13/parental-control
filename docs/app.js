/* Control Parental - dashboard del padre */
(function () {
  "use strict";

  const cfg = window.PARENTAL_CONFIG || {};
  const configured =
    cfg.SUPABASE_URL && !cfg.SUPABASE_URL.includes("TU-PROYECTO") &&
    cfg.SUPABASE_ANON_KEY && !cfg.SUPABASE_ANON_KEY.includes("TU_ANON_KEY");

  const $ = (id) => document.getElementById(id);
  const DAYS = ["Dom", "Lun", "Mar", "Mié", "Jue", "Vie", "Sáb"];

  let db = null;
  let session = null;
  let devices = [];
  let current = null;
  let data = { usage: [], limits: [], bedtimes: [], apps: [] };
  let authMode = "signin";
  let loadedOnce = false;
  let appFilter = "all";

  /* ---------- utilidades ---------- */

  function toast(message) {
    const el = $("toast");
    el.textContent = message;
    el.classList.remove("hidden");
    clearTimeout(toast._t);
    toast._t = setTimeout(() => el.classList.add("hidden"), 3000);
  }

  function escapeHtml(value) {
    return String(value == null ? "" : value)
      .replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;").replace(/'/g, "&#39;");
  }

  function localDay() {
    const d = new Date();
    const pad = (n) => String(n).padStart(2, "0");
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
  }

  function formatDuration(seconds) {
    const total = Math.max(0, Math.round(seconds || 0));
    if (total < 60) return `${total} s`;
    const min = Math.floor(total / 60);
    if (min < 60) return `${min} min`;
    return `${Math.floor(min / 60)} h ${min % 60} min`;
  }

  function isOnline(device) {
    if (!device.last_seen) return false;
    return Date.now() - new Date(device.last_seen).getTime() < 15 * 60 * 1000;
  }

  function labelFor(pkg) {
    const found = data.apps.find((a) => a.package === pkg);
    return found && found.label ? found.label : pkg;
  }

  /* ---------- arranque ---------- */

  function init() {
    if (!configured) {
      $("configWarning").classList.remove("hidden");
      return;
    }

    db = window.supabase.createClient(cfg.SUPABASE_URL, cfg.SUPABASE_ANON_KEY);
    window.__cpDb = db;

    $("authView").classList.remove("hidden");
    bindEvents();
    buildDayCheckboxes();

    db.auth.getSession().then(({ data: result }) => {
      session = result.session;
      renderAuth();
    });

    db.auth.onAuthStateChange((_event, newSession) => {
      session = newSession;
      renderAuth();
    });

    setInterval(() => {
      if (session && current) {
        loadDeviceData(current.id);
        refreshPresence();
      }
    }, 60000);
  }

  function bindEvents() {
    $("authForm").addEventListener("submit", onAuthSubmit);
    $("authSwitch").addEventListener("click", (e) => {
      e.preventDefault();
      authMode = authMode === "signin" ? "signup" : "signin";
      renderAuthMode();
    });

    $("newDeviceForm").addEventListener("submit", onCreateDevice);
    $("copyCode").addEventListener("click", () => {
      const code = $("pairingCode").textContent.trim();
      if (code && navigator.clipboard) navigator.clipboard.writeText(code);
      toast("Código copiado");
    });

    $("refreshBtn").addEventListener("click", () => {
      if (current) loadDeviceData(current.id);
    });
    $("renameDeviceBtn").addEventListener("click", renameDevice);
    $("pauseBtn").addEventListener("click", togglePause);
    $("lockDeviceBtn").addEventListener("click", toggleLock);
    $("forceLockBtn").addEventListener("click", forceLock);
    $("deleteDeviceBtn").addEventListener("click", deleteDevice);
    $("bedtimeForm").addEventListener("submit", saveBedtime);
    $("savePhoneLimit").addEventListener("click", savePhoneLimit);
    $("phoneLimitInput").addEventListener("keydown", (e) => {
      if (e.key === "Enter") savePhoneLimit();
    });

    $("appSearch").addEventListener("input", renderApps);

    $("appFilter").addEventListener("click", (e) => {
      const chip = e.target.closest("button[data-filter]");
      if (!chip) return;
      appFilter = chip.dataset.filter;
      $("appFilter").querySelectorAll("button").forEach((b) => {
        b.classList.toggle("active", b === chip);
      });
      renderApps();
    });

    $("appList").addEventListener("click", (e) => {
      const btn = e.target.closest("button[data-save]");
      if (!btn) return;
      const row = btn.closest(".app-card");
      const input = row.querySelector("input[data-limit]");
      const minutes = parseInt(input.value, 10);
      saveLimitFor(row.dataset.pkg, isNaN(minutes) ? 0 : minutes);
    });

    $("appList").addEventListener("keydown", (e) => {
      if (e.key !== "Enter") return;
      const input = e.target.closest("input[data-limit]");
      if (!input) return;
      e.preventDefault();
      const row = input.closest(".app-card");
      const minutes = parseInt(input.value, 10);
      saveLimitFor(row.dataset.pkg, isNaN(minutes) ? 0 : minutes);
    });
  }

  function buildDayCheckboxes() {
    const box = $("bedDays");
    box.innerHTML = DAYS.map((d, i) => `
      <label><input type="checkbox" value="${i}" ${i >= 1 && i <= 5 ? "checked" : ""}/> ${d}</label>
    `).join("");
  }

  /* ---------- autenticacion ---------- */

  function renderAuthMode() {
    $("authTitle").textContent = authMode === "signin" ? "Entrar" : "Crear cuenta";
    $("authSubmit").textContent = authMode === "signin" ? "Entrar" : "Crear cuenta";
    $("authSwitchText").textContent = authMode === "signin" ? "¿No tienes cuenta?" : "¿Ya tienes cuenta?";
    $("authSwitch").textContent = authMode === "signin" ? "Crear cuenta" : "Entrar";
    $("authError").textContent = "";
  }

  function renderAuth() {
    if (session) {
      $("authView").classList.add("hidden");
      $("appView").classList.remove("hidden");
      $("sessionInfo").innerHTML =
        `<span class="session-email">${escapeHtml(session.user.email || "")} · </span><a id="logoutLink">Salir</a>`;
      $("logoutLink").onclick = () => db.auth.signOut();
      if (!loadedOnce) {
        loadedOnce = true;
        loadDevices();
      }
    } else {
      loadedOnce = false;
      current = null;
      $("appView").classList.add("hidden");
      $("authView").classList.remove("hidden");
      $("sessionInfo").textContent = "";
      renderAuthMode();
    }
  }

  async function onAuthSubmit(event) {
    event.preventDefault();
    $("authError").textContent = "";

    const email = $("email").value.trim();
    const password = $("password").value;

    const action = authMode === "signin"
      ? db.auth.signInWithPassword({ email, password })
      : db.auth.signUp({ email, password });

    const { data: result, error } = await action;
    if (error) {
      $("authError").textContent = error.message;
      return;
    }

    if (authMode === "signup" && !result.session) {
      $("authError").textContent =
        "Cuenta creada. Revisa tu correo para confirmar y luego entra.";
    }
  }

  /* ---------- dispositivos ---------- */

  /** Actualiza solo "En línea / Desconectado" sin recargar el formulario. */
  async function refreshPresence() {
    if (!session || devices.length === 0) return;
    const ids = devices.map((d) => d.id);
    const { data, error } = await db
      .from("devices")
      .select("id,last_seen,locked")
      .in("id", ids);
    if (error || !data) return;

    let changed = false;
    for (const row of data) {
      const device = devices.find((d) => d.id === row.id);
      if (!device) continue;
      if (device.last_seen !== row.last_seen || device.locked !== row.locked) {
        device.last_seen = row.last_seen;
        device.locked = row.locked;
        changed = true;
      }
    }
    if (changed) {
      renderDevices();
      updateDeviceMeta();
    }
  }

  function updateDeviceMeta() {
    if (!current) return;
    const device = current;
    const isPc = device.platform === "windows";
    let text = device.last_seen
      ? `Última conexión: ${new Date(device.last_seen).toLocaleString()}`
      : isPc
        ? "Sin vincular: abre ControlParentalPC.exe en la PC y escribe el código del panel."
        : "Todavía no se ha conectado";

    if (device.locked) {
      text += isPc ? " · 🔒 Equipo bloqueado" : " · 🔒 Teléfono bloqueado";
    }
    if (device.last_seen && !isOnline(device)) {
      const minutes = Math.max(
        1,
        Math.round((Date.now() - new Date(device.last_seen).getTime()) / 60000)
      );
      const ago = minutes < 60 ? `${minutes} min` : `${Math.round(minutes / 60)} h`;
      text += ` · ⚠ Desconectado hace ${ago}: los cambios no llegarán hasta que se reconecte`;
    }
    $("deviceMeta").textContent = text;
  }

  async function loadDevices(preferredId) {
    const { data: rows, error } = await db
      .from("devices")
      .select("*")
      .order("created_at", { ascending: true });

    if (error) {
      toast(error.message);
      return;
    }

    devices = rows || [];
    renderDevices();

    if (devices.length === 0) {
      current = null;
      $("emptyState").classList.remove("hidden");
      $("deviceView").classList.add("hidden");
      $("phoneCard").classList.add("hidden");
      return;
    }

    const stillExists = current && devices.some((d) => d.id === current.id);
    const targetId = preferredId && devices.some((d) => d.id === preferredId)
      ? preferredId
      : stillExists ? current.id : devices[0].id;
    selectDevice(targetId);
  }

  function renderDevices() {
    const list = $("deviceList");
    list.innerHTML = devices.map((d) => `
      <li data-id="${d.id}" class="${current && current.id === d.id ? "active" : ""}">
        <span class="device-name">
          ${escapeHtml(d.name)}
          <small class="device-state ${isOnline(d) ? "online" : ""}">
            ${d.last_seen ? (isOnline(d) ? "En línea" : "Desconectado") : "Sin vincular"}
          </small>
        </span>
        <span class="dot ${isOnline(d) ? "online" : ""}"
              title="${d.last_seen ? (isOnline(d) ? "En línea" : "Desconectado") : "Sin vincular"}"></span>
      </li>
    `).join("");

    list.querySelectorAll("li").forEach((li) => {
      li.addEventListener("click", () => selectDevice(li.dataset.id));
    });

    const active = list.querySelector("li.active");
    if (active && active.scrollIntoView) {
      active.scrollIntoView({ block: "nearest" });
    }
  }

  function selectDevice(id) {
    const device = devices.find((d) => d.id === id);
    if (!device) return;
    current = device;

    $("emptyState").classList.add("hidden");
    $("deviceView").classList.remove("hidden");
    $("phoneCard").classList.remove("hidden");
    $("deviceTitle").textContent = device.name;

    const isPc = device.platform === "windows";
    updateDeviceMeta();
    $("pauseBtn").textContent = device.paused ? "Reanudar control" : "Pausar control";

    $("lockDeviceBtn").textContent = isPc
      ? (device.locked ? "Desbloquear equipo" : "Bloquear equipo")
      : (device.locked ? "Desbloquear teléfono" : "Bloquear teléfono");
    $("lockDeviceBtn").classList.toggle("danger", !!device.locked);
    // Si el equipo esta bloqueado puede haber un "tiempo extra" del PIN:
    // este boton vuelve a bloquear ya, sin esperar a que termine.
    $("forceLockBtn").classList.toggle("hidden", !device.locked);
    $("appsCard").classList.toggle("hidden", isPc);
    $("phoneCardTitle").textContent = isPc
      ? "Tiempo total de la PC"
      : "Tiempo total del teléfono";

    renderDevices();
    loadDeviceData(id);
  }

  async function loadDeviceData(id) {
    const today = localDay();

    const [usage, limits, bedtimes, apps] = await Promise.all([
      db.from("usage_daily").select("*").eq("device_id", id).eq("day", today),
      db.from("app_limits").select("*").eq("device_id", id),
      db.from("bedtimes").select("*").eq("device_id", id).order("created_at"),
      db.from("device_apps").select("*").eq("device_id", id)
    ]);

    const firstError = usage.error || limits.error || bedtimes.error || apps.error;
    if (firstError) {
      toast(firstError.message);
      return;
    }

    data = {
      usage: (usage.data || []).sort((a, b) => b.seconds - a.seconds),
      limits: limits.data || [],
      bedtimes: bedtimes.data || [],
      apps: (apps.data || []).sort((a, b) =>
        String(a.label || a.package).localeCompare(String(b.label || b.package)))
    };

    renderUsage();
    renderPhoneLimit();
    renderApps();
    renderBedtimes();
  }

  /* ---------- render ---------- */

  /**
   * Igual que en el telefono: solo cuentan juegos y apps de internet.
   * Quedan fuera Google Play, los servicios de Google, el lanzador, Ajustes,
   * el sistema y esta app. Asi el total del panel coincide con el bloqueo.
   */
  function isCountedPackage(pkg) {
    if (!pkg) return false;
    const p = String(pkg).toLowerCase();
    if (p === "com.controlparental" || p === "android") return false;
    if (p.includes("packageinstaller") || p.includes("package.installer")) return false;
    if (p.includes("vending")) return false;
    if (p.includes("google.android.gms") || p.includes("google.android.gsf")) return false;
    if (p.includes("wellbeing") || p.includes("setupwizard")) return false;
    if (p.includes("documentsui") || p.includes("providers.downloads")) return false;
    if (p.includes("turboadapter") || p.includes("apps.restore")) return false;
    if (p.includes("syncadapters")) return false;
    if (p.includes(".ext.services") || p.includes("permissioncontroller")) return false;
    if (p.includes("floattasks")) return false;
    return !p.includes("launcher") &&
      !p.endsWith(".home") &&
      !p.includes("systemui") &&
      !p.endsWith(".settings") &&
      p !== "com.android.settings";
  }

  function countedUsage() {
    return data.usage.filter((u) => isCountedPackage(u.package));
  }

  function isPcDevice() {
    return !!current && current.platform === "windows";
  }

  /**
   * En la PC el panel muestra el total del día y el límite, porque el agente
   * cuenta toda la sesión de Windows (no detalla cada programa).
   */
  function renderPcSummary(used) {
    const box = $("pcSummary");
    if (!box) return;

    const isPc = isPcDevice();
    box.classList.toggle("hidden", !isPc);
    if (!isPc) return;

    const limit = Number(current.daily_limit_minutes || 0);
    const left = $("pcSummaryLeft");
    const meta = $("pcSummaryMeta");
    const note = $("pcSummaryNote");
    const bar = $("pcBar");

    if (limit <= 0) {
      left.textContent = "Sin límite diario";
      left.classList.add("muted");
      left.classList.remove("danger-text");
      meta.textContent = `Usado hoy: ${formatDuration(used)}`;
      note.textContent =
        "Pon un límite en «Tiempo total de la PC», a la izquierda, para que se bloquee sola.";
      if (bar) bar.parentElement.classList.add("hidden");
      return;
    }

    const reached = used >= limit * 60;
    const remaining = Math.max(0, limit * 60 - used);
    left.textContent = reached ? "Sin tiempo" : `Le quedan ${formatDuration(remaining)}`;
    left.classList.remove("muted");
    left.classList.toggle("danger-text", reached);
    meta.textContent = `Límite: ${limit} min/día · Usado: ${formatDuration(used)}`;
    note.textContent = reached
      ? "Se acabó el tiempo de hoy: la PC queda bloqueada hasta mañana (o hasta que escribas tu PIN)."
      : "La PC se bloquea sola al llegar al límite o al empezar el horario de descanso.";

    if (bar) {
      bar.parentElement.classList.remove("hidden");
      bar.parentElement.classList.toggle("full", reached);
      bar.style.width = Math.min(100, Math.round((used / (limit * 60)) * 100)) + "%";
    }
  }

  function renderUsage() {
    const used = countedUsage().filter((u) => u.seconds > 0);
    const total = used.reduce((sum, u) => sum + u.seconds, 0);
    $("usageTotal").textContent = used.length ? `Total: ${formatDuration(total)}` : "";
    renderPcSummary(total);

    const container = $("usageList");
    if (used.length === 0) {
      container.innerHTML = `<p class="muted">Sin uso registrado hoy.</p>`;
      return;
    }

    const max = Math.max(...used.map((u) => u.seconds), 1);
    const limits = Object.fromEntries(data.limits.map((l) => [l.package, l.daily_minutes]));

    container.innerHTML = used.map((u) => {
      const pct = Math.max(2, Math.round((u.seconds / max) * 100));
      const limit = limits[u.package];
      const over = limit && u.seconds >= limit * 60;
      const name = isPcDevice() && u.package === "windows.pc"
        ? "Uso de la PC"
        : labelFor(u.package);
      return `
        <div class="usage-item ${over ? "limit" : ""}">
          <span class="name">${escapeHtml(name)}</span>
          <span class="time">${formatDuration(u.seconds)}${limit ? ` / ${limit} min` : ""}</span>
          <span class="bar"><span style="width:${pct}%"></span></span>
        </div>`;
    }).join("");
  }

  function renderPhoneLimit() {
    const input = $("phoneLimitInput");
    const meta = $("phoneLimitMeta");
    if (!input || !meta) return;

    const limit = current ? Number(current.daily_limit_minutes || 0) : 0;
    input.value = limit > 0 ? limit : "";

    const used = countedUsage().reduce((sum, u) => sum + (u.seconds || 0), 0);
    const bar = $("phoneBar");
    const left = $("phoneLeft");

    if (limit <= 0) {
      meta.textContent = used > 0 ? `Hoy usó ${formatDuration(used)}` : "Sin límite configurado";
      meta.classList.remove("danger-text");
      if (left) {
        left.textContent = "Sin límite";
        left.classList.add("muted");
        left.classList.remove("danger-text");
      }
      if (bar) bar.parentElement.classList.add("hidden");
      return;
    }

    const reached = used >= limit * 60;
    const remaining = Math.max(0, limit * 60 - used);
    meta.textContent = `Hoy usó ${formatDuration(used)} de ${limit} min`;
    meta.classList.toggle("danger-text", reached);

    if (left) {
      left.textContent = reached ? "Sin tiempo" : `Le quedan ${formatDuration(remaining)}`;
      left.classList.toggle("muted", false);
      left.classList.toggle("danger-text", reached);
    }

    if (bar) {
      bar.parentElement.classList.remove("hidden");
      bar.parentElement.classList.toggle("full", reached);
      bar.style.width = Math.min(100, Math.round((used / (limit * 60)) * 100)) + "%";
    }
  }

  async function savePhoneLimit() {
    if (!current) return;

    const raw = parseInt($("phoneLimitInput").value, 10);
    const minutes = isNaN(raw) || raw < 1 ? 0 : Math.min(raw, 1440);

    const { error } = await db
      .from("devices")
      .update({ daily_limit_minutes: minutes })
      .eq("id", current.id);

    if (error) {
      if (String(error.message).includes("daily_limit_minutes")) {
        return toast("Falta ejecutar supabase/phone-limit.sql en Supabase");
      }
      return toast(error.message);
    }

    current.daily_limit_minutes = minutes;
    $("phoneLimitInput").value = minutes > 0 ? minutes : "";
    toast(minutes > 0 ? `Límite total: ${minutes} min/día` : "Sin límite total");
    await loadDevices();
  }

  function hashColor(value) {
    let h = 0;
    for (let i = 0; i < value.length; i++) h = (h * 31 + value.charCodeAt(i)) >>> 0;
    const palette = ["#1e6f5c", "#2f6f9e", "#8a5a2b", "#7a3f8f", "#a33b3b", "#3f7a4a", "#4a5a8f", "#8f6a1e"];
    return palette[h % palette.length];
  }

  function renderApps() {
    const container = $("appList");
    if (!container) return;

    const usageMap = Object.fromEntries(data.usage.map((u) => [u.package, u.seconds]));
    const limitMap = Object.fromEntries(data.limits.map((l) => [l.package, l.daily_minutes]));

    const apps = data.apps.map((a) => ({
      package: a.package,
      label: a.label || a.package,
      seconds: usageMap[a.package] || 0,
      limit: limitMap[a.package] || 0,
      icon: a.icon || null
    }));

    // Apps con uso que el telefono no mando en el catalogo (raro, pero posible).
    for (const u of data.usage) {
      if (!apps.some((a) => a.package === u.package)) {
        apps.push({
          package: u.package,
          label: u.package,
          seconds: u.seconds,
          limit: limitMap[u.package] || 0,
          icon: null
        });
      }
    }

    apps.sort((a, b) => (b.seconds - a.seconds) || a.label.localeCompare(b.label));

    $("appsMeta").textContent = apps.length ? `${apps.length} apps detectadas` : "";

    if (apps.length === 0) {
      container.innerHTML = `<p class="muted">Todavía no hay apps reportadas. Abre la app del teléfono y pulsa <strong>Sincronizar ahora</strong>; el catálogo tarda como máximo 15 minutos.</p>`;
      return;
    }

    const filter = ($("appSearch").value || "").trim().toLowerCase();
    let visible = filter
      ? apps.filter((a) =>
          a.label.toLowerCase().includes(filter) ||
          a.package.toLowerCase().includes(filter))
      : apps;

    if (appFilter === "used") visible = visible.filter((a) => a.seconds > 0);
    if (appFilter === "limited") visible = visible.filter((a) => a.limit > 0);

    if (visible.length === 0) {
      container.innerHTML = `<p class="muted">Ninguna app coincide con la búsqueda o el filtro.</p>`;
      return;
    }

    container.innerHTML = visible.map((a) => {
      const over = a.limit > 0 && a.seconds >= a.limit * 60;
      const badge = over
        ? `<span class="badge blocked">Bloqueada hoy</span>`
        : (a.limit > 0 ? `<span class="badge">${a.limit} min/día</span>` : "");
      const initial = escapeHtml((a.label || "?").charAt(0).toUpperCase());
      const hasIcon = typeof a.icon === "string" &&
        a.icon.length > 20 && /^[A-Za-z0-9+/=]+$/.test(a.icon);
      const avatar = hasIcon
        ? `<span class="app-avatar has-icon"><img src="data:image/png;base64,${a.icon}" alt="" loading="lazy" /></span>`
        : `<span class="app-avatar" style="background:${hashColor(a.package)}">${initial}</span>`;
      return `
        <div class="app-card${over ? " over" : ""}" data-pkg="${escapeHtml(a.package)}">
          <div class="app-head">
            ${avatar}
            <div class="app-info">
              <span class="app-name" title="${escapeHtml(a.label)}">${escapeHtml(a.label)}</span>
              <span class="app-pkg" title="${escapeHtml(a.package)}">${escapeHtml(a.package)}</span>
            </div>
          </div>
          <div class="app-meta">
            <span class="app-usage">${a.seconds > 0 ? `${formatDuration(a.seconds)} hoy` : "Sin uso hoy"}</span>
            ${badge}
          </div>
          <div class="app-limit">
            <input type="number" data-limit min="0" max="1440" inputmode="numeric"
                   placeholder="sin límite" value="${a.limit > 0 ? a.limit : ""}" />
            <span class="unit">min/día</span>
            <button type="button" class="ghost" data-save>Guardar</button>
          </div>
        </div>`;
    }).join("");
  }

  function renderBedtimes() {
    const list = $("bedtimeList");
    if (data.bedtimes.length === 0) {
      list.innerHTML = `<li class="muted">Sin horarios configurados.</li>`;
      return;
    }
    list.innerHTML = data.bedtimes.map((b) => {
      const days = (b.days || []).map((d) => DAYS[d]).join(", ");
      return `
        <li>
          <span>${escapeHtml(b.label || "Descanso")}: ${b.start_time.slice(0, 5)}–${b.end_time.slice(0, 5)} · ${days}</span>
          <button class="ghost danger" data-id="${b.id}">Quitar</button>
        </li>`;
    }).join("");

    list.querySelectorAll("button[data-id]").forEach((btn) => {
      btn.addEventListener("click", () => removeBedtime(btn.dataset.id));
    });
  }

  /* ---------- acciones ---------- */

  async function onCreateDevice(event) {
    event.preventDefault();
    const name = $("newDeviceName").value.trim() || "Dispositivo";

    const { data: result, error } = await db.rpc("create_device", { p_name: name });
    if (error) {
      toast(error.message);
      return;
    }

    const row = Array.isArray(result) ? result[0] : result;
    $("pairingCode").textContent = row.pairing_code;
    $("pairingBox").classList.remove("hidden");
    $("newDeviceName").value = "";
    toast("Código generado");
    // Mostrar el dispositivo recién creado, no el que estaba seleccionado.
    await loadDevices(row.device_id);
  }

  async function renameDevice() {
    if (!current) return;
    const entered = prompt("Nuevo nombre para este dispositivo:", current.name);
    if (entered === null) return;
    const clean = entered.trim();
    if (!clean) return toast("Escribe un nombre");
    if (clean === current.name) return;

    const { error } = await db
      .from("devices")
      .update({ name: clean })
      .eq("id", current.id);
    if (error) return toast(error.message);

    current.name = clean;
    $("deviceTitle").textContent = clean;
    await loadDevices(current.id);
    toast("Nombre actualizado");
  }

  async function togglePause() {
    if (!current) return;
    const { error } = await db
      .from("devices")
      .update({ paused: !current.paused })
      .eq("id", current.id);
    if (error) return toast(error.message);
    toast(current.paused ? "Control reanudado" : "Control en pausa: sin límites ni horarios");
    await loadDevices();
  }

  async function toggleLock() {
    if (!current) return;

    const isPc = current.platform === "windows";
    const device = isPc ? "la PC" : "el teléfono";
    const goingToLock = !current.locked;
    if (goingToLock) {
      const detail = isPc
        ? "Se mostrará una pantalla de bloqueo en la cuenta de Windows donde está vinculada la PC. La orden puede tardar hasta 15 segundos."
        : "Se mostrará una pantalla de advertencia y no podrá usar ninguna app (solo llamadas y emergencias). Para desbloquearlo, vuelve aquí.";
      const ok = confirm(`¿Bloquear ${device} de ${current.name}?\n\n${detail}`);
      if (!ok) return;
    } else {
      const ok = confirm(`¿Quitar el bloqueo de ${device} de ${current.name}?`);
      if (!ok) return;
    }

    const error = await saveLock(goingToLock);

    if (error) {
      if (String(error.message).includes("locked")) {
        return toast("Falta ejecutar supabase/lock.sql en Supabase");
      }
      return toast(error.message);
    }

    toast(
      goingToLock
        ? (isPc ? "PC bloqueada: se aplica en menos de 15 segundos" : "Teléfono bloqueado")
        : (isPc ? "PC desbloqueada" : "Teléfono desbloqueado")
    );
    await loadDevices();
  }

  /**
   * Guarda el bloqueo. Al bloquear envia tambien lock_at: la PC lo compara y,
   * si es nuevo, anula el tiempo extra del PIN para que el bloqueo sea ya.
   */
  async function saveLock(locked) {
    if (!current) return null;
    const payload = { locked };
    if (locked) payload.lock_at = Date.now();

    let { error } = await db.from("devices").update(payload).eq("id", current.id);

    // Si el SQL nuevo aun no esta aplicado, bloquear como antes.
    if (error && String(error.message).includes("lock_at")) {
      ({ error } = await db.from("devices").update({ locked }).eq("id", current.id));
      if (!error) {
        toast("Falta ejecutar supabase/pc-lock.sql: el tiempo extra del PIN no se anula");
      }
    }
    return error;
  }

  /** Bloquear ya, aunque se haya dado tiempo extra con el PIN. */
  async function forceLock() {
    if (!current) return;
    const isPc = current.platform === "windows";
    const device = isPc ? "la PC" : "el teléfono";
    const ok = confirm(
      `¿Bloquear ${device} de ${current.name} ahora?\n\n` +
      "Se anula el tiempo extra del PIN. " +
      "La orden puede tardar hasta 15 segundos."
    );
    if (!ok) return;

    const error = await saveLock(true);
    if (error) return toast(error.message);
    toast(isPc ? "PC bloqueada: se aplica en menos de 15 segundos" : "Teléfono bloqueado");
    await loadDevices();
  }

  async function deleteDevice() {
    if (!current) return;
    if (!confirm(`¿Eliminar "${current.name}"? Se borrarán sus datos de uso.`)) return;
    const { error } = await db.from("devices").delete().eq("id", current.id);
    if (error) return toast(error.message);
    current = null;
    toast("Teléfono eliminado");
    await loadDevices();
  }

  async function saveLimitFor(pkg, minutes) {
    if (!current || !pkg) return;

    if (!minutes || minutes < 1) {
      const { error } = await db.from("app_limits")
        .delete().eq("device_id", current.id).eq("package", pkg);
      if (error) return toast(error.message);
      toast("App sin límite");
    } else {
      const safe = Math.min(minutes, 1440);
      const { error } = await db.from("app_limits").upsert(
        { device_id: current.id, package: pkg, daily_minutes: safe },
        { onConflict: "device_id,package" }
      );
      if (error) return toast(error.message);
      toast(`Límite guardado: ${safe} min/día`);
    }

    await loadDeviceData(current.id);
  }

  async function saveBedtime(event) {
    event.preventDefault();
    if (!current) return;

    const days = Array.from(document.querySelectorAll("#bedDays input:checked"))
      .map((c) => Number(c.value));
    if (days.length === 0) return toast("Elige al menos un día");

    const { error } = await db.from("bedtimes").insert({
      device_id: current.id,
      label: $("bedLabel").value.trim() || "Descanso",
      start_time: $("bedStart").value,
      end_time: $("bedEnd").value,
      days
    });
    if (error) return toast(error.message);

    $("bedLabel").value = "";
    toast("Horario añadido");
    loadDeviceData(current.id);
  }

  async function removeBedtime(id) {
    if (!current) return;
    const { error } = await db.from("bedtimes").delete().eq("id", id);
    if (error) return toast(error.message);
    toast("Horario eliminado");
    loadDeviceData(current.id);
  }

  document.addEventListener("DOMContentLoaded", init);
})();
