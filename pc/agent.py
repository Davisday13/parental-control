"""
Control Parental - agente para Windows.

Cuenta el tiempo de uso de la PC, lo sincroniza con el panel del padre
(Supabase) y muestra una pantalla de bloqueo a pantalla completa cuando
se acaba el tiempo diario, llega el horario de descanso o el padre
bloquea el equipo desde el panel.

Uso:
    ControlParentalPC.exe --run        arranca el control (lo normal)
    ControlParentalPC.exe --setup      abre la ventana de configuracion
    ControlParentalPC.exe --uninstall  quita el arranque automatico

Solo usa la biblioteca estandar de Python (tkinter incluido).
"""

import ctypes
import hashlib
import hmac
import json
import os
import platform as _platform
import secrets
import shutil
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid
from datetime import date, datetime
from xml.sax.saxutils import escape as xml_escape

import tkinter as tk
from tkinter import font as tkfont

# ---------------------------------------------------------------------------
# Configuracion
# ---------------------------------------------------------------------------

SUPABASE_URL = "https://ijqexuilgougtnkrdmdx.supabase.co"
SUPABASE_KEY = "sb_publishable_3kiT0aYOj6ETuCZDW0VZQw_yjtvCmc7"

APP_TITLE = "Control Parental"
VERSION = "1.0.7"
TASK_NAME = "ControlParentalPC"


def version_tuple(value):
    """Convierte '1.0.3' en (1, 0, 3) para comparar versiones."""
    parts = []
    for piece in str(value or "").split("."):
        try:
            parts.append(int(piece))
        except ValueError:
            parts.append(0)
    return tuple(parts)
RUN_KEY = "ControlParentalPC"
PC_PACKAGE = "windows.pc"
# Tiempo que el PIN del padre desbloquea la PC (el telefono sigue con 15).
GRACE_MINUTES = 60
# Cada cuanto se habla con el panel. Bajo = los botones del panel llegan antes.
SYNC_SECONDS = 15

BASE_DIR = os.path.join(
    os.environ.get("LOCALAPPDATA") or os.path.expanduser("~"),
    "ControlParentalPC",
)
CONFIG_PATH = os.path.join(BASE_DIR, "config.json")
SETUP_FLAG = os.path.join(BASE_DIR, "open_setup.flag")
LOG_PATH = os.path.join(BASE_DIR, "agent.log")
INSTALL_EXE = os.path.join(BASE_DIR, "ControlParentalPC.exe")

DEFAULTS = {
    "paired": False,
    "token": "",
    "device_id": "",
    "name": "",
    "pin_salt": "",
    "pin_hash": "",
    "day": "",
    "seconds": 0,
    "paused": False,
    "locked": False,
    "lock_message": "",
    "phone_limit_minutes": 0,
    "bedtimes": [],
    "grace_until": 0,
    "lock_at": 0,
    "last_sync": 0,
    "last_error": "",
    "agent_version": "",
}

STATE = {"blocked": False}


def log(message):
    try:
        os.makedirs(BASE_DIR, exist_ok=True)
        if os.path.exists(LOG_PATH) and os.path.getsize(LOG_PATH) > 300_000:
            try:
                os.replace(LOG_PATH, LOG_PATH + ".1")
            except OSError:
                pass
        with open(LOG_PATH, "a", encoding="utf-8") as fh:
            fh.write(f"{datetime.now():%Y-%m-%d %H:%M:%S}  {message}\n")
    except OSError:
        pass


class Store:
    """Configuracion y contador local, seguros entre hilos."""

    def __init__(self):
        self.lock = threading.RLock()
        self.data = dict(DEFAULTS)
        self.load()

    def load(self):
        try:
            with open(CONFIG_PATH, "r", encoding="utf-8") as fh:
                loaded = json.load(fh)
            if isinstance(loaded, dict):
                for key in DEFAULTS:
                    if key in loaded:
                        self.data[key] = loaded[key]
        except (OSError, ValueError):
            pass

    def save(self):
        with self.lock:
            snapshot = dict(self.data)
        try:
            os.makedirs(BASE_DIR, exist_ok=True)
            tmp = CONFIG_PATH + ".tmp"
            with open(tmp, "w", encoding="utf-8") as fh:
                json.dump(snapshot, fh, ensure_ascii=False, indent=1)
            os.replace(tmp, CONFIG_PATH)
        except OSError as exc:
            log(f"no se pudo guardar la configuracion: {exc}")

    def get(self, key, default=None):
        with self.lock:
            return self.data.get(key, default)

    def update(self, **values):
        with self.lock:
            self.data.update(values)


# ---------------------------------------------------------------------------
# Windows: sesion activa
# ---------------------------------------------------------------------------

kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
user32 = ctypes.WinDLL("user32", use_last_error=True)
kernel32.GetTickCount64.restype = ctypes.c_ulonglong
user32.OpenInputDesktop.argtypes = [ctypes.c_uint, ctypes.c_bool, ctypes.c_uint]
user32.OpenInputDesktop.restype = ctypes.c_void_p
user32.CloseDesktop.argtypes = [ctypes.c_void_p]


class LASTINPUTINFO(ctypes.Structure):
    _fields_ = [("cbSize", ctypes.c_uint), ("dwTime", ctypes.c_uint)]


class RECT(ctypes.Structure):
    _fields_ = [
        ("left", ctypes.c_long),
        ("top", ctypes.c_long),
        ("right", ctypes.c_long),
        ("bottom", ctypes.c_long),
    ]


user32.GetForegroundWindow.restype = ctypes.c_void_p
user32.GetWindowRect.argtypes = [ctypes.c_void_p, ctypes.POINTER(RECT)]
user32.GetAncestor.argtypes = [ctypes.c_void_p, ctypes.c_uint]
user32.GetAncestor.restype = ctypes.c_void_p
user32.SetForegroundWindow.argtypes = [ctypes.c_void_p]
user32.BringWindowToTop.argtypes = [ctypes.c_void_p]
user32.SetFocus.argtypes = [ctypes.c_void_p]
user32.GetWindowThreadProcessId.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_ulong)]
user32.AttachThreadInput.argtypes = [ctypes.c_ulong, ctypes.c_ulong, ctypes.c_bool]
kernel32.GetCurrentThreadId.restype = ctypes.c_ulong


def force_foreground(hwnd):
    """Pone la ventana delante y le da el teclado aunque Windows se resista."""
    if not hwnd:
        return
    root = user32.GetAncestor(hwnd, 2) or hwnd  # GA_ROOT
    foreground = user32.GetForegroundWindow()
    if not foreground:
        user32.BringWindowToTop(root)
        user32.SetForegroundWindow(root)
        return
    other = user32.GetWindowThreadProcessId(foreground, None)
    current = kernel32.GetCurrentThreadId()
    if other and other != current:
        user32.AttachThreadInput(current, other, True)
        try:
            user32.BringWindowToTop(root)
            user32.SetForegroundWindow(root)
            user32.SetFocus(root)
        finally:
            user32.AttachThreadInput(current, other, False)
    else:
        user32.BringWindowToTop(root)
        user32.SetForegroundWindow(root)


