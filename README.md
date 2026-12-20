# Control Parental

App de control de uso de apps para el teléfono de un hijo, con panel web para el padre
y base de datos gratis en **Supabase**.

Esta versión es una app **nueva y separada**. No toca ni reutiliza el código de
`android/`, `server/` ni `dashboard/` del proyecto anterior.

---

## Qué hace

- Mide el tiempo de **juegos y apps de internet** (`UsageStatsManager`). No cuenta
  Google Play, los servicios de Google ni los componentes del sistema.
- El teléfono reporta las apps que cuentan; el panel las lista con su uso de hoy
  y un campo de minutos por app.
- Bloquea una app cuando se agota su límite diario o durante el horario de descanso
  (servicio de accesibilidad que solo lee el **paquete** de la app en primer plano).
- **Cuenta el uso con la pantalla apagada**: si el niño deja sonando YouTube, Spotify,
  TikTok u otra app en segundo plano, esos minutos gastan su tiempo. Al agotarse, la
  reproducción se pausa, aunque el teléfono esté bloqueado.
- **Bloqueo de ventanas flotantes**: además de la app principal, revisa pantalla
  dividida, ventanas flotantes y el modo imagen en imagen (PiP). Pulsar **Inicio** no
  quita la pantalla de *teléfono bloqueado*.
- El padre entra al panel web, ve el uso del día y configura límites y horarios.
- El teléfono muestra una **notificación permanente** de que el control está activo.
- **Protección con PIN + administrador del dispositivo**: sin el PIN del padre no se
  puede desvincular, desinstalar ni llegar a las pantallas de Accesibilidad.

## Qué NO hace (a propósito)

- No registra teclas ni texto escrito.
- No lee mensajes, notificaciones, contactos ni SMS.
- No captura pantalla, cámara, micrófono ni ubicación.
- No se oculta: aparece en Ajustes > Accesibilidad y con notificación visible.
- No recibe comandos remotos arbitrarios: solo sube uso y baja límites/horarios.

---

## Arquitectura

```
Telefono del hijo (Android)              Supabase (gratis)            Panel del padre (web)
┌──────────────────────────┐            ┌──────────────────┐        ┌────────────────────┐
│ UsageStatsManager        │  sync      │ devices          │  RLS   │ login (email)      │
│ AccessibilityService     │ ─────────► │ app_limits       │ ◄───── │ uso de hoy         │
│ WorkManager (15 min)     │ ◄───────── │ usage_daily      │        │ límites / horarios │
│ Notificacion visible     │  config    │ bedtimes         │        │ pausar / eliminar  │
└──────────────────────────┘            └──────────────────┘        └────────────────────┘
```

- El teléfono se autentica con un **token propio** (se guarda hasheado en la BD).
- El padre se autentica con email/contraseña de Supabase Auth.
- **RLS**: cada padre solo ve sus propios teléfonos.
- La `anon key` es pública por diseño; nunca pongas la `service_role` key en el panel.

---

## Paso 1 — Crear Supabase (gratis)

1. Entra a <https://supabase.com> y crea una cuenta.
2. **New project**. Elige nombre, contraseña de base de datos y región (la más cercana).
3. Espera a que termine de aprovisionar.
4. Abre **SQL Editor > New query**, pega todo el contenido de
   [`supabase/schema.sql`](supabase/schema.sql) y pulsa **Run**.
5. Ve a **Project Settings > API** y copia:
   - **Project URL** (ej. `https://abcd1234.supabase.co`)
   - **anon public key**

> Si el proyecto ya existía antes de la v1.2, ejecuta **una vez**
> [`supabase/updates.sql`](supabase/updates.sql). Guarda la versión instalada de
> cada app. Para el botón **Bloquear teléfono** ejecuta **una vez**
> [`supabase/lock.sql`](supabase/lock.sql). Ese script ya incluye lo de
> `updates.sql`, así que también sirve si no lo habías ejecutado.
>
> Para el **límite total del teléfono** ejecuta **una vez**
> [`supabase/phone-limit.sql`](supabase/phone-limit.sql), y para los **logos de
> las apps** en el panel ejecuta **una vez**
> [`supabase/app-icons.sql`](supabase/app-icons.sql).

