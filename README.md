# Control Parental

App de control de uso de apps para el teléfono de un hijo, con panel web para el padre
y base de datos gratis en **Supabase**.

Esta versión es una app **nueva y separada**. No toca ni reutiliza el código de
`android/`, `server/` ni `dashboard/` del proyecto anterior.

---

## Qué hace

- Mide cuánto tiempo se usa cada app al día (`UsageStatsManager`).
- Bloquea una app cuando se agota su límite diario o durante el horario de descanso
  (servicio de accesibilidad que solo lee el **paquete** de la app en primer plano).
- El padre entra al panel web, ve el uso del día y configura límites y horarios.
- El teléfono muestra una **notificación permanente** de que el control está activo.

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

> El plan gratis de Supabase pausa proyectos inactivos tras ~7 días sin uso.
> Con la app sincronizando cada 15 minutos no debería pasar.

### Opcional: confirmación de correo

En **Authentication > Providers > Email** puedes desactivar *Confirm email* mientras
pruebas. Si lo dejas activo, el padre tendrá que confirmar el correo antes de entrar.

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

> En Xiaomi/Huawei/Samsung conviene además permitir "inicio automático" y
> bloquear la app en la lista de ahorro de energía.

---

## Paso 6 — Emparejar

1. En el panel web, crea una cuenta e inicia sesión.
2. Escribe el nombre del teléfono y pulsa **Generar código**.
3. En la app del teléfono, escribe ese código y pulsa **Emparejar**.
4. A los pocos segundos el panel mostrará el uso de hoy.

---

## Uso diario

- **Uso de hoy**: tiempo por app.
- **Límites diarios**: elige app + minutos. Al llegar, la app se cierra sola.
- **Horario de descanso**: por ejemplo 21:00–07:00 de lunes a viernes.
- **Pausar**: suspende todo el control temporalmente.
- **Eliminar**: borra el teléfono y sus datos.

---

## Notas de seguridad y convivencia

- El teléfono **sabe** que está controlado: notificación visible y servicio listado
  en Accesibilidad. Eso es intencional y es lo que diferencia esto de un spyware.
- El hijo puede desactivar la accesibilidad desde Ajustes. Si necesitas impedir la
  desinstalación, se puede añadir *Device Admin* más adelante (también visible),
  pero no está incluido en esta versión.
- El token del teléfono se guarda hasheado (SHA-256) en la base de datos.
- Los códigos de emparejamiento vencen en 1 hora y se borran al usarse.
- No compartas la `service_role` key. El panel solo usa la `anon` key.

---

## Estructura

```
parental/
├── README.md
├── supabase/
│   └── schema.sql              # tablas, RLS y funciones RPC
├── docs/                       # panel web (GitHub Pages)
│   ├── index.html
│   ├── app.js
│   ├── style.css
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
