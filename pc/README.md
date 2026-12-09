# Control Parental para Windows

Agente que cuenta el tiempo de uso de la PC, lo sincroniza con el panel del
padre (Supabase) y bloquea la pantalla cuando se acaba el tiempo, llega el
horario de descanso o el padre bloquea el equipo desde el panel.

## Compilar

Requiere Python 3.11+ y PyInstaller.

```powershell
python -m pip install --upgrade pyinstaller
.\build.ps1
```

El ejecutable queda en `dist\ControlParentalPC.exe` (un solo archivo, no hace
falta instalar Python en la PC del niño).

## Uso

```text
ControlParentalPC.exe              abre la ventana de configuración
ControlParentalPC.exe --run        arranca el control en segundo plano
ControlParentalPC.exe --setup      abre la ventana de configuración
ControlParentalPC.exe --uninstall  quita el arranque automático
ControlParentalPC.exe --selftest   comprueba que el ejecutable arranca
```

Si ya hay una copia abierta, el doble clic (sin argumentos) le pide que muestre
la ventana. Si el equipo ya está vinculado, esa ventana muestra
**Equipo vinculado** con la cuenta de Windows y el tiempo restante; el formulario
de código queda oculto tras **Cambiar PIN o vincular otro equipo**. Si se abre
una copia nueva desde Descargas, el programa cierra la versión anterior, se copia
a `%LOCALAPPDATA%\ControlParentalPC` y arranca la nueva.

## Cómo funciona

- Cuenta 5 segundos cada 5 segundos, solo con la sesión de Windows abierta.
- Deja de contar tras 15 minutos sin actividad, salvo que haya una ventana a
  pantalla completa (video o juego).
- Sincroniza con el panel cada 15 segundos.
- Al bloquear (tiempo agotado, horario de descanso o bloqueo del panel) pide el
  PIN del padre; al escribirlo deja usar la PC **1 hora**. Al terminar esa hora
  vuelve a bloquear si la causa sigue activa. Con **Bloquear ahora** del panel
  se anula ese tiempo extra y la PC vuelve a bloquearse en menos de 15 segundos.
- Si hay límite diario, muestra un contador flotante en la esquina inferior
  derecha con los minutos que quedan. Al agotarse el tiempo o bloquearse la PC,
  el contador se oculta (lo cubre la pantalla de bloqueo).
- Se registra en `HKCU\...\Run` y crea la tarea programada `ControlParentalPC`
  (cada minuto) para volver a abrirse si alguien lo cierra.
- La configuración y el contador están en
  `%LOCALAPPDATA%\ControlParentalPC\config.json`; el registro en `agent.log`.

## Límites

- Sin permisos de administrador no se puede impedir que alguien con la cuenta
  del niño lo cierre desde el Administrador de tareas; la tarea programada lo
  vuelve a abrir en menos de un minuto.
- El niño debe usar una cuenta de Windows **que no sea administrador**.
- No guarda teclas, capturas, mensajes ni contenido de la pantalla.