> El plan gratis de Supabase pausa proyectos inactivos tras ~7 días sin uso.
> Con la app sincronizando cada 15 minutos no debería pasar.

### Opcional: confirmación de correo

En **Authentication > Providers > Email** puedes desactivar *Confirm email* mientras
pruebas. Si lo dejas activo, el padre tendrá que confirmar el correo antes de entrar.

> **Importante:** cuando ya tengas tu cuenta de padre, desactiva
> **Authentication > Providers > Email > Allow new users to sign up**.
> Así nadie más puede registrarse desde el panel. Para crear otros administradores,
> usa **Authentication > Users > Add user** (solo tú, desde tu cuenta de Supabase).
> Ojo: desactivar el registro **no** borra las cuentas que ya existan; si ves una
> que no es tuya, bórrala en **Authentication > Users**.

### Si olvidaste el correo o la contraseña

**El correo:** en Supabase, **Authentication > Users** muestra la lista completa.
El tuyo es el que tiene fecha en *Last sign in*.

**La contraseña**, dos caminos:

1. **Desde el panel** (si el correo funciona): abre
   <https://davisday13.github.io/parental-control/>, escribe tu correo y pulsa
   **¿Olvidaste tu contraseña?**. Llega un correo con un enlace para poner una nueva.
   Para que ese enlace vuelva al panel, en Supabase pon
   **Authentication > URL Configuration > Site URL** =
   `https://davisday13.github.io/parental-control/`
   y añade la misma dirección en **Redirect URLs**.
   El correo gratuito de Supabase tiene límite de 2 envíos por hora y a veces cae en spam.

2. **Desde SQL** (no depende del correo, siempre funciona): abre
   **SQL Editor > New query**, pega [`supabase/reset-password.sql`](supabase/reset-password.sql),
   cambia el correo y la clave nueva, y pulsa **Run**.

---

## Paso 2 — Rellenar la configuración

En **dos** archivos, con la misma URL y anon key:

1. `docs/config.js`
   ```js
   window.PARENTAL_CONFIG = {
     SUPABASE_URL: "https://abcd1234.supabase.co",
     SUPABASE_ANON_KEY: "eyJhbGciOi..."
   };
   ```

2. `android/app/src/main/res/values/config.xml`
   ```xml
   <string name="supabase_url" translatable="false">https://abcd1234.supabase.co</string>
   <string name="supabase_anon_key" translatable="false">eyJhbGciOi...</string>
   ```

---

## Paso 3 — Publicar el panel (gratis)

El panel son 4 archivos estáticos (`index.html`, `app.js`, `style.css`, `config.js`),
en la carpeta `docs/`.

**GitHub Pages (ya configurado):**

```
https://davisday13.github.io/parental-control/
```

Pages sirve la carpeta `docs/` de la rama `main`. Cada `git push` que cambie `docs/`
la republica automáticamente.

> Si GitHub muestra un error de facturación en tu cuenta, el panel puede seguir
> publicándose igual desde `docs/` (Pages clásico no usa Actions), pero conviene
> revisar **GitHub > Settings > Billing**.

Otras opciones gratis, si prefieres:

| Opción | Cómo |
|--------|------|
| **Netlify Drop** | <https://app.netlify.com/drop> y arrastra la carpeta `docs/` |
| **Vercel** | `npx vercel` dentro de `docs/` |
| **Cloudflare Pages** | Conecta el repo o sube la carpeta |

No hace falta configurar CORS: Supabase acepta peticiones desde cualquier origen
usando la anon key (los permisos reales los pone RLS).

---

## Paso 4 — Compilar el APK

**Opción A — Android Studio**

1. Abre la carpeta `parental/android` como proyecto.
2. Espera la sincronización de Gradle.
3. **Build > Build Bundle(s)/APK(s) > Build APK(s)**.

**Opción B — consola** (necesita JDK 17)

```powershell
cd parental\android
$env:JAVA_HOME="C:\Program Files\Microsoft\jdk-17.0.19.10-hotspot"
.\gradlew.bat :app:assembleDebug
```

APK resultante:

```
parental\android\app\build\outputs\apk\debug\app-debug.apk
```

