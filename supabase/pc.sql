-- ============================================================
--  Control Parental - Soporte para PC (Windows)
--  Ejecutar UNA VEZ en Supabase > SQL Editor > New query
--  (pegar todo, no seleccionar nada, Run)
--
--  Incluye lo de app-icons.sql (columna icon y sync_device con
--  iconos), asi que si ya lo ejecutaste no pasa nada: se vuelve
--  a crear igual.
-- ============================================================

-- 1. Tipo de dispositivo: android (telefono) o windows (PC)
alter table public.devices
  add column if not exists platform text not null default 'android';

-- 1a. Marca de tiempo del ultimo "Bloquear" del panel. La PC la usa para
--     anular el tiempo extra del PIN cuando el padre quiere bloquear ya.
alter table public.devices
  add column if not exists lock_at bigint not null default 0;

-- 1b. Iconos de las apps (lo mismo que app-icons.sql)
alter table public.device_apps
  add column if not exists icon text;

-- 2. Emparejamiento con tipo de dispositivo
drop function if exists public.pair_device(text, text, text, text);

create or replace function public.pair_device(
  p_code       text,
  p_device_uid text,
  p_name       text,
  p_token      text,
  p_platform   text default 'android'
)
returns table (device_id uuid, device_name text)
language plpgsql
security definer
set search_path = public, extensions
as $fn$
declare
  v_id   uuid;
  v_name text;
  v_plat text;
begin
  if coalesce(length(p_token), 0) < 32 then
    raise exception 'invalid_token';
  end if;

  select d.id, d.name into v_id, v_name
  from public.devices d
  where d.pairing_code = upper(trim(p_code))
    and (d.pairing_expires_at is null or d.pairing_expires_at > now())
  limit 1;

  if v_id is null then
    raise exception 'invalid_code';
  end if;

  v_plat := lower(coalesce(nullif(trim(p_platform), ''), 'android'));
  if v_plat not in ('android', 'windows') then
    v_plat := 'android';
  end if;

  update public.devices d
  set device_uid         = p_device_uid,
      token_hash         = encode(digest(p_token, 'sha256'), 'hex'),
      pairing_code       = null,
      pairing_expires_at = null,
      name               = coalesce(nullif(trim(p_name), ''), d.name),
      platform           = v_plat,
      last_seen          = now()
  where d.id = v_id;

  return query select v_id, v_name;
end;
$fn$;

grant execute on function public.pair_device(text, text, text, text, text) to anon, authenticated;

-- 3. sync_device: guarda el icono y devuelve que apps aun no lo tienen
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
  v_icon    text;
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
    v_icon  := nullif(v_item ->> 'icon', '');

    if v_pkg is null or v_pkg = '' then
      continue;
    end if;

    if v_icon is not null and length(v_icon) > 60000 then
      v_icon := null;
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
      insert into public.device_apps (device_id, package, label, version, icon, updated_at)
      values (v_id, v_pkg, coalesce(v_label, v_pkg), v_ver, v_icon, now());

      insert into public.app_events (device_id, package, label, kind, version)
      values (v_id, v_pkg, coalesce(v_label, v_pkg), 'installed', v_ver);
    else
      update public.device_apps da
      set label      = coalesce(v_label, da.label),
          version    = coalesce(v_ver, da.version),
          icon       = coalesce(v_icon, da.icon),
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
    'lock_at',      d.lock_at,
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
    ), '[]'::jsonb),
    'icons_missing', coalesce((
      select jsonb_agg(da.package)
      from public.device_apps da
      where da.device_id = v_id and da.icon is null
    ), '[]'::jsonb)
  ) into v_cfg
  from public.devices d
  where d.id = v_id;

  return v_cfg;
end;
$fn$;

grant execute on function public.sync_device(text, date, jsonb) to anon, authenticated;
notify pgrst, 'reload schema';

-- Verificacion: deben devolver true
select exists (
  select 1 from information_schema.columns
  where table_schema = 'public'
    and table_name = 'devices'
    and column_name = 'platform'
) as devices_platform;

select exists (
  select 1 from information_schema.columns
  where table_schema = 'public'
    and table_name = 'device_apps'
    and column_name = 'icon'
) as device_apps_icon;
