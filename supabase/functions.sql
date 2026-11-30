-- ============================================================
--  Control Parental - SOLO funciones y permisos
--  Usar este archivo si las tablas ya existen pero las
--  funciones fallaron (error de "dollar-quoted string").
--
--  En Supabase: SQL Editor > New query > pegar TODO > Run
--  IMPORTANTE: no selecciones texto, ejecuta el archivo entero.
-- ============================================================

create extension if not exists pgcrypto with schema extensions;

-- 1. Alta de dispositivo (padre autenticado)
create or replace function public.create_device(p_name text)
returns table (device_id uuid, pairing_code text)
language plpgsql
security definer
set search_path = public, extensions
as $fn$
declare
  v_code text;
  v_id   uuid;
  v_name text;
begin
  if auth.uid() is null then
    raise exception 'not_authenticated';
  end if;

  v_code := upper(substr(encode(gen_random_bytes(5), 'hex'), 1, 8));
  v_name := coalesce(nullif(trim(p_name), ''), 'Dispositivo');

  insert into public.devices (owner_id, name, token_hash, pairing_code, pairing_expires_at)
  values (auth.uid(), v_name, '', v_code, now() + interval '1 hour')
  returning id into v_id;

  return query select v_id, v_code;
end;
$fn$;

-- 2. Emparejamiento del telefono con el codigo
create or replace function public.pair_device(
  p_code       text,
  p_device_uid text,
  p_name       text,
  p_token      text
)
returns table (device_id uuid, device_name text)
language plpgsql
security definer
set search_path = public, extensions
as $fn$
declare
  v_id   uuid;
  v_name text;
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

  update public.devices d
  set device_uid         = p_device_uid,
      token_hash         = encode(digest(p_token, 'sha256'), 'hex'),
      pairing_code       = null,
      pairing_expires_at = null,
      name               = coalesce(nullif(trim(p_name), ''), d.name),
      last_seen          = now()
  where d.id = v_id;

  return query select v_id, v_name;
end;
$fn$;

-- 3. Sincronizacion: sube uso, baja limites y horarios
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
  v_id    uuid;
  v_item  jsonb;
  v_pkg   text;
  v_sec   integer;
  v_label text;
  v_cfg   jsonb;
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

    if v_pkg is null or v_pkg = '' then
      continue;
    end if;

    insert into public.usage_daily (device_id, day, package, seconds)
    values (v_id, p_day, v_pkg, greatest(v_sec, 0))
    on conflict (device_id, day, package)
    do update set seconds = excluded.seconds;

    if v_label is not null and v_label <> '' then
      insert into public.device_apps (device_id, package, label, updated_at)
      values (v_id, v_pkg, v_label, now())
      on conflict (device_id, package)
      do update set label = excluded.label, updated_at = now();
    end if;
  end loop;

  delete from public.usage_daily
  where device_id = v_id and day < p_day - 90;

  select jsonb_build_object(
    'device_id', v_id,
    'name',      d.name,
    'paused',    d.paused,
    'limits',    coalesce((
      select jsonb_object_agg(l.package, l.daily_minutes)
      from public.app_limits l where l.device_id = v_id
    ), '{}'::jsonb),
    'bedtimes',  coalesce((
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

-- 4. Permisos de ejecucion
grant execute on function public.create_device(text)                 to authenticated;
grant execute on function public.pair_device(text, text, text, text) to anon, authenticated;
grant execute on function public.sync_device(text, date, jsonb)      to anon, authenticated;

-- 5. Refrescar la cache de la API
notify pgrst, 'reload schema';