> El `gradlew.bat` de esta carpeta ya respeta `JAVA_HOME`. Gradle 8.2 no funciona
> con Java 25; usa JDK 17.

---

## Paso 5 — Instalar y dar permisos en el teléfono

1. Instala el APK (activa "instalar apps desconocidas" para el instalador).
2. Abre **Control Parental**.
3. **Permitir acceso al uso de apps**: Ajustes > Acceso a datos de uso > Control Parental.
4. **Activar bloqueo (accesibilidad)**: Ajustes > Accesibilidad > Control Parental > Activar.
5. **Quitar optimización de batería** (para que no lo mate en segundo plano).
6. Acepta las notificaciones.
7. **Crea el PIN de padre** cuando la app lo pida (4–6 dígitos). Sin él, cualquiera
   puede desvincular el teléfono.
8. **Activar protección (anti-desinstalación)**: acepta el aviso de Android.
   Con esto la app aparece en *Ajustes > Seguridad > Administradores del dispositivo*
   y Android bloquea **Desinstalar** y **Forzar detención** hasta que se desactive ese
   administrador (para lo cual hace falta el PIN).

> **Todos los permisos se abren desde la app** con sus botones (*Acceso al uso de apps*,
> *Accesibilidad*, *Batería*, *Activar protección*). Al escribir el PIN de padre, la app
> deja **5 minutos** para moverte por Ajustes sin que el guardián te expulse. La pantalla
> de información de Control Parental y el botón *Desinstalar* siguen cerrados siempre.

> **Android 13 o superior:** si al activar la accesibilidad sale *"Ajustes restringidos"*,
> ve a **Ajustes > Apps > Control Parental > menú ⋮ > Permitir ajustes restringidos**
> y vuelve a intentarlo. Es una protección de Android para APKs instalados a mano.

> En Xiaomi/Huawei/Samsung conviene además permitir "inicio automático" y
> bloquear la app en la lista de ahorro de energía.

---

## Paso 6 — Emparejar

1. En el panel web, crea una cuenta e inicia sesión.
2. Escribe el nombre del teléfono y pulsa **Generar código**.
3. En la app del teléfono, escribe ese código y pulsa **Emparejar**.
4. A los pocos segundos el panel mostrará el uso de hoy.

---

## Control de una PC (Windows)

El panel también puede controlar el tiempo de una PC con Windows 10 u 11:

1. En el panel, escribe el nombre de la PC y pulsa **Generar código** (vence en 1 hora).
2. Inicia sesión en la PC con la **cuenta del niño** (no con tu cuenta de
   administrador). Descarga `ControlParentalPC.exe` desde
   <https://github.com/Davisday13/parental-control/releases> y haz **doble clic**.
   Se abre la ventana de configuración. Si ya había una copia abierta, también se abre.
3. Escribe el nombre, el código y un PIN de 4 a 8 números. Pulsa **Vincular equipo**.
4. Pulsa **Probar conexión**: debe decir que la PC quedó en línea en el panel.
5. El programa arranca solo con Windows, se sincroniza cada 15 segundos y vuelve a
   abrirse si alguien lo cierra (tarea programada `ControlParentalPC`).

Al abrirlo de nuevo con doble clic, si ya está vinculado muestra **Equipo
vinculado** con la cuenta de Windows y el tiempo restante; el formulario del
código queda oculto en **Cambiar PIN o vincular otro equipo**.

Qué aplica: el límite diario de la PC, el horario de descanso, **Pausar** y
**Bloquear equipo**. Al llegar al límite (o al horario de descanso) muestra una
pantalla completa que solo se quita con el PIN del padre, que da **1 hora** de
uso en la PC (en el teléfono son 15 minutos). Si después quieres bloquearla
antes de que termine esa hora, pulsa **Bloquear ahora** en el panel: la orden
anula el tiempo extra y se aplica en menos de 15 segundos.

> La vinculación se guarda por cuenta de Windows, no por PC: si al abrir el
> programa pide vincular otra vez, estás en otra cuenta (o lo abriste con
> «Ejecutar como administrador», que entra en tu cuenta). Cierra la ventana si
> el panel ya muestra la PC **En línea**; si no, abre el programa en la cuenta
> del niño.