def desktop_unlocked():
    """False cuando la sesion esta bloqueada o en la pantalla de inicio."""
    handle = user32.OpenInputDesktop(0, False, 0x0100)
    if not handle:
        return False
    user32.CloseDesktop(handle)
    return True


def idle_seconds():
    info = LASTINPUTINFO()
    info.cbSize = ctypes.sizeof(info)
    if not user32.GetLastInputInfo(ctypes.byref(info)):
        return 0
    return max(0.0, (kernel32.GetTickCount64() - info.dwTime) / 1000.0)


def fullscreen_foreground():
    """Verdadero si la ventana activa ocupa toda la pantalla (video, juego)."""
    handle = user32.GetForegroundWindow()
    if not handle:
        return False
    rect = RECT()
    if not user32.GetWindowRect(handle, ctypes.byref(rect)):
        return False
    width = user32.GetSystemMetrics(0)
    height = user32.GetSystemMetrics(1)
    return (rect.right - rect.left) >= width - 2 and (rect.bottom - rect.top) >= height - 2


def session_active():
    """Cuenta si la sesion esta abierta y hay uso reciente o pantalla completa."""
    if not desktop_unlocked():
        return False
    return idle_seconds() < 900 or fullscreen_foreground()


# ---------------------------------------------------------------------------
# Supabase
# ---------------------------------------------------------------------------

def rpc(function, payload, timeout=25):
    body = json.dumps(payload).encode("utf-8")
    request = urllib.request.Request(
        f"{SUPABASE_URL}/rest/v1/rpc/{function}",
        data=body,
        method="POST",
        headers={
            "apikey": SUPABASE_KEY,
            "Content-Type": "application/json",
            "Accept": "application/json",
        },
    )
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            raw = response.read().decode("utf-8")
            return json.loads(raw) if raw.strip() else None
    except urllib.error.HTTPError as exc:
        try:
            message = json.loads(exc.read().decode("utf-8")).get("message", "")
        except Exception:
            message = ""
        raise RuntimeError(message or f"http_{exc.code}") from None
    except urllib.error.URLError as exc:
        raise RuntimeError(f"sin conexion ({exc.reason})") from None


def server_reachable(timeout=8):
    """Comprueba DNS, TLS y que el servidor de Supabase responda."""
    request = urllib.request.Request(
        f"{SUPABASE_URL}/auth/v1/health",
        headers={"apikey": SUPABASE_KEY, "Accept": "application/json"},
    )
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return 200 <= response.status < 500
    except urllib.error.HTTPError:
        # Un 4xx tambien demuestra que el servidor esta accesible.
        return True


def pair_device(code, name):
    token = secrets.token_hex(32)
    rows = rpc(
        "pair_device",
        {
            "p_code": code.strip().upper(),
            "p_device_uid": uuid.uuid4().hex,
            "p_name": name.strip(),
            "p_token": token,
            "p_platform": "windows",
        },
    )
    row = rows[0] if isinstance(rows, list) and rows else None
    if not row:
        raise RuntimeError("respuesta vacia del servidor")
    return token, row["device_id"], row.get("device_name") or name


def merge_config(data, config, now=None):
    """Aplica la configuracion que llega del panel al estado local.

    Un bloqueo NUEVO desde el panel (lock_at mayor que el ultimo visto) anula
    el tiempo extra que el padre haya dado con su PIN. Sin esto, pulsar
    "Bloquear" mientras la PC estaba en tiempo extra no hacia nada hasta que
    terminara la hora.
    """
    now = time.time() if now is None else float(now)
    cleared_grace = False

    server_lock_at = int(config.get("lock_at") or 0)
    local_lock_at = int(data.get("lock_at") or 0)
    server_locked = bool(config.get("locked"))
    new_lock = server_locked and (
        server_lock_at > local_lock_at or not data.get("locked")
    )

    if server_lock_at > local_lock_at:
        data["lock_at"] = server_lock_at
    if new_lock and float(data.get("grace_until") or 0) > now:
        data["grace_until"] = 0
        cleared_grace = True

    data["paused"] = bool(config.get("paused"))
    data["locked"] = server_locked
    data["lock_message"] = config.get("lock_message") or ""
    data["phone_limit_minutes"] = int(config.get("phone_limit_minutes") or 0)
    data["bedtimes"] = config.get("bedtimes") or []
    data["last_sync"] = time.time()
    data["last_error"] = ""
    if config.get("name"):
        data["name"] = config["name"]
    return cleared_grace


def sync_once(store):
    today = date.today().isoformat()
    with store.lock:
        if store.data["day"] != today:
            store.data["day"] = today
            store.data["seconds"] = 0
        seconds = int(store.data["seconds"])
        token = store.data["token"]

    items = [
        {
            "package": PC_PACKAGE,
            "seconds": seconds,
            "label": "Windows · " + (os.environ.get("USERNAME") or "usuario"),
            "version": _platform.version()[:40],
        }
    ]
    config = rpc("sync_device", {"p_token": token, "p_day": today, "p_items": items})
    if not isinstance(config, dict):
        raise RuntimeError("respuesta invalida del servidor")

    with store.lock:
        cleared_grace = merge_config(store.data, config)
    store.save()

    if cleared_grace:
        log("bloqueo nuevo desde el panel: se anula el tiempo extra del PIN")


# ---------------------------------------------------------------------------
# Horarios y bloqueo
# ---------------------------------------------------------------------------

def in_bedtime(bedtimes):
    now = datetime.now()
    weekday = (now.weekday() + 1) % 7  # 0 = domingo, igual que el telefono
    clock = now.strftime("%H:%M")

    for item in bedtimes or []:
        if not item.get("enabled", True):
            continue
        days = item.get("days") or []
        start = item.get("start") or "00:00"
        end = item.get("end") or "00:00"
        if start <= end:
            if weekday in days and start <= clock < end:
                return True
        else:
            # Cruza la medianoche: el dia que cuenta es el de la hora de inicio.
            if clock >= start and weekday in days:
                return True
            if clock < end and ((weekday - 1) % 7) in days:
                return True
    return False


def block_reason(store):
    with store.lock:
        data = dict(store.data)

    if not data.get("paired"):
        return None
    if data.get("grace_until", 0) > time.time():
        return None
    if data.get("locked"):
        return data.get("lock_message") or "El equipo fue bloqueado desde el panel."
    if data.get("paused"):
        return None
    if in_bedtime(data.get("bedtimes")):
        return "Es hora de descansar. El equipo se desbloquea cuando termine el horario."
    limit = int(data.get("phone_limit_minutes") or 0)
    if limit > 0 and int(data.get("seconds") or 0) >= limit * 60:
        return "Se acabó el tiempo de uso de hoy."
    return None


# ---------------------------------------------------------------------------
# PIN
# ---------------------------------------------------------------------------

