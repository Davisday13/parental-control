-- ============================================================
--  Control Parental - Limite TOTAL de uso del telefono al dia
--  Ejecutar UNA VEZ en Supabase > SQL Editor > New query
--  (pegar todo, no seleccionar nada, Run)
--
--  Ejemplo: 120 = 2 horas de pantalla al dia. Al llegar, el
--  telefono se bloquea igual que con el boton "Bloquear telefono".
--  0 = sin limite.
-- ============================================================

-- 1. Nueva columna en devices
alter table public.devices
  add column if not exists daily_limit_minutes integer not null default 0;

-- 2. sync_device: devuelve tambien el limite total del telefono
create or replace function public.sync_device(
  p_token text,
  p_day   date,
  p_items jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = public, extensions
as $fn$
declare
  v_id      uuid;
  v_item    jsonb;
  v_pkg     text;
  v_sec     integer;
  v_label   text;
  v_ver     text;
  v_old_ver text;
  v_exists  boolean;
  v_cfg     jsonb;
begin
  select d.id into v_id
  from public.devices d
  where d.token_hash = encode(digest(p_token, 'sha256'), 'hex')
  limit 1;

  if v_id is null then
    raise exception 'unauthorized';
  end if;

  update public.devices d set last_seen = now() where d.id = v_id;

  for v_item in select * from jsonb_array_elements(coalesce(p_items, '[]'::jsonb))
  loop
    v_pkg   := v_item ->> 'package';
    v_sec   := coalesce((v_item ->> 'seconds')::int, 0);
    v_label := v_item ->> 'label';
    v_ver   := nullif(v_item ->> 'version', '');

    if v_pkg is null or v_pkg = '' then
      continue;
    end if;

    insert into public.usage_daily (device_id, day, package, seconds)
    values (v_id, p_day, v_pkg, greatest(v_sec, 0))
    on conflict (device_id, day, package)
    do update set seconds = excluded.seconds;

    select da.version into v_old_ver
    from public.device_apps da
    where da.device_id = v_id and da.package = v_pkg;
    v_exists := found;

    if not v_exists then
      insert into public.device_apps (device_id, package, label, version, updated_at)
      values (v_id, v_pkg, coalesce(v_label, v_pkg), v_ver, now());

      insert into public.app_events (device_id, package, label, kind, version)
      values (v_id, v_pkg, coalesce(v_label, v_pkg), 'installed', v_ver);
    else
      update public.device_apps da
      set label      = coalesce(v_label, da.label),
          version    = coalesce(v_ver, da.version),
          updated_at = now()
      where da.device_id = v_id and da.package = v_pkg;

      if v_ver is not null and v_old_ver is not null and v_old_ver <> v_ver then
        insert into public.app_events (device_id, package, label, kind, version)
        values (v_id, v_pkg, coalesce(v_label, v_pkg), 'updated', v_ver);
      end if;
    end if;
  end loop;

  delete from public.usage_daily
  where device_id = v_id and day < p_day - 90;

  delete from public.app_events
  where device_id = v_id
    and id not in (
      select e.id from public.app_events e
      where e.device_id = v_id
      order by e.created_at desc
      limit 200
    );

  select jsonb_build_object(
    'device_id',    v_id,
    'name',         d.name,
    'paused',       d.paused,
    'locked',       d.locked,
    'lock_message', d.lock_message,
    'phone_limit_minutes', coalesce(d.daily_limit_minutes, 0),
    'limits',       coalesce((
      select jsonb_object_agg(l.package, l.daily_minutes)
      from public.app_limits l where l.device_id = v_id
    ), '{}'::jsonb),
    'bedtimes',     coalesce((
      select jsonb_agg(jsonb_build_object(
        'start',   to_char(b.start_time, 'HH24:MI'),
        'end',     to_char(b.end_time,   'HH24:MI'),
        'days',    to_jsonb(b.days),
        'enabled', b.enabled
      ))
      from public.bedtimes b where b.device_id = v_id and b.enabled
    ), '[]'::jsonb)
  ) into v_cfg
  from public.devices d
  where d.id = v_id;

  return v_cfg;
end;
$fn$;

-- 3. Permisos y refresco de la cache de la API
grant execute on function public.sync_device(text, date, jsonb) to anon, authenticated;
notify pgrst, 'reload schema';

-- Verificacion: debe devolver true
select exists (
  select 1 from information_schema.columns
  where table_schema = 'public'
    and table_name = 'devices'
    and column_name = 'daily_limit_minutes'
) as devices_daily_limit_minutes;