Mientras haya un límite diario, la PC muestra un **contador flotante** en la
esquina inferior derecha: *“Quedan 52 min”* y *“7 de 60 min hoy”*. Se pone
naranja a los 10 minutos y rojo a los 3. Desaparece solo si no hay límite, si
el control está en pausa o si la PC está bloqueada.

> El niño debe usar una **cuenta de Windows que no sea administrador**. Con una
> cuenta normal no puede desinstalarlo; con una de administrador sí podría
> cerrarlo desde el Administrador de tareas. El programa se instala **por cuenta
> de Windows**: si lo instalas en tu cuenta, no controla la cuenta del niño.

> **Falso positivo de Windows Defender.** Defender puede detectar el programa
> como `Trojan:Win32/Commando` porque crea una tarea de inicio automático. No es
> un virus. Hay que restaurarlo, permitirlo y agregar una exclusión de carpeta
> para `%LOCALAPPDATA%\ControlParentalPC` (ver la guía de `docs/pc.html`). Si
> Defender lo borra, el control deja de funcionar.

La pantalla de bloqueo aparece **al entrar a la cuenta del niño**. Windows no
permite que un programa normal dibuje sobre la pantalla de inicio de sesión
(la de **Usuarios**); desde ahí no se puede usar la PC y, al volver a entrar,
el bloqueo sigue.

Para abrir la configuración: haz **doble clic en `ControlParentalPC.exe`** (o usa
`ControlParentalPC.exe --setup`). Incluye **Probar conexión** y **Reparar
protección** para volver a crear el arranque automático y la tarea.
Para quitarlo: `ControlParentalPC.exe --uninstall` y borra la carpeta
`%LOCALAPPDATA%\ControlParentalPC`.

Código fuente en [`pc/`](pc/) y guía en [`docs/pc.html`](docs/pc.html).

---

## Actualizar la app

La app comprueba `docs/version.json` al abrirse (como máximo una vez cada 12 horas)
y con el botón **Buscar actualización**. Si hay versión nueva, muestra el aviso,
descarga el APK y abre el instalador de Android. La firma es la misma, así que
**conserva el emparejamiento y el PIN**.

Para publicar una versión nueva:

1. Sube `versionCode` y `versionName` en `android/app/build.gradle.kts`.
2. Compila el APK.
3. Crea el release y sube el APK:
   ```powershell
   gh release create v1.3 .\app-debug.apk --title "Control Parental v1.3"
   ```
4. Calcula el hash:
   ```powershell
   (Get-FileHash .\app-debug.apk -Algorithm SHA256).Hash.ToLower()
   ```
5. Edita `docs/version.json` con el `versionCode`, la URL del asset y el `sha256`.
6. `git push`: Pages republica `version.json` y los teléfonos lo ven en la
   siguiente comprobación.

> El APK debe estar firmado con la **misma clave** que el que está instalado; si no,
> Android rechaza la actualización. Aquí se usa la firma debug de este PC.

---

## App del padre en el teléfono

El panel ya funciona **desde cualquier lugar** con internet. Puedes instalarlo como
app para tenerlo con icono y a pantalla completa, sin pasar por una tienda:

1. Abre <https://davisday13.github.io/parental-control/> en el teléfono.
2. **Android/Chrome**: menú ⋮ → **Instalar app** (o *Añadir a pantalla de inicio*).
   **iPhone/Safari**: botón **Compartir** → **Añadir a pantalla de inicio**.
3. Entra con tu correo y contraseña.

Queda un icono **Control Parental** y se abre como una app normal. Sirve igual en
el PC y en cualquier teléfono.

---

## Uso diario

- **Uso de hoy**: tiempo por app, contando solo **juegos y apps de internet**.
  Google Play, los servicios de Google y las apps del sistema no suman ni gastan
  el tiempo del niño. Se consideran de internet los navegadores (Chrome, Edge,
  Firefox, etc.), las apps de redes sociales, video, noticias y mapas, y las apps
  que el niño instala en el teléfono.