def make_pin(pin, salt=None):
    salt = salt or secrets.token_bytes(16)
    digest = hashlib.pbkdf2_hmac("sha256", pin.encode("utf-8"), salt, 120_000)
    return salt.hex(), digest.hex()


def check_pin(store, pin):
    salt_hex = store.get("pin_salt") or ""
    hash_hex = store.get("pin_hash") or ""
    if not salt_hex or not hash_hex:
        return False
    try:
        salt = bytes.fromhex(salt_hex)
    except ValueError:
        return False
    digest = hashlib.pbkdf2_hmac("sha256", pin.encode("utf-8"), salt, 120_000)
    return hmac.compare_digest(digest.hex(), hash_hex)


def valid_pin(pin):
    return pin.isdigit() and 4 <= len(pin) <= 8


def grant_grace(store, minutes=None):
    """Deja pasar el control durante `minutes` (por defecto GRACE_MINUTES)."""
    until = time.time() + (minutes or GRACE_MINUTES) * 60
    store.update(grace_until=until)
    store.save()
    log(f"desbloqueado con PIN hasta {datetime.fromtimestamp(until):%H:%M}")
    return until


# ---------------------------------------------------------------------------
# Arranque automatico
# ---------------------------------------------------------------------------

def is_admin():
    try:
        return bool(ctypes.windll.shell32.IsUserAnAdmin())
    except Exception:  # noqa: BLE001
        return False


def ensure_installed():
    """Deja una copia fija del programa fuera de Descargas."""
    if not getattr(sys, "frozen", False):
        return
    source = os.path.abspath(sys.executable)
    if os.path.normcase(source) == os.path.normcase(INSTALL_EXE):
        return
    try:
        os.makedirs(BASE_DIR, exist_ok=True)
        temporary = INSTALL_EXE + ".new"
        shutil.copy2(source, temporary)
        os.replace(temporary, INSTALL_EXE)
        log(f"copia estable creada en {INSTALL_EXE}")
    except OSError as exc:
        log(f"no se pudo crear la copia estable: {exc}")


def launch_parts():
    """Devuelve (ejecutable, argumentos) para el arranque automatico."""
    if getattr(sys, "frozen", False):
        exe = INSTALL_EXE if os.path.exists(INSTALL_EXE) else os.path.abspath(sys.executable)
        return exe, "--run"
    pythonw = os.path.join(os.path.dirname(sys.executable), "pythonw.exe")
    if not os.path.exists(pythonw):
        pythonw = sys.executable
    return pythonw, f'"{os.path.abspath(__file__)}" --run'


def exe_command():
    exe, arguments = launch_parts()
    return f'"{exe}" {arguments}'


def current_sid():
    try:
        result = subprocess.run(
            ["whoami", "/user", "/fo", "csv", "/nh"],
            capture_output=True,
            text=True,
            timeout=15,
            creationflags=0x08000000,
        )
        sid = result.stdout.strip().split(",")[-1].strip().strip('"')
        if sid.upper().startswith("S-1-"):
            return sid
    except Exception:  # noqa: BLE001
        pass
    return f'{os.environ.get("USERDOMAIN", "")}\\{os.environ.get("USERNAME", "")}'


def task_xml(exe, arguments):
    sid = xml_escape(current_sid())
    command = xml_escape(exe)
    args = xml_escape(arguments)
    start = datetime.now().strftime("%Y-%m-%dT%H:%M:%S")
    return f'''<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <RegistrationInfo>
    <Author>{sid}</Author>
    <Description>Control Parental: mantiene abierto el control de tiempo.</Description>
  </RegistrationInfo>
  <Principals>
    <Principal id="Author">
      <UserId>{sid}</UserId>
      <LogonType>InteractiveToken</LogonType>
      <RunLevel>LeastPrivilege</RunLevel>
    </Principal>
  </Principals>
  <Settings>
    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
    <AllowHardTerminate>false</AllowHardTerminate>
    <StartWhenAvailable>true</StartWhenAvailable>
    <RunOnlyIfNetworkAvailable>false</RunOnlyIfNetworkAvailable>
    <IdleSettings>
      <StopOnIdleEnd>false</StopOnIdleEnd>
      <RestartOnIdle>false</RestartOnIdle>
    </IdleSettings>
    <AllowStartOnDemand>true</AllowStartOnDemand>
    <Enabled>true</Enabled>
    <Hidden>false</Hidden>
    <RunOnlyIfIdle>false</RunOnlyIfIdle>
    <WakeToRun>false</WakeToRun>
    <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>
    <Priority>7</Priority>
  </Settings>
  <Triggers>
    <LogonTrigger>
      <Enabled>true</Enabled>
      <Delay>PT10S</Delay>
      <UserId>{sid}</UserId>
    </LogonTrigger>
    <TimeTrigger>
      <StartBoundary>{start}</StartBoundary>
      <Enabled>true</Enabled>
      <Repetition>
        <Interval>PT1M</Interval>
        <StopAtDurationEnd>false</StopAtDurationEnd>
      </Repetition>
    </TimeTrigger>
  </Triggers>
  <Actions Context="Author">
    <Exec>
      <Command>{command}</Command>
      <Arguments>{args}</Arguments>
    </Exec>
  </Actions>
</Task>
'''


def register_task(exe, arguments):
    xml_path = os.path.join(BASE_DIR, "task.xml")
    try:
        os.makedirs(BASE_DIR, exist_ok=True)
        with open(xml_path, "w", encoding="utf-16") as handle:
            handle.write(task_xml(exe, arguments))
        result = subprocess.run(
            ["schtasks", "/create", "/f", "/tn", TASK_NAME, "/xml", xml_path],
            capture_output=True,
            text=True,
            errors="replace",
            timeout=30,
            creationflags=0x08000000,
        )
        if result.returncode == 0:
            log("tarea de vigilancia creada")
            return True
        log(f"no se pudo crear la tarea XML: {result.stderr.strip()}")
    except Exception as exc:  # noqa: BLE001
        log(f"no se pudo crear la tarea XML: {exc}")
    finally:
        try:
            os.remove(xml_path)
        except OSError:
            pass

    # Respaldo para equipos donde la tarea XML no se pueda registrar.
    try:
        result = subprocess.run(
            [
                "schtasks", "/create", "/f", "/sc", "minute", "/mo", "1",
                "/tn", TASK_NAME, "/tr", f'"{exe}" {arguments}', "/it",
            ],
            capture_output=True,
            text=True,
            errors="replace",
            timeout=30,
            creationflags=0x08000000,
        )
        if result.returncode == 0:
            log("tarea de vigilancia creada (modo simple)")
            return True
        log(f"no se pudo crear la tarea: {result.stderr.strip()}")
    except Exception as exc:  # noqa: BLE001
        log(f"no se pudo crear la tarea: {exc}")
    return False


