-- ============================================================
--  Control Parental - Permisos de tablas para el panel
--  Ejecutar si el panel muestra "Sin telefonos" aunque el
--  telefono ya este emparejado y sincronizando.
--
--  Supabase: SQL Editor > New query > pegar TODO > Run
-- ============================================================

grant usage on schema public to authenticated;

-- El panel puede leer y gestionar sus propios dispositivos.
-- RLS sigue limitando cada fila al dueno (owner_id = auth.uid()).
grant select, insert, update, delete on public.devices     to authenticated;
grant select, insert, update, delete on public.app_limits  to authenticated;
grant select, insert, update, delete on public.bedtimes    to authenticated;
grant select                         on public.usage_daily to authenticated;
grant select                         on public.device_apps to authenticated;

-- El telefono (rol anon) no necesita permisos de tabla:
-- usa pair_device y sync_device, que son SECURITY DEFINER.

-- Refrescar la cache de la API
notify pgrst, 'reload schema';

-- Verificacion: las 5 primeras columnas deben salir en true
select
  has_table_privilege('authenticated', 'public.devices',     'SELECT') as devices_select,
  has_table_privilege('authenticated', 'public.devices',     'UPDATE') as devices_update,
  has_table_privilege('authenticated', 'public.app_limits',  'INSERT') as limits_insert,
  has_table_privilege('authenticated', 'public.bedtimes',    'INSERT') as bedtimes_insert,
  has_table_privilege('authenticated', 'public.usage_daily', 'SELECT') as usage_select;
