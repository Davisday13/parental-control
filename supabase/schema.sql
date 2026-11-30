-- ============================================================
--  Control Parental - Esquema Supabase
--  Ejecutar completo en: Supabase > SQL Editor > New query
-- ============================================================

create extension if not exists pgcrypto with schema extensions;

-- ------------------------------------------------------------
-- 1. TABLAS
-- ------------------------------------------------------------

-- Dispositivos (el telefono del hijo)
create table if not exists public.devices (
  id                 uuid primary key default gen_random_uuid(),
  owner_id           uuid not null references auth.users(id) on delete cascade,
  name               text not null default 'Dispositivo',
  device_uid         text unique,                 -- id estable generado por la app
  token_hash         text not null,               -- sha256 del token del dispositivo
  pairing_code       text unique,                 -- codigo temporal para emparejar
  pairing_expires_at timestamptz,
  paused             boolean not null default false,
  last_seen          timestamptz,
  created_at         timestamptz not null default now()
);

-- Limite diario por app (minutos). 0 = sin limite
create table if not exists public.app_limits (
  device_id     uuid not null references public.devices(id) on delete cascade,
  package       text not null,
  daily_minutes integer not null check (daily_minutes >= 0),
  updated_at    timestamptz not null default now(),
  primary key (device_id, package)
);

-- Uso acumulado por dia y app (segundos)
create table if not exists public.usage_daily (
  device_id uuid not null references public.devices(id) on delete cascade,
  day       date not null,
  package   text not null,
  seconds   integer not null default 0,
  primary key (device_id, day, package)
);

-- Catalogo de apps instaladas que reporta el telefono (para el selector del padre)
create table if not exists public.device_apps (
  device_id  uuid not null references public.devices(id) on delete cascade,
  package    text not null,
  label      text,
  version    text,
  first_seen timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  primary key (device_id, package)
);

-- Historial de apps instaladas o actualizadas
create table if not exists public.app_events (
  id         bigserial primary key,
  device_id  uuid not null references public.devices(id) on delete cascade,
  package    text not null,
  label      text,
  kind       text not null check (kind in ('installed', 'updated')),
  version    text,
  created_at timestamptz not null default now()
);

-- Horario de descanso (hora de dormir)
create table if not exists public.bedtimes (
  id         uuid primary key default gen_random_uuid(),
  device_id  uuid not null references public.devices(id) on delete cascade,
  label      text not null default 'Hora de dormir',
  start_time time not null,
  end_time   time not null,
  days       smallint[] not null default '{0,1,2,3,4,5,6}', -- 0=domingo ... 6=sabado
  enabled    boolean not null default true,
  created_at timestamptz not null default now()
);

create index if not exists idx_usage_device_day on public.usage_daily (device_id, day);
create index if not exists idx_limits_device    on public.app_limits (device_id);
create index if not exists idx_app_events_device on public.app_events (device_id, created_at desc);

-- ------------------------------------------------------------
-- 2. RLS: el padre solo ve lo suyo. El telefono entra por RPC.
-- ------------------------------------------------------------

alter table public.devices      enable row level security;
alter table public.app_limits   enable row level security;
alter table public.usage_daily  enable row level security;
alter table public.device_apps  enable row level security;
alter table public.bedtimes     enable row level security;
alter table public.app_events   enable row level security;

drop policy if exists devices_owner on public.devices;
create policy devices_owner on public.devices
  for all
  using (owner_id = auth.uid())
  with check (owner_id = auth.uid());

drop policy if exists app_limits_owner on public.app_limits;
create policy app_limits_owner on public.app_limits
  for all
  using (exists (select 1 from public.devices d where d.id = device_id and d.owner_id = auth.uid()))
  with check (exists (select 1 from public.devices d where d.id = device_id and d.owner_id = auth.uid()));

drop policy if exists bedtimes_owner on public.bedtimes;
create policy bedtimes_owner on public.bedtimes
  for all
  using (exists (select 1 from public.devices d where d.id = device_id and d.owner_id = auth.uid()))
  with check (exists (select 1 from public.devices d where d.id = device_id and d.owner_id = auth.uid()));

drop policy if exists usage_read_owner on public.usage_daily;
create policy usage_read_owner on public.usage_daily
  for select
  using (exists (select 1 from public.devices d where d.id = device_id and d.owner_id = auth.uid()));

drop policy if exists apps_read_owner on public.device_apps;
create policy apps_read_owner on public.device_apps
  for select
  using (exists (select 1 from public.devices d where d.id = device_id and d.owner_id = auth.uid()));

drop policy if exists app_events_read_owner on public.app_events;
create policy app_events_read_owner on public.app_events
  for select
  using (exists (select 1 from public.devices d where d.id = device_id and d.owner_id = auth.uid()));

-- ------------------------------------------------------------
-- 3. RPC: alta de dispositivo y emparejamiento
-- ------------------------------------------------------------

-- El padre (autenticado) crea un dispositivo y recibe un codigo de 8 caracteres.
create or replace function public.create_device(p_name text)
returns table (device_id uuid, pairing_code text)
language plpgsql
security definer
set search_path = public, extensions
as $$
declare
  v_code  text;
  v_id    uuid;
  v_name  text;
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
$$;

-- El telefono canjea el codigo por su token (que el propio telefono genera).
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
as $$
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
$$;

-- ------------------------------------------------------------
-- 4. RPC: sincronizacion del telefono (sube uso, baja configuracion)
-- ------------------------------------------------------------

create or replace function public.sync_device(
  p_token text,
  p_day   date,
  p_items jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = public, extensions
as $$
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

      -- Solo avisar si antes ya teniamos una version conocida.
      if v_ver is not null and v_old_ver is not null and v_old_ver <> v_ver then
        insert into public.app_events (device_id, package, label, kind, version)
        values (v_id, v_pkg, coalesce(v_label, v_pkg), 'updated', v_ver);
      end if;
    end if;
  end loop;

  -- conservar 90 dias
  delete from public.usage_daily
  where device_id = v_id and day < p_day - 90;

  -- conservar los ultimos 200 eventos por telefono
  delete from public.app_events
  where device_id = v_id
    and id not in (
      select e.id from public.app_events e
      where e.device_id = v_id
      order by e.created_at desc
      limit 200
    );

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
$$;

-- ------------------------------------------------------------
-- 5. Permisos
-- ------------------------------------------------------------

grant usage on schema public to anon, authenticated;

grant select, insert, update, delete on public.devices     to authenticated;
grant select, insert, update, delete on public.app_limits  to authenticated;
grant select, insert, update, delete on public.bedtimes    to authenticated;
grant select                         on public.usage_daily to authenticated;
grant select                         on public.device_apps to authenticated;
grant select                         on public.app_events to authenticated;

grant execute on function public.create_device(text)                     to authenticated;
grant execute on function public.pair_device(text, text, text, text)     to anon, authenticated;
grant execute on function public.sync_device(text, date, jsonb)          to anon, authenticated;