def install_autostart():
    import winreg

    ensure_installed()
    exe, arguments = launch_parts()
    command = f'"{exe}" {arguments}'

    try:
        with winreg.CreateKeyEx(
            winreg.HKEY_CURRENT_USER,
            r"Software\Microsoft\Windows\CurrentVersion\Run",
            0,
            winreg.KEY_SET_VALUE,
        ) as key:
            winreg.SetValueEx(key, RUN_KEY, 0, winreg.REG_SZ, command)
        log("arranque automatico registrado")
    except OSError as exc:
        log(f"no se pudo crear el arranque automatico: {exc}")

    register_task(exe, arguments)


def remove_autostart():
    import winreg

    # Primero la tarea: si se borra despues, puede volver a abrir el agente
    # y recrear el arranque automatico.
    try:
        subprocess.run(
            ["schtasks", "/delete", "/f", "/tn", TASK_NAME],
            capture_output=True,
            timeout=30,
            creationflags=0x08000000,
        )
    except Exception:  # noqa: BLE001
        pass

    try:
        with winreg.OpenKey(
            winreg.HKEY_CURRENT_USER,
            r"Software\Microsoft\Windows\CurrentVersion\Run",
            0,
            winreg.KEY_SET_VALUE,
        ) as key:
            winreg.DeleteValue(key, RUN_KEY)
    except OSError:
        pass


def protection_status():
    import winreg

    run_ok = False
    try:
        with winreg.OpenKey(
            winreg.HKEY_CURRENT_USER,
            r"Software\Microsoft\Windows\CurrentVersion\Run",
        ) as key:
            value, _ = winreg.QueryValueEx(key, RUN_KEY)
            run_ok = bool(value) and os.path.normcase(value.strip()) == os.path.normcase(
                exe_command().strip()
            )
    except OSError:
        pass

    task_ok = False
    try:
        result = subprocess.run(
            ["schtasks", "/query", "/tn", TASK_NAME],
            capture_output=True,
            timeout=15,
            creationflags=0x08000000,
        )
        task_ok = result.returncode == 0
    except Exception:  # noqa: BLE001
        pass
    return run_ok, task_ok


# ---------------------------------------------------------------------------
# Hilos de fondo
# ---------------------------------------------------------------------------

def clock_loop(store):
    last_save = time.time()
    while True:
        time.sleep(5)
        today = date.today().isoformat()
        with store.lock:
            if store.data["day"] != today:
                store.data["day"] = today
                store.data["seconds"] = 0
        if STATE["blocked"] or not session_active():
            continue
        with store.lock:
            store.data["seconds"] = int(store.data["seconds"]) + 5
        if time.time() - last_save >= 20:
            store.save()
            last_save = time.time()


def sync_loop(store):
    while True:
        if store.get("paired"):
            try:
                sync_once(store)
            except Exception as exc:  # noqa: BLE001
                message = str(exc)[:200]
                if store.get("last_error") != message:
                    log(f"sync: {message}")
                    store.update(last_error=message)
                    store.save()
        time.sleep(SYNC_SECONDS)


# ---------------------------------------------------------------------------
# Ventana de bloqueo
# ---------------------------------------------------------------------------

class BlockWindow:
    def __init__(self, app, reason):
        self.app = app
        self.store = app.store
        self.attempts = 0
        self.paused_until = 0

        win = tk.Toplevel(app.root)
        self.win = win
        win.overrideredirect(True)
        win.attributes("-topmost", True)
        win.configure(bg="#0b1a16")
        width = win.winfo_screenwidth()
        height = win.winfo_screenheight()
        win.geometry(f"{width}x{height}+0+0")
        win.protocol("WM_DELETE_WINDOW", lambda: None)
        win.bind("<Alt-F4>", lambda event: "break")
        win.bind("<Escape>", lambda event: "break")
        win.bind("<Button-1>", lambda event: self.entry.focus_set())

        box = tk.Frame(win, bg="#0b1a16")
        box.place(relx=0.5, rely=0.5, anchor="center")

        tk.Label(
            box, text="Control Parental", bg="#0b1a16", fg="#7dd3b0",
            font=("Segoe UI", 16, "bold"),
        ).pack(pady=(0, 18))

        tk.Label(
            box, text=reason, bg="#0b1a16", fg="#ffffff",
            font=("Segoe UI", 26, "bold"), wraplength=900, justify="center",
        ).pack(pady=(0, 10))

        used = int(self.store.get("seconds") or 0)
        limit = int(self.store.get("phone_limit_minutes") or 0)
        if limit > 0:
            detail = (
                f"Hoy usó {used // 3600} h {(used % 3600) // 60} min de {limit} min.\n"
                "Pide el PIN a tu papá o mamá para 1 hora más."
            )
        else:
            detail = "Pide el PIN a tu papá o mamá para seguir usando la PC 1 hora más."
        tk.Label(
            box, text=detail, bg="#0b1a16", fg="#9fb3ab",
            font=("Segoe UI", 14),
        ).pack(pady=(0, 28))

        tk.Label(
            box, text="PIN del padre", bg="#0b1a16", fg="#cfe3d9",
            font=("Segoe UI", 12),
        ).pack(pady=(0, 6))

        self.entry = tk.Entry(
            box, show="\u2022", justify="center", width=10,
            font=("Segoe UI", 24), relief="flat", bg="#132a24", fg="#ffffff",
            insertbackground="#ffffff",
        )
        self.entry.pack(ipady=6, pady=(0, 10))
        self.entry.bind("<Return>", lambda event: self.try_unlock())

        tk.Button(
            box, text="Desbloquear", command=self.try_unlock,
            font=("Segoe UI", 13, "bold"), bg="#1e6f5c", fg="#ffffff",
            activebackground="#185a4a", activeforeground="#ffffff",
            relief="flat", padx=28, pady=8, cursor="hand2",
        ).pack()

        self.error = tk.Label(
            box, text="", bg="#0b1a16", fg="#ff9a8a", font=("Segoe UI", 11),
        )
        self.error.pack(pady=(12, 0))

        win.after(50, self.focus)
        win.after(800, self.keep_on_top)
        try:
            win.grab_set_global()
        except tk.TclError:
            pass

    def focus(self):
        try:
            self.win.lift()
            force_foreground(self.win.winfo_id())
            self.win.focus_force()
            self.entry.focus_set()
        except tk.TclError:
            pass

    def keep_on_top(self):
        try:
            if not self.win.winfo_exists():
                return
            self.win.attributes("-topmost", True)
            self.win.lift()
            force_foreground(self.win.winfo_id())
        except tk.TclError:
            return
        self.win.after(800, self.keep_on_top)

    def try_unlock(self):
        if time.time() < self.paused_until:
            return
        pin = self.entry.get().strip()
        self.entry.delete(0, "end")
        if check_pin(self.store, pin):
            grant_grace(self.store)
            self.app.clear_block()
            return

        self.attempts += 1
        left = 5 - (self.attempts % 5)
        if self.attempts % 5 == 0:
            self.paused_until = time.time() + 60
            self.error.config(text="Demasiados intentos. Espera 1 minuto.")
        else:
            self.error.config(text=f"PIN incorrecto. Te quedan {left} intentos.")

    def close(self):
        try:
            self.win.grab_release()
            self.win.destroy()
        except tk.TclError:
            pass


