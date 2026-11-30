-- ============================================================
--  Control Parental - Deteccion de apps instaladas/actualizadas
--  Ejecutar UNA VEZ en Supabase > SQL Editor > New query
--  (pegar todo, no seleccionar nada, Run)
-- ============================================================

-- 1. Columnas nuevas en el catalogo de apps del telefono
alter table public.device_apps add column if not exists version    text;
alter table public.device_apps add column if not exists first_seen timestamptz not null default now();

-- 2. Historial de instalaciones y actualizaciones
create table if not exists public.app_events (
  id         bigserial primary key,
  device_id  uuid not null references public.devices(id) on delete cascade,
  package    text not null,
  label      text,
  kind       text not null check (kind in ('installed', 'updated')),
  version    text,
  created_at timestamptz not null default now()
);

create index if not exists idx_app_events_device
  on public.app_events (device_id, created_at desc);

alter table public.app_events enable row level security;

drop policy if exists app_events_read_owner on public.app_events;
create policy app_events_read_owner on public.app_events
  for select
  using (exists (
    select 1 from public.devices d
    where d.id = device_id and d.owner_id = auth.uid()
  ));

-- 3. sync_device ahora guarda la version y registra los cambios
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

      -- Solo avisar si antes ya teniamos una version conocida.
      if v_ver is not null and v_old_ver is not null and v_old_ver <> v_ver then
        insert into public.app_events (device_id, package, label, kind, version)
        values (v_id, v_pkg, coalesce(v_label, v_pkg), 'updated', v_ver);
      end if;
    end if;
  end loop;

  -- conservar 90 dias de uso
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
$fn$;

-- 4. Permisos
grant usage on schema public to authenticated;
grant select on public.app_events to authenticated;
grant execute on function public.sync_device(text, date, jsonb) to anon, authenticated;

-- 5. Refrescar la cache de la API
notify pgrst, 'reload schema';

-- Verificacion rapida (debe devolver true y la tabla app_events)
select
  exists (
    select 1 from information_schema.columns
    where table_schema = 'public' and table_name = 'device_apps' and column_name = 'version'
  ) as device_apps_version,
  to_regclass('public.app_events') is not null as app_events_table;
