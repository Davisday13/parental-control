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
    const min = Math.floor((seconds || 0) / 60);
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
      if (session && current) loadDeviceData(current.id);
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
    $("pauseBtn").addEventListener("click", togglePause);
    $("deleteDeviceBtn").addEventListener("click", deleteDevice);
    $("limitForm").addEventListener("submit", saveLimit);
    $("bedtimeForm").addEventListener("submit", saveBedtime);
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
        `${escapeHtml(session.user.email || "")} · <a id="logoutLink">Salir</a>`;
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

  async function loadDevices() {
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
      return;
    }

    const stillExists = current && devices.some((d) => d.id === current.id);
    const targetId = stillExists ? current.id : devices[0].id;
    selectDevice(targetId);
  }

  function renderDevices() {
    const list = $("deviceList");
    list.innerHTML = devices.map((d) => `
      <li data-id="${d.id}" class="${current && current.id === d.id ? "active" : ""}">
        <span>${escapeHtml(d.name)}</span>
        <span class="dot ${isOnline(d) ? "online" : ""}"></span>
      </li>
    `).join("");

    list.querySelectorAll("li").forEach((li) => {
      li.addEventListener("click", () => selectDevice(li.dataset.id));
    });
  }

  function selectDevice(id) {
    const device = devices.find((d) => d.id === id);
    if (!device) return;
    current = device;

    $("emptyState").classList.add("hidden");
    $("deviceView").classList.remove("hidden");
    $("deviceTitle").textContent = device.name;
    $("deviceMeta").textContent = device.last_seen
      ? `Última conexión: ${new Date(device.last_seen).toLocaleString()}`
      : "Todavía no se ha conectado";
    $("pauseBtn").textContent = device.paused ? "Reanudar" : "Pausar";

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
    renderLimits();
    renderBedtimes();
    renderAppSelect();
  }

  /* ---------- render ---------- */

  function renderUsage() {
    const used = data.usage.filter((u) => u.seconds > 0);
    const total = used.reduce((sum, u) => sum + u.seconds, 0);
    $("usageTotal").textContent = used.length ? `Total: ${formatDuration(total)}` : "";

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
      return `
        <div class="usage-item ${over ? "limit" : ""}">
          <span class="name">${escapeHtml(labelFor(u.package))}</span>
          <span class="time">${formatDuration(u.seconds)}${limit ? ` / ${limit} min` : ""}</span>
          <span class="bar"><span style="width:${pct}%"></span></span>
        </div>`;
    }).join("");
  }

  function renderLimits() {
    const list = $("limitList");
    if (data.limits.length === 0) {
      list.innerHTML = `<li class="muted">Sin límites configurados.</li>`;
      return;
    }
    list.innerHTML = data.limits
      .sort((a, b) => a.daily_minutes - b.daily_minutes)
      .map((l) => `
        <li>
          <span>${escapeHtml(labelFor(l.package))} — ${l.daily_minutes} min/día</span>
          <button class="ghost danger" data-pkg="${escapeHtml(l.package)}">Quitar</button>
        </li>`).join("");

    list.querySelectorAll("button[data-pkg]").forEach((btn) => {
      btn.addEventListener("click", () => removeLimit(btn.dataset.pkg));
    });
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

  function renderAppSelect() {
    const select = $("limitApp");
    if (data.apps.length === 0) {
      select.innerHTML = `<option value="">(sin apps reportadas)</option>`;
      return;
    }
    select.innerHTML = data.apps.map((a) =>
      `<option value="${escapeHtml(a.package)}">${escapeHtml(a.label || a.package)}</option>`
    ).join("");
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
    await loadDevices();
  }

  async function togglePause() {
    if (!current) return;
    const { error } = await db
      .from("devices")
      .update({ paused: !current.paused })
      .eq("id", current.id);
    if (error) return toast(error.message);
    toast(current.paused ? "Teléfono reanudado" : "Teléfono en pausa");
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

  async function saveLimit(event) {
    event.preventDefault();
    if (!current) return;

    const pkg = $("limitApp").value;
    const minutes = parseInt($("limitMinutes").value, 10);
    if (!pkg || !minutes || minutes < 1) return toast("Elige app y minutos");

    const { error } = await db.from("app_limits").upsert(
      { device_id: current.id, package: pkg, daily_minutes: minutes },
      { onConflict: "device_id,package" }
    );
    if (error) return toast(error.message);

    $("limitMinutes").value = "";
    toast("Límite guardado");
    loadDeviceData(current.id);
  }

  async function removeLimit(pkg) {
    if (!current) return;
    const { error } = await db.from("app_limits")
      .delete().eq("device_id", current.id).eq("package", pkg);
    if (error) return toast(error.message);
    toast("Límite eliminado");
    loadDeviceData(current.id);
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