# ---------------------------------------------------------------------------
# Ventana de configuracion
# ---------------------------------------------------------------------------

class SetupWindow:
    def __init__(self, app):
        self.app = app
        self.store = app.store
        self.busy = False

        win = tk.Toplevel(app.root)
        self.win = win
        win.title(
            f"Control Parental v{VERSION} - "
            + ("Equipo vinculado" if self.store.get("paired") else "Configurar PC")
        )
        win.configure(bg="#f6faf8")
        win.resizable(False, False)
        win.attributes("-topmost", True)

        pad = {"padx": 26}
        tk.Label(
            win, text=f"Control Parental v{VERSION}", bg="#f6faf8", fg="#1e6f5c",
            font=("Segoe UI", 18, "bold"),
        ).pack(pady=(16, 2), **pad)
        tk.Label(
            win,
            text=(
                "Este equipo ya está bajo control parental."
                if self.store.get("paired")
                else "Configura esta PC para controlar su tiempo de uso."
            ),
            bg="#f6faf8", fg="#4b635b", font=("Segoe UI", 10),
        ).pack(pady=(0, 10), **pad)

        if is_admin():
            tk.Label(
                win,
                text=(
                    "Estás en una cuenta de administrador. Para que el niño no "
                    "pueda cerrar el control, instálalo dentro de la cuenta del niño. "
                    "Si el panel ya muestra esta PC en línea, esa copia está en otra "
                    "cuenta de Windows: cierra esta ventana sin vincular."
                ),
                bg="#fff4e5", fg="#8a5a00", font=("Segoe UI", 9),
                wraplength=360, justify="left", padx=10, pady=8,
            ).pack(padx=26, pady=(0, 12), fill="x")

        account = os.environ.get("USERNAME", "")
        tk.Label(
            win,
            text="Cuenta de Windows: "
            + (account or "desconocida")
            + ("  (administrador)" if is_admin() else ""),
            bg="#f6faf8", fg="#4b635b", font=("Segoe UI", 9), anchor="w",
        ).pack(padx=26, fill="x", pady=(0, 6))

        self.paired = bool(self.store.get("paired"))
        self.banner = None
        self.banner_detail = None
        self.change_btn = None
        if self.paired:
            self.banner = tk.Frame(win, bg="#e8f3ee")
            self.banner.pack(padx=26, pady=(0, 10), fill="x")
            tk.Label(
                self.banner, text="Equipo vinculado", bg="#e8f3ee", fg="#1e6f5c",
                font=("Segoe UI", 13, "bold"), anchor="w",
            ).pack(fill="x", padx=12, pady=(8, 0))
            self.banner_detail = tk.Label(
                self.banner, text=self.paired_text(), bg="#e8f3ee", fg="#2c3e38",
                font=("Segoe UI", 9), justify="left", anchor="w", wraplength=340,
            )
            self.banner_detail.pack(fill="x", padx=12, pady=(0, 8))

        form = tk.Frame(win, bg="#f6faf8")
        form.pack(padx=26, fill="x")
        self.form = form

        self.name = self.field(form, "Nombre del equipo", self.store.get("name") or _platform.node())
        self.code = self.field(
            form, "Código del panel", "",
            hint="8 caracteres que genera el panel (vence en 1 hora)",
        )
        self.pin = self.field(form, "PIN del padre", "", secret=True, hint="4 a 8 números")
        self.pin2 = self.field(form, "Repetir PIN", "", secret=True)

        self.current_pin = None
        if self.store.get("paired"):
            self.current_pin = self.field(
                form, "PIN actual (solo para cambiar el PIN)", "", secret=True
            )

        self.status = tk.Label(
            form, text="", bg="#f6faf8", fg="#a33b3b", font=("Segoe UI", 10),
            wraplength=360, justify="left",
        )
        self.status.pack(fill="x", pady=(2, 4))

        self.button = tk.Button(
            form, text="Vincular equipo" if not self.store.get("paired") else "Guardar cambios",
            command=self.submit, font=("Segoe UI", 12, "bold"),
            bg="#1e6f5c", fg="#ffffff", activebackground="#185a4a",
            activeforeground="#ffffff", disabledforeground="#ffffff",
            relief="flat", pady=7, cursor="hand2",
        )
        self.button.pack(fill="x")

        self.info = tk.Label(
            win, text=self.status_text(), bg="#f6faf8", fg="#4b635b",
            font=("Segoe UI", 9), wraplength=360, justify="left",
        )
        self.info.pack(padx=26, pady=(10, 2), fill="x")

        self.protect = tk.Label(
            win, text=self.protection_text(), bg="#f6faf8", fg="#4b635b",
            font=("Segoe UI", 9), wraplength=360, justify="left",
        )
        self.protect.pack(padx=26, pady=(2, 1), fill="x")

        tools = tk.Frame(win, bg="#f6faf8")
        tools.pack(pady=(1, 0))

        self.repair_btn = tk.Button(
            tools, text="Reparar protección", command=self.repair,
            font=("Segoe UI", 10), bg="#e8f3ee", fg="#1e6f5c",
            activebackground="#d7ebe2", activeforeground="#1e6f5c",
            disabledforeground="#9fb3ab", relief="flat", cursor="hand2", pady=3,
            state="normal" if self.store.get("paired") else "disabled",
        )
        self.repair_btn.pack(side="left", padx=(0, 6))

        self.test_btn = tk.Button(
            tools, text="Probar conexión", command=self.test_connection,
            font=("Segoe UI", 10), bg="#e8f3ee", fg="#1e6f5c",
            activebackground="#d7ebe2", activeforeground="#1e6f5c",
            relief="flat", cursor="hand2", pady=3,
        )
        self.test_btn.pack(side="left")

        tk.Label(
            win,
            text=(
                "Puedes cerrar esta ventana: el programa sigue en segundo plano."
                if self.paired
                else "Puedes cerrar esta ventana: el programa sigue en segundo plano. "
                "Si aún no está vinculado, el control no se aplica."
            ),
            bg="#f6faf8", fg="#7a8f87", font=("Segoe UI", 8),
            wraplength=360, justify="left",
        ).pack(padx=26, pady=(6, 0), fill="x")

        if self.paired:
            form.pack_forget()
            self.change_btn = tk.Button(
                win, text="Cambiar PIN o vincular otro equipo",
                command=self.show_form, font=("Segoe UI", 10),
                bg="#e8f3ee", fg="#1e6f5c", activebackground="#d7ebe2",
                activeforeground="#1e6f5c", relief="flat", cursor="hand2", pady=3,
            )
            self.change_btn.pack(pady=(2, 0))

        tk.Button(
            win, text="Cerrar", command=self.close, font=("Segoe UI", 10),
            bg="#f6faf8", fg="#4b635b", relief="flat", cursor="hand2",
        ).pack(pady=(0, 8))

        win.update_idletasks()
        x = (win.winfo_screenwidth() - win.winfo_width()) // 2
        y = (win.winfo_screenheight() - win.winfo_height()) // 3
        win.geometry(f"+{max(0, x)}+{max(0, y)}")
        win.after(100, self.bring_to_front)

    def bring_to_front(self):
        try:
            self.win.lift()
            self.win.attributes("-topmost", True)
            self.win.after(700, lambda: self.win.attributes("-topmost", False))
            self.win.focus_force()
        except tk.TclError:
            pass
        if not self.paired:
            self.name.focus_set()

    def show_form(self):
        if self.form is None:
            return
        self.form.pack(padx=26, fill="x", before=self.info)
        if self.change_btn is not None:
            self.change_btn.pack_forget()
        self.bring_to_front()
        self.name.focus_set()

    def paired_text(self):
        name = self.store.get("name") or _platform.node()
        last = self.store.get("last_sync") or 0
        when = datetime.fromtimestamp(last).strftime("%d/%m %H:%M") if last else "todavía no"
        data = self.store.data
        limit = int(data.get("phone_limit_minutes") or 0)
        used = int(data.get("seconds") or 0) // 60
        if limit > 0:
            remaining = max(0, limit - used)
            time_line = f"Tiempo restante hoy: {remaining} min (límite {limit} min)."
        else:
            time_line = "Sin límite diario configurado."
        return (
            f"Nombre: {name}\n"
            f"Cuenta de Windows: {os.environ.get('USERNAME', '')}\n"
            f"Última sincronización: {when}\n"
            f"{time_line}\n"
            "No necesitas escribir el código otra vez: el control ya está activo."
        )

    def field(self, parent, label, value, secret=False, hint=""):
        tk.Label(
            parent, text=label, bg="#f6faf8", fg="#2c3e38",
            font=("Segoe UI", 10, "bold"), anchor="w",
        ).pack(fill="x", pady=(4, 1))
        entry = tk.Entry(
            parent, font=("Segoe UI", 12), show="\u2022" if secret else "",
            relief="solid", bd=1, bg="#ffffff", fg="#12221d",
        )
        entry.insert(0, value)
        entry.pack(fill="x", ipady=3)
        if hint:
            tk.Label(
                parent, text=hint, bg="#f6faf8", fg="#7a8f87",
                font=("Segoe UI", 8), anchor="w",
            ).pack(fill="x")
        return entry

    def status_text(self):
        if self.store.get("paired"):
            last = self.store.get("last_sync") or 0
            when = datetime.fromtimestamp(last).strftime("%d/%m %H:%M") if last else "todavía no"
            error = self.store.get("last_error")
            text = f"Equipo vinculado. Última sincronización: {when}."
            if error:
                text += f"\nÚltimo error: {error}"
            return text
        return (
            "Aún no está vinculado: el control no está activo.\n"
            "Genera un código en el panel del padre (vence en 1 hora) y escríbelo aquí.\n"
            "Si el panel ya muestra esta PC en línea, está vinculada en otra cuenta "
            "de Windows: no la vincules otra vez."
        )

    def test_connection(self):
        self.test_btn.config(state="disabled", text="Comprobando…")
        self.status.config(
            text="Comprobando conexión con el servidor…", fg="#4b635b"
        )
        threading.Thread(target=self._test_connection, daemon=True).start()

    def _test_connection(self):
        try:
            if self.store.get("paired"):
                sync_once(self.store)
                message = (
                    "Conexión correcta. La PC ya quedó marcada en línea en el panel."
                )
            else:
                server_reachable()
                message = (
                    "El servidor responde. Falta vincular la PC con el código del panel."
                )
        except Exception as exc:  # noqa: BLE001
            message = f"No se pudo conectar: {str(exc)[:180]}"
        self.app.root.after(0, lambda m=message: self._test_done(m))

    def _test_done(self, message):
        self.test_btn.config(state="normal", text="Probar conexión")
        ok = "correcta" in message or "responde" in message
        self.status.config(text=message, fg="#1e6f5c" if ok else "#a33b3b")
        self.info.config(text=self.status_text())
        if self.banner_detail is not None:
            self.banner_detail.config(text=self.paired_text())

    def protection_text(self):
        if not self.store.get("paired"):
            return "Protección: se activa al vincular el equipo."
        run_ok, task_ok = protection_status()
        text = (
            "Protección: arranque automático "
            + ("sí" if run_ok else "NO")
            + " · tarea de vigilancia "
            + ("sí" if task_ok else "NO")
            + "."
        )
        if not (run_ok and task_ok):
            text += "\nPulsa Reparar protección."
        return text

    def repair(self):
        install_autostart()
        self.protect.config(text=self.protection_text())
        self.status.config(text="Protección revisada.", fg="#1e6f5c")

    def submit(self):
        if self.busy:
            return
        name = self.name.get().strip()
        code = self.code.get().strip().upper()
        pin = self.pin.get().strip()
        pin2 = self.pin2.get().strip()

        if not name:
            return self.fail("Escribe un nombre para el equipo.")
        if pin or pin2:
            if not valid_pin(pin):
                return self.fail("El PIN debe tener de 4 a 8 numeros.")
            if pin != pin2:
                return self.fail("Los dos PIN no coinciden.")

        paired = self.store.get("paired")
        if paired and (code or pin or pin2):
            current = self.current_pin.get().strip() if self.current_pin else ""
            if not check_pin(self.store, current):
                return self.fail("Escribe el PIN actual para cambiar el PIN o volver a vincular.")
        if not paired and not code:
            return self.fail("Escribe el código que generó el panel.")
        if not pin and not paired:
            return self.fail("Elige un PIN para el padre.")

        self.busy = True
        self.button.config(text="Vinculando…")
        self.status.config(text="Conectando con el servidor…", fg="#4b635b")

        if pin:
            salt_hex, hash_hex = make_pin(pin)
            self.store.update(pin_salt=salt_hex, pin_hash=hash_hex)

        if code:
            threading.Thread(
                target=self.do_pair, args=(code, name), daemon=True
            ).start()
        else:
            self.store.update(name=name)
            self.store.save()
            self.done("Cambios guardados.")

    def do_pair(self, code, name):
        try:
            token, device_id, device_name = pair_device(code, name)
        except Exception as exc:  # noqa: BLE001
            message = str(exc)
            self.app.root.after(0, lambda m=message: self.pair_failed(m))
            return
        self.store.update(
            paired=True,
            token=token,
            device_id=device_id,
            name=device_name,
            last_error="",
        )
        self.store.save()
        install_autostart()
        self.app.root.after(0, lambda: self.done("Equipo vinculado. El control ya está activo."))

    def pair_failed(self, message):
        self.busy = False
        self.button.config(text="Guardar cambios" if self.store.get("paired") else "Vincular equipo")
        low = message.lower()
        if "could not find the function" in low or "pgrst202" in low:
            message = "Falta actualizar Supabase: ejecuta supabase/pc.sql en el SQL Editor."
        elif "invalid_code" in low:
            message = "El código no existe o ya venció. Genera uno nuevo en el panel."
        elif "sin conexion" in low or "timed out" in low or "getaddrinfo" in low:
            message = "No se pudo conectar. Revisa el internet de esta PC."
        self.fail(message)

    def done(self, message):
        self.busy = False
        self.button.config(text="Guardar cambios")
        self.status.config(text=message, fg="#1e6f5c")
        self.info.config(text=self.status_text())
        self.protect.config(text=self.protection_text())
        self.repair_btn.config(state="normal")
        self.code.delete(0, "end")
        self.pin.delete(0, "end")
        self.pin2.delete(0, "end")
        if self.current_pin:
            self.current_pin.delete(0, "end")
        try:
            sync_once(self.store)
        except Exception as exc:  # noqa: BLE001
            log(f"primer sync: {exc}")
        if self.store.get("paired") and self.banner is None:
            # Acaba de vincular: redibujar la ventana en modo "ya vinculado".
            self.app.root.after(600, self.reopen_paired)

    def reopen_paired(self):
        self.app.setup_win = None
        try:
            self.win.destroy()
        except tk.TclError:
            pass
        self.app.open_setup()

    def fail(self, message):
        self.status.config(text=message, fg="#a33b3b")

    def close(self):
        self.app.setup_win = None
        try:
            self.win.destroy()
        except tk.TclError:
            pass