- **Apps y límites de tiempo**: lista de las apps que cuentan (juegos e internet).
  Escribe los minutos diarios y pulsa **Guardar**; deja el campo vacío para quitar el
  límite. Las apps bloqueadas hoy se marcan en rojo.
  En cuanto se agota el límite, la app se cierra y sale una pantalla que lo explica:
  *“Se acabó el tiempo de X”*. El teléfono comprueba cada 5 segundos mientras la app
  abierta tiene límite, así que no hace falta esperar a que se cierre.
  Si la app estaba en una ventanita (PiP) o en pantalla dividida, también se cierra
  la ventanita para que no quede flotando sobre el bloqueo.
  El tiempo lo cuenta la propia app, no las estadísticas de Android (que se actualizan
  con retraso y podían dejar el límite sin efecto).
- **Horario de descanso**: por ejemplo 21:00–07:00 de lunes a viernes.
- **Bloquear teléfono**: muestra una pantalla de advertencia a pantalla completa y
  no deja abrir ninguna app. Solo quedan disponibles las llamadas, las emergencias,
  el reloj/alarma y la pantalla de inicio. Se desbloquea desde el mismo botón del
  panel; en el teléfono, el padre puede desbloquear **15 minutos** con su PIN.
  Si después quieres volver a bloquearlo antes de que terminen esos 15 minutos,
  pulsa **Bloquear ahora** en el panel: se anula el tiempo extra en menos de
  15 segundos.
  La pantalla ocupa todo (sin barras), no se puede poner en pantalla dividida y
  **cierra las ventanitas en miniatura (PiP)**, que antes quedaban flotando encima
  del bloqueo.
- **Pausar**: suspende todo el control temporalmente.
- **Eliminar**: borra el teléfono y sus datos.

Los cambios llegan al teléfono en la siguiente sincronización (máximo ~15 minutos;
el servicio en primer plano adelanta una cada ~6 minutos). Para aplicarlo al instante,
pulsa **Sincronizar ahora** en la app del teléfono.

### Si un límite no se cumple

1. Abre la app en el teléfono y mira el estado: debe decir **Límites activos: N app(s)**
   y, debajo, *“app — X de Y min · faltan Z min”*.
2. Si dice **⚠ Falta activar el bloqueo por accesibilidad**, ese es el problema: sin
   accesibilidad no se puede cerrar ninguna app. Vuelve a activarla.
3. Si no aparece el límite, pulsa **Sincronizar ahora** en la app o revisa que el panel
   lo guardó (el aviso *“Límite guardado”*).
4. Si pone **El padre puso el teléfono en pausa**, quita la pausa en el panel.
5. Después de cada actualización hay que volver a activar la accesibilidad (Android la
   apaga sola), porque si no los límites dejan de aplicarse.
6. **Con la pantalla apagada** el tiempo avanza si queda audio sonando (YouTube,
   Spotify, TikTok…). Si el niño vuelve a darle reproducir después de agotarse,
   la app lo vuelve a pausar en pocos segundos. Para que esto funcione, la
   accesibilidad y el servicio en primer plano deben seguir activos.
7. Si el niño intenta seguir con una **ventanita flotante, pantalla dividida o
   imagen en imagen**, la app también la detecta y la corta. En Honor/Huawei,
   desactiva además **Multiventana** (ver abajo). Si aun así ves una app abierta,
   revisa que la accesibilidad siga activa y que el teléfono no esté en **modo
   seguro**.

### Honor y Huawei (MagicOS / EMUI)

Estos teléfonos cierran las apps en segundo plano con mucha agresividad y a
veces apagan la accesibilidad por su cuenta. Para que el control no se detenga:

1. **Inicio de apps**: Ajustes → Batería → Inicio de apps → Control Parental →
   desactiva **Administrar automáticamente** y activa **Inicio automático**,
   **Inicio secundario** y **Ejecutar en segundo plano**.
2. **Batería sin restricciones**: Ajustes → Aplicaciones → Control Parental →
   Batería → **Sin restricciones**.
3. **Multiventana**: Ajustes → Funciones de accesibilidad → **Multiventana** →
   desactívalo. Eso quita la pantalla dividida y las ventanas flotantes. Aunque
   el niño vuelva a activarlo, la app **protege esas pantallas de Ajustes** (las
   cierra y vuelve al inicio), cierra sola el **PiP**, las **ventanas flotantes**
   y la **pantalla dividida** y, si alguna se niega a cerrarse, **cierra la app
   entera** (Forzar detención) para que no quede nada por encima del bloqueo.
