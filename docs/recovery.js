/* Control Parental - recuperar / cambiar la contraseña del padre */
(function () {
  "use strict";

  const FLAG = "cp_recovery_pending";

  const $ = (id) => document.getElementById(id);

  function setError(text) {
    const el = $("recoveryError");
    if (el) el.textContent = text || "";
  }

  function openModal() {
    const modal = $("recoveryModal");
    if (modal) modal.classList.remove("hidden");
    const first = $("newPassword");
    if (first) first.focus();
  }

  function closeModal() {
    const modal = $("recoveryModal");
    if (modal) modal.classList.add("hidden");
  }

  function client() {
    if (window.__cpDb) return window.__cpDb;
    const cfg = window.PARENTAL_CONFIG || {};
    if (!cfg.SUPABASE_URL || !window.supabase) return null;
    return window.supabase.createClient(cfg.SUPABASE_URL, cfg.SUPABASE_ANON_KEY);
  }

  /** Espera a que Supabase procese el enlace del correo y cree la sesion. */
  async function waitForSession(db) {
    const { data } = await db.auth.getSession();
    if (data && data.session) return true;

    return await new Promise((resolve) => {
      const timer = setTimeout(() => resolve(false), 8000);
      const result = db.auth.onAuthStateChange((_event, session) => {
        if (session) {
          clearTimeout(timer);
          try { result.data.subscription.unsubscribe(); } catch (_) {}
          resolve(true);
        }
      });
    });
  }

  async function savePassword() {
    setError("");
    const p1 = $("newPassword").value;
    const p2 = $("newPassword2").value;

    if (p1.length < 6) return setError("La contraseña debe tener al menos 6 caracteres.");
    if (p1 !== p2) return setError("Las dos contraseñas no coinciden.");

    const db = client();
    if (!db) return setError("Falta configurar Supabase.");

    if (!(await waitForSession(db))) {
      return setError("El enlace ya no es válido. Pide otro correo de recuperación.");
    }

    const { error } = await db.auth.updateUser({ password: p1 });
    if (error) return setError(error.message);

    localStorage.removeItem(FLAG);
    $("newPassword").value = "";
    $("newPassword2").value = "";
    closeModal();
    alert("Contraseña cambiada. Ya puedes entrar con tu correo y la contraseña nueva.");
    history.replaceState(null, "", location.pathname);
    location.reload();
  }

  document.addEventListener("DOMContentLoaded", function () {
    const forgot = $("forgotPassword");
    if (forgot) {
      forgot.addEventListener("click", async function (event) {
        event.preventDefault();
        const email = ($("email").value || "").trim();

        if (!email) {
          alert("Escribe primero tu correo en el campo de arriba y vuelve a pulsar.");
          $("email").focus();
          return;
        }

        const db = client();
        if (!db) return alert("Falta configurar Supabase.");

        try {
          localStorage.setItem(FLAG, "1");
          const { error } = await db.auth.resetPasswordForEmail(email, {
            redirectTo: location.origin + location.pathname
          });
          if (error) throw error;
          alert(
            "Te envié un correo para crear una contraseña nueva.\n\n" +
            "Revisa la bandeja de entrada y también la carpeta de spam. " +
            "El enlace caduca, así que úsalo pronto."
          );
        } catch (err) {
          localStorage.removeItem(FLAG);
          alert("No se pudo enviar: " + (err && err.message ? err.message : err));
        }
      });
    }

    const save = $("saveNewPassword");
    if (save) save.addEventListener("click", savePassword);

    const close = $("closeRecovery");
    if (close) close.addEventListener("click", closeModal);

    const recoveryInUrl =
      location.hash.indexOf("type=recovery") >= 0 ||
      location.search.indexOf("type=recovery") >= 0;

    if (localStorage.getItem(FLAG) === "1" || recoveryInUrl) {
      setTimeout(async function () {
        const db = client();
        if (!db) return;

        db.auth.onAuthStateChange(function (event) {
          if (event === "PASSWORD_RECOVERY") openModal();
        });

        if (await waitForSession(db)) {
          openModal();
        } else if (!recoveryInUrl) {
          localStorage.removeItem(FLAG);
        }
      }, 800);
    }
  });
})();