class CounterWindow:
    """Contador flotante con el tiempo que le queda hoy a la PC."""

    def __init__(self, app):
        self.app = app
        self.store = app.store

        win = tk.Toplevel(app.root)
        self.win = win
        win.overrideredirect(True)
        win.attributes("-topmost", True)
        win.configure(bg="#0f2320")
        win.protocol("WM_DELETE_WINDOW", lambda: None)
        win.bind("<Alt-F4>", lambda event: "break")

        self.big = tk.Label(
            win, text="", bg="#0f2320", fg="#7dd3b0",
            font=("Segoe UI", 13, "bold"), padx=16,
        )
        self.big.pack(pady=(7, 0))
        self.small = tk.Label(
            win, text="", bg="#0f2320", fg="#8fa8a0",
            font=("Segoe UI", 8), padx=16,
        )
        self.small.pack(pady=(0, 7))

        self.refresh()
        self.win.after(120, self.place)

    def place(self):
        try:
            self.win.update_idletasks()
            width = self.win.winfo_reqwidth()
            height = self.win.winfo_reqheight()
            x = self.win.winfo_screenwidth() - width - 18
            y = self.win.winfo_screenheight() - height - 64
            self.win.geometry(f"{width}x{height}+{x}+{y}")
        except tk.TclError:
            pass

    def show(self):
        try:
            self.win.deiconify()
            self.win.attributes("-topmost", True)
        except tk.TclError:
            pass

    def hide(self):
        try:
            self.win.withdraw()
        except tk.TclError:
            pass

    def refresh(self):
        data = dict(self.store.data)
        limit = int(data.get("phone_limit_minutes") or 0)

        if data.get("paused"):
            self.big.config(text="Control en pausa", fg="#c9d8d2")
            self.small.config(text="sin límite activo")
            return

        if data.get("grace_until", 0) > time.time():
            self.big.config(text="Tiempo extra", fg="#7dd3b0")
            self.small.config(text="desbloqueado con tu PIN")
            return

        used = int(data.get("seconds") or 0)
        remaining = max(0, limit * 60 - used)
        if remaining >= 3600:
            text = f"Quedan {remaining // 3600} h {(remaining % 3600) // 60} min"
        elif remaining >= 60:
            text = f"Quedan {remaining // 60} min"
        elif remaining > 0:
            text = "Queda menos de 1 min"
        else:
            text = "Tiempo agotado"

        color = "#7dd3b0"
        if remaining <= 600:
            color = "#ffcf7a"
        if remaining <= 180:
            color = "#ff9a8a"

        self.big.config(text=text, fg=color)
        self.small.config(text=f"{used // 60} de {limit} min hoy")