4. **Accesibilidad**: Ajustes → Accesibilidad → Control Parental → activado.
   Después de cada actualización, desactívalo y actívalo otra vez.
5. **Recientes**: abre Recientes, desliza la tarjeta de Control Parental hacia
   abajo y pulsa el **candado** para que la limpieza de memoria no la cierre.

Desde la **v1.6.8** la app se recupera sola si Honor la cierra: un despertador
interno la reactiva cada ~5 minutos, el servicio de accesibilidad mantiene el
latido con el panel aunque muera el servicio en primer plano y, al abrir la
app, vuelve a arrancar todo. Si el panel muestra **Desconectado**, los cambios
(como Bloquear) no llegarán hasta que el teléfono se reconecte.

---

## Notas de seguridad y convivencia

- El teléfono **sabe** que está controlado: notificación visible y servicio listado
  en Accesibilidad. Eso es intencional y es lo que diferencia esto de un spyware.
- **Qué impide la protección actual**:
  - Desinstalar la app (Android desactiva el botón mientras el administrador esté activo).
  - Forzar la detención y borrar los datos desde Ajustes (Android también lo bloquea
    para apps administradoras en la mayoría de fabricantes).
  - Llegar a *Accesibilidad*, *Acceso al uso de apps* o *Administradores del dispositivo*:
    la app detecta esas pantallas y vuelve al inicio con un aviso.
  - Desvincular o cambiar ajustes desde la app: pide el PIN del padre.
- **Límites honestos** (sin *device owner*, que exige formatear el teléfono y un PC):
  - El padre puede saltarse el bloqueo durante 5 minutos después de escribir su PIN
    (y 15 minutos en la pantalla de *teléfono bloqueado*).
  - El botón **Bloquear teléfono** es una pantalla de advertencia de la app, no un
    bloqueo del sistema. Las llamadas entrantes y el teléfono de emergencia siguen
    funcionando; para abrir el marcador y llamar hay que desbloquear con el PIN.
  - La pantalla de bloqueo cubre también el inicio: pulsar **Inicio** ya no la quita.
    Las llamadas entrantes y las emergencias del sistema siguen apareciendo encima.
  - Un niño con conocimientos podría reiniciar en **modo seguro** (donde los servicios de
    accesibilidad y administradores están desactivados) y desinstalar. Es un caso extremo;
    si te preocupa, revisa el teléfono de vez en cuando.
  - Si el teléfono se queda sin la accesibilidad activa, la app avisa con una notificación
    de alta prioridad, pero no puede reactivarla sola (Android no lo permite).
- El token del teléfono se guarda hasheado (SHA-256) en la base de datos.
- El PIN se guarda hasheado (SHA-256) en el almacenamiento privado de la app.
- Los códigos de emparejamiento vencen en 1 hora y se borran al usarse.
- No compartas la `service_role` key. El panel solo usa la `anon` key.

---

## Estructura

```
parental/
├── README.md
├── supabase/
│   ├── schema.sql              # tablas, RLS y funciones RPC
│   ├── functions.sql           # solo funciones (reparacion)
│   ├── grants.sql              # permisos del panel
│   ├── updates.sql             # version de cada app y eventos de instalacion
│   ├── pc.sql                  # soporte de PC (plataforma, iconos, sync)
│   ├── pc-lock.sql             # "Bloquear ahora" anula el tiempo extra del PIN
│   └── lock.sql                # bloqueo total del telefono desde el panel
├── docs/                       # panel web (GitHub Pages)
│   ├── index.html
│   ├── app.js
│   ├── style.css
│   ├── version.json            # version nueva de la app (auto-actualizacion)
│   └── config.js               # <-- URL + anon key
└── android/
    ├── gradlew.bat
    └── app/src/main/
        ├── AndroidManifest.xml
        ├── java/com/controlparental/
        │   ├── ParentalApp.kt
        │   ├── data/           # Prefs, modelos, cliente Supabase
        │   ├── service/        # uso, sync, accesibilidad, notificacion
        │   ├── receiver/       # arranque tras reinicio
        │   └── ui/             # pantalla principal
        └── res/                # layout, textos, config.xml
```