# ---------------------------------------------------------------------------
# Aplicacion
# ---------------------------------------------------------------------------

class AgentApp:
    def __init__(self, store, show_setup=False):
        self.store = store
        self.root = tk.Tk()
        self.root.withdraw()
        self.root.title(APP_TITLE)
        self.block = None
        self.setup_win = None
        self.counter = None
        if show_setup:
            self.root.after(200, self.open_setup)
        self.root.after(1000, self.tick)

    def tick(self):
        try:
            if os.path.exists(SETUP_FLAG):
                try:
                    os.remove(SETUP_FLAG)
                except OSError:
                    pass
                self.open_setup()

            reason = block_reason(self.store)
            if reason and self.block is None:
                self.block = BlockWindow(self, reason)
                STATE["blocked"] = True
            elif not reason and self.block is not None:
                self.clear_block()
            elif self.block is not None:
                try:
                    self.block.win.lift()
                except tk.TclError:
                    pass

            self.update_counter(reason)
        except Exception as exc:  # noqa: BLE001
            log(f"tick: {exc}")
        finally:
            self.root.after(1000, self.tick)

    def update_counter(self, reason):
        """Muestra el contador solo si la PC esta vinculada, con limite y libre."""
        data = self.store.data
        limit = int(data.get("phone_limit_minutes") or 0)
        visible = bool(data.get("paired")) and limit > 0 and not reason

        if not visible:
            if self.counter is not None:
                self.counter.hide()
            return

        try:
            if self.counter is None:
                self.counter = CounterWindow(self)
            else:
                self.counter.show()
                self.counter.refresh()
        except tk.TclError as exc:
            log(f"contador: {exc}")
            self.counter = None

    def clear_block(self):
        STATE["blocked"] = False
        if self.block is not None:
            self.block.close()
            self.block = None

    def open_setup(self):
        threading.Thread(target=self._quiet_sync, daemon=True).start()
        if self.setup_win is not None:
            try:
                self.setup_win.win.lift()
                self.setup_win.win.focus_force()
                return
            except tk.TclError:
                self.setup_win = None
        self.setup_win = SetupWindow(self)

    def _quiet_sync(self):
        try:
            if self.store.get("paired"):
                sync_once(self.store)
        except Exception:  # noqa: BLE001
            return
        self.root.after(0, self._refresh_setup)

    def _refresh_setup(self):
        win = self.setup_win
        if win is None or getattr(win, "banner_detail", None) is None:
            return
        try:
            win.banner_detail.config(text=win.paired_text())
            win.info.config(text=win.status_text())
        except tk.TclError:
            pass


# ---------------------------------------------------------------------------
# Arranque
# ---------------------------------------------------------------------------

_mutex_handle = None


def already_running():
    global _mutex_handle
    kernel32.CreateMutexW.argtypes = [ctypes.c_void_p, ctypes.c_bool, ctypes.c_wchar_p]
    kernel32.CreateMutexW.restype = ctypes.c_void_p
    _mutex_handle = kernel32.CreateMutexW(None, False, "Local\\ControlParentalPC")
    return ctypes.get_last_error() == 183  # ERROR_ALREADY_EXISTS


def release_mutex():
    global _mutex_handle
    if _mutex_handle:
        try:
            kernel32.CloseHandle(_mutex_handle)
        except Exception:  # noqa: BLE001
            pass
        _mutex_handle = None


def request_setup():
    """Pide a la instancia que ya esta abierta que muestre la configuracion."""
    try:
        os.makedirs(BASE_DIR, exist_ok=True)
        with open(SETUP_FLAG, "w", encoding="utf-8") as fh:
            fh.write("1")
    except OSError:
        pass


def is_agent_image(name):
    """ControlParentalPC.exe o una copia descargada como ControlParentalPC (1).exe."""
    lower = (name or "").lower()
    if not lower.endswith(".exe"):
        return False
    stem = lower[:-4]
    return stem == "controlparentalpc" or (
        stem.startswith("controlparentalpc (") and stem.endswith(")")
    )


def other_instance_pids():
    """PIDs de otras copias del agente en esta sesion de Windows."""
    try:
        result = subprocess.run(
            ["tasklist", "/FO", "CSV", "/NH"],
            capture_output=True,
            text=True,
            errors="replace",
            timeout=20,
            creationflags=0x08000000,
        )
        pids = []
        for line in result.stdout.splitlines():
            line = line.strip()
            if not line or line.upper().startswith("INFO:"):
                continue
            parts = [part.strip().strip('"') for part in line.split('","')]
            if len(parts) >= 2 and is_agent_image(parts[0]) and parts[1].isdigit():
                pid = int(parts[1])
                if pid != os.getpid():
                    pids.append(pid)
        return pids
    except Exception:  # noqa: BLE001
        return []


def stop_other_instances():
    """Cierra la version anterior para poder reemplazar el ejecutable."""
    pids = other_instance_pids()
    for pid in pids:
        try:
            subprocess.run(
                ["taskkill", "/PID", str(pid), "/F"],
                capture_output=True,
                timeout=15,
                creationflags=0x08000000,
            )
            log(f"instancia anterior cerrada (PID {pid})")
        except Exception as exc:  # noqa: BLE001
            log(f"no se pudo cerrar la instancia {pid}: {exc}")

    for _ in range(50):
        if not other_instance_pids():
            return True
        time.sleep(0.1)
    return not other_instance_pids()


def install_update(open_setup=False):
    """
    Reemplaza la copia estable por este ejecutable (por ejemplo, al abrir una
    version nueva desde Descargas) y arranca la copia nueva.
    """
    log(f"actualizando el agente a v{VERSION} desde {sys.executable}")

    # No permitir que una copia vieja de Descargas baje la version instalada.
    try:
        stored_version = Store().get("agent_version") or ""
    except Exception:  # noqa: BLE001
        stored_version = ""
    if stored_version and version_tuple(VERSION) < version_tuple(stored_version):
        log(
            f"no se actualiza: la version instalada ({stored_version}) "
            f"es mas nueva que {VERSION}"
        )
        return False

    if not stop_other_instances():
        log("no se pudieron cerrar todas las instancias anteriores")
        return False

    try:
        os.makedirs(BASE_DIR, exist_ok=True)
        temporary = INSTALL_EXE + ".new"
        shutil.copy2(sys.executable, temporary)
        os.replace(temporary, INSTALL_EXE)
        log(f"copia estable actualizada en {INSTALL_EXE}")
    except OSError as exc:
        log(f"no se pudo actualizar la copia estable: {exc}")
        return False

    # Nuestro propio mutex impediria que arranque la copia nueva.
    release_mutex()
    install_autostart()

    try:
        paired = bool(Store().get("paired"))
    except Exception:  # noqa: BLE001
        paired = False

    arguments = ["--setup"] if (open_setup or not paired) else ["--run"]
    try:
        subprocess.Popen(
            [INSTALL_EXE] + arguments,
            close_fds=True,
            creationflags=0x08000000,
        )
        log("nueva version iniciada")
        return True
    except OSError as exc:
        log(f"no se pudo iniciar la nueva version: {exc}")
        return False


def main():
    os.makedirs(BASE_DIR, exist_ok=True)
    args = [arg.lower() for arg in sys.argv[1:]]

    if "--uninstall" in args:
        stop_other_instances()
        remove_autostart()
        log("desinstalado el arranque automatico")
        return

    if "--selftest" in args:
        root = tk.Tk()
        root.withdraw()
        root.update()
        root.destroy()

        # Bloqueo nuevo desde el panel: debe anular el tiempo extra del PIN.
        base = {"locked": True, "lock_at": 100, "grace_until": 0}
        extra = {"locked": True, "lock_at": 100, "grace_until": time.time() + 3600}
        assert merge_config(dict(extra), dict(base)) is False
        assert merge_config(dict(extra), dict(base, lock_at=200)) is True
        assert extra.get("grace_until", 0) > 0  # no se toca el original
        data = dict(extra, locked=False, lock_at=0, grace_until=0)
        merge_config(data, {"locked": True, "lock_at": 0})
        assert data["locked"] is True and data["lock_at"] == 0

        log(f"selftest ok v{VERSION}")
        return

    frozen = bool(getattr(sys, "frozen", False))
    running = already_running()

    if running:
        same_install = frozen and os.path.normcase(
            os.path.abspath(sys.executable)
        ) == os.path.normcase(INSTALL_EXE)

        # Si abrieron una copia nueva desde Descargas, actualizarla y arrancar.
        if frozen and not same_install and ("--setup" in args or not args):
            install_update(open_setup=True)
            return

        # La tarea programada arranca con --run cada minuto: si ya estamos
        # abiertos, salir en silencio (no abrir la ventana cada minuto).
        if "--run" in args and "--setup" not in args:
            return

        # Doble clic o --setup: pedir a la instancia abierta que muestre la
        # ventana de configuracion.
        request_setup()
        log("ya habia una instancia abierta; se pidio abrir la configuracion")
        return

    ensure_installed()
    if frozen:
        # Dejar el arranque automatico listo desde el primer momento, incluso
        # antes de vincular. Asi la ventana de configuracion vuelve a salir.
        # Solo se repara si falta o si apunta a otra copia del programa.
        run_ok, task_ok = protection_status()
        if not (run_ok and task_ok):
            install_autostart()

    store = Store()
    if store.get("agent_version") != VERSION:
        store.update(agent_version=VERSION)
        store.save()
    log(
        f"agente v{VERSION} iniciado usuario={os.environ.get('USERNAME', '')} "
        f"admin={is_admin()}"
    )
    if "--run" in args and not store.get("paired"):
        log("iniciado sin vincular; se abrira la configuracion")

    # Sin argumentos = el usuario hizo doble clic: mostrar siempre la ventana.
    # Con --run (arranque automatico) tambien se muestra mientras no este vinculado.
    show_setup = "--setup" in args or not args or not store.get("paired")
    app = AgentApp(store, show_setup=show_setup)

    threading.Thread(target=clock_loop, args=(store,), daemon=True).start()
    threading.Thread(target=sync_loop, args=(store,), daemon=True).start()

    app.root.mainloop()


if __name__ == "__main__":
    main()
