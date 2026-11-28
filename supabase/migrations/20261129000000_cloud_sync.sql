-- Guest Experience TV · cloud sync, version 1
--
-- Run once in the Supabase dashboard: SQL Editor › New query › paste this file › Run.
-- It is safe to run again: everything is created with IF NOT EXISTS / CREATE OR REPLACE.
--
-- Design
--  * One table, public.tvs. Nobody reads or writes it directly: the apps only call the functions
--    below (RLS is on and there are no table grants), so every rule lives in this file.
--  * A TV has no user account. On first start it makes a random secret, keeps it on the TV and
--    registers with tv_register(); the database stores only a SHA-256 hash of that secret.
--  * A host signs in with an email code (Supabase Auth) and claims a TV with the 6-digit code the
--    TV shows in Host Mode. From then on only that host can read or change the TV's content.
--  * Every save bumps content_version. The TV asks "anything newer than version N?" once a minute.
--  * Business errors come back as {"error": "..."} instead of exceptions, so failed claim attempts
--    are still recorded for rate limiting.

create extension if not exists pgcrypto with schema extensions;

drop function if exists public.tv_seed_content(uuid, text, jsonb);

create table if not exists public.tvs (
  id                 uuid primary key default gen_random_uuid(),
  secret_hash        bytea not null,
  owner_id           uuid references auth.users (id) on delete set null,
  name               text,
  content            jsonb,
  content_version    bigint not null default 0,
  content_updated_at timestamptz,
  claim_code         text,
  claim_expires_at   timestamptz,
  app_version        text,
  last_seen_at       timestamptz not null default now(),
  created_at         timestamptz not null default now()
);

create index if not exists tvs_owner_idx on public.tvs (owner_id);
create unique index if not exists tvs_claim_code_idx on public.tvs (claim_code) where claim_code is not null;

-- Failed claim attempts per host, for rate limiting code guesses.
create table if not exists public.claim_failures (
  user_id uuid not null,
  at      timestamptz not null default now()
);
create index if not exists claim_failures_user_idx on public.claim_failures (user_id, at);

alter table public.tvs enable row level security;
alter table public.claim_failures enable row level security;
revoke all on public.tvs from anon, authenticated;
revoke all on public.claim_failures from anon, authenticated;

-- ---------------------------------------------------------------------------------------------
-- Internal helpers (not callable through the API)
-- ---------------------------------------------------------------------------------------------

create or replace function public._gx_hash(p_secret text)
returns bytea
language sql immutable
set search_path = ''
as $$ select extensions.digest(convert_to(p_secret, 'UTF8'), 'sha256') $$;

-- A fresh 6-digit code that no other TV is showing right now.
create or replace function public._gx_new_claim_code()
returns text
language plpgsql volatile
set search_path = ''
as $$
declare
  v_code text;
begin
  loop
    v_code := lpad((('x' || encode(extensions.gen_random_bytes(4), 'hex'))::bit(32)::bigint % 1000000)::text, 6, '0');
    exit when not exists (
      select 1 from public.tvs where claim_code = v_code and claim_expires_at > now()
    );
  end loop;
  -- Free the code if an expired TV still holds it (the unique index covers expired codes too).
  update public.tvs set claim_code = null where claim_code = v_code;
  return v_code;
end $$;

-- The TV row for (id, secret), or null when either is wrong.
create or replace function public._gx_tv(p_tv_id uuid, p_secret text)
returns public.tvs
language sql stable
set search_path = ''
as $$
  select t.* from public.tvs t
  where t.id = p_tv_id and t.secret_hash = public._gx_hash(p_secret)
$$;

create or replace function public._gx_tv_json(t public.tvs)
returns jsonb
language sql stable
set search_path = ''
as $$
  select jsonb_build_object(
    'id', t.id,
    'name', coalesce(t.name, ''),
    'content', t.content,
    'version', t.content_version,
    'updatedAt', t.content_updated_at,
    'lastSeenAt', t.last_seen_at,
    'appVersion', t.app_version
  )
$$;

-- ---------------------------------------------------------------------------------------------
-- Called by the TV app (anon key, no user)
-- ---------------------------------------------------------------------------------------------

-- First start, or after the TV's record was lost: creates the TV and its first claim code.
create or replace function public.tv_register(p_secret text, p_app_version text default null)
returns jsonb
language plpgsql volatile security definer
set search_path = ''
as $$
declare
  v_id uuid;
  v_code text;
  v_expires timestamptz := now() + interval '15 minutes';
begin
  if p_secret is null or length(p_secret) < 32 or length(p_secret) > 128 then
    return jsonb_build_object('error', 'bad_secret');
  end if;

  -- Housekeeping: forget TVs nobody claimed that have been silent for 30 days.
  delete from public.tvs where owner_id is null and last_seen_at < now() - interval '30 days';

  v_code := public._gx_new_claim_code();
  insert into public.tvs (secret_hash, claim_code, claim_expires_at, app_version)
  values (public._gx_hash(p_secret), v_code, v_expires, left(p_app_version, 40))
  returning id into v_id;

  return jsonb_build_object('tvId', v_id, 'claimCode', v_code, 'claimExpiresAt', v_expires);
end $$;

-- Regular check-in. Returns the content only when it is newer than p_have_version.
--   status "unknown"   → this TV id/secret is not in the database; register again
--   status "unclaimed" → show claimCode so a host can add the TV (a new code is issued when expired)
--   status "claimed"   → owned by a host; "content" is present when there is something newer
create or replace function public.tv_sync(
  p_tv_id uuid,
  p_secret text,
  p_have_version bigint default 0,
  p_app_version text default null
)
returns jsonb
language plpgsql volatile security definer
set search_path = ''
as $$
declare
  t public.tvs;
begin
  t := public._gx_tv(p_tv_id, p_secret);
  if t.id is null then
    return jsonb_build_object('status', 'unknown');
  end if;

  if t.owner_id is null then
    if t.claim_code is null or t.claim_expires_at <= now() then
      t.claim_code := public._gx_new_claim_code();
      t.claim_expires_at := now() + interval '15 minutes';
    end if;
    update public.tvs
       set last_seen_at = now(), app_version = coalesce(left(p_app_version, 40), app_version),
           claim_code = t.claim_code, claim_expires_at = t.claim_expires_at
     where id = t.id;
    return jsonb_build_object('status', 'unclaimed', 'claimCode', t.claim_code, 'claimExpiresAt', t.claim_expires_at);
  end if;

  -- At most one write every 5 minutes for a TV that checks in every minute.
  if t.last_seen_at < now() - interval '5 minutes' or t.app_version is distinct from left(p_app_version, 40) then
    update public.tvs
       set last_seen_at = now(), app_version = coalesce(left(p_app_version, 40), app_version)
     where id = t.id;
  end if;

  return jsonb_build_object(
    'status', 'claimed',
    'name', coalesce(t.name, ''),
    'version', t.content_version,
    'needsSeed', t.content is null
  ) || case
         when t.content is not null and t.content_version > coalesce(p_have_version, 0)
         then jsonb_build_object('content', t.content)
         else '{}'::jsonb
       end;
end $$;

-- The TV uploads content it changed itself: right after a host claims it (so the host starts from
-- what the TV already shows), and after edits made with the remote or a phone on the same Wi-Fi.
-- p_base_version is the cloud version the TV last had; if the host saved since, the push is
-- refused with "conflict" and the TV takes the host's version on its next sync.
create or replace function public.tv_push_content(
  p_tv_id uuid,
  p_secret text,
  p_content jsonb,
  p_base_version bigint
)
returns jsonb
language plpgsql volatile security definer
set search_path = ''
as $$
declare
  t public.tvs;
begin
  t := public._gx_tv(p_tv_id, p_secret);
  if t.id is null then return jsonb_build_object('error', 'unknown'); end if;
  if t.owner_id is null then return jsonb_build_object('error', 'unclaimed'); end if;
  if jsonb_typeof(p_content) is distinct from 'object' or octet_length(p_content::text) > 65536 then
    return jsonb_build_object('error', 'invalid_content');
  end if;

  select * into t from public.tvs where id = t.id for update;
  if p_base_version is distinct from t.content_version then
    return jsonb_build_object('error', 'conflict', 'version', t.content_version);
  end if;

  update public.tvs
     set content = p_content, content_version = content_version + 1, content_updated_at = now(),
         last_seen_at = now()
   where id = t.id
  returning content_version into t.content_version;
  return jsonb_build_object('version', t.content_version);
end $$;

-- ---------------------------------------------------------------------------------------------
-- Called by the Host app (signed-in user)
-- ---------------------------------------------------------------------------------------------

create or replace function public.host_list_tvs()
returns jsonb
language sql stable security definer
set search_path = ''
as $$
  select coalesce(jsonb_agg(public._gx_tv_json(t) order by t.created_at), '[]'::jsonb)
  from public.tvs t
  where auth.uid() is not null and t.owner_id = auth.uid()
$$;

create or replace function public.host_claim_tv(p_code text, p_name text default null)
returns jsonb
language plpgsql volatile security definer
set search_path = ''
as $$
declare
  v_uid uuid := auth.uid();
  t public.tvs;
begin
  if v_uid is null then return jsonb_build_object('error', 'not_signed_in'); end if;

  if (select count(*) from public.claim_failures
       where user_id = v_uid and at > now() - interval '1 hour') >= 10 then
    return jsonb_build_object('error', 'too_many_attempts');
  end if;

  select * into t from public.tvs
   where claim_code = trim(p_code) and claim_expires_at > now() and owner_id is null
   for update;

  if t.id is null then
    insert into public.claim_failures (user_id) values (v_uid);
    delete from public.claim_failures where at < now() - interval '1 day';
    return jsonb_build_object('error', 'wrong_code');
  end if;

  update public.tvs
     set owner_id = v_uid,
         name = nullif(left(trim(coalesce(p_name, '')), 60), ''),
         claim_code = null,
         claim_expires_at = null
   where id = t.id
  returning * into t;

  return public._gx_tv_json(t);
end $$;

-- Saves new content. With p_base_version, refuses if someone else saved in the meantime.
create or replace function public.host_save_content(p_tv_id uuid, p_content jsonb, p_base_version bigint default null)
returns jsonb
language plpgsql volatile security definer
set search_path = ''
as $$
declare
  t public.tvs;
begin
  if auth.uid() is null then return jsonb_build_object('error', 'not_signed_in'); end if;
  select * into t from public.tvs where id = p_tv_id and owner_id = auth.uid() for update;
  if t.id is null then return jsonb_build_object('error', 'not_found'); end if;
  if jsonb_typeof(p_content) is distinct from 'object' or octet_length(p_content::text) > 65536 then
    return jsonb_build_object('error', 'invalid_content');
  end if;
  if p_base_version is not null and p_base_version <> t.content_version then
    return jsonb_build_object('error', 'conflict', 'tv', public._gx_tv_json(t));
  end if;

  update public.tvs
     set content = p_content, content_version = content_version + 1, content_updated_at = now()
   where id = t.id
  returning * into t;
  return public._gx_tv_json(t);
end $$;

create or replace function public.host_rename_tv(p_tv_id uuid, p_name text)
returns jsonb
language plpgsql volatile security definer
set search_path = ''
as $$
declare
  t public.tvs;
begin
  if auth.uid() is null then return jsonb_build_object('error', 'not_signed_in'); end if;
  update public.tvs set name = nullif(left(trim(coalesce(p_name, '')), 60), '')
   where id = p_tv_id and owner_id = auth.uid()
  returning * into t;
  if t.id is null then return jsonb_build_object('error', 'not_found'); end if;
  return public._gx_tv_json(t);
end $$;

-- Releases the TV: the cloud copy is erased and the TV goes back to showing a claim code.
-- The TV keeps showing its last content until someone claims it again.
create or replace function public.host_remove_tv(p_tv_id uuid)
returns jsonb
language plpgsql volatile security definer
set search_path = ''
as $$
declare
  v_id uuid;
begin
  if auth.uid() is null then return jsonb_build_object('error', 'not_signed_in'); end if;
  update public.tvs
     set owner_id = null, name = null, content = null, content_updated_at = null
   where id = p_tv_id and owner_id = auth.uid()
  returning id into v_id;
  if v_id is null then return jsonb_build_object('error', 'not_found'); end if;
  return jsonb_build_object('removed', v_id);
end $$;

-- Deletes the signed-in host's account (required for Google Play) and releases all their TVs.
create or replace function public.delete_my_account()
returns jsonb
language plpgsql volatile security definer
set search_path = ''
as $$
declare
  v_uid uuid := auth.uid();
begin
  if v_uid is null then return jsonb_build_object('error', 'not_signed_in'); end if;
  update public.tvs
     set owner_id = null, name = null, content = null, content_updated_at = null
   where owner_id = v_uid;
  delete from public.claim_failures where user_id = v_uid;
  delete from auth.users where id = v_uid;
  return jsonb_build_object('deleted', true);
end $$;

-- Cheap query for the weekly keep-alive job, so a free project is never paused for inactivity.
create or replace function public.ping()
returns jsonb
language sql stable security definer
set search_path = ''
as $$ select jsonb_build_object('ok', true, 'tvs', (select count(*) from public.tvs)) $$;

-- ---------------------------------------------------------------------------------------------
-- Who may call what. New functions are executable by everyone by default, so lock them all down
-- and then open only the public entry points.
-- ---------------------------------------------------------------------------------------------

revoke execute on function
  public._gx_hash(text),
  public._gx_new_claim_code(),
  public._gx_tv(uuid, text),
  public._gx_tv_json(public.tvs),
  public.tv_register(text, text),
  public.tv_sync(uuid, text, bigint, text),
  public.tv_push_content(uuid, text, jsonb, bigint),
  public.host_list_tvs(),
  public.host_claim_tv(text, text),
  public.host_save_content(uuid, jsonb, bigint),
  public.host_rename_tv(uuid, text),
  public.host_remove_tv(uuid),
  public.delete_my_account(),
  public.ping()
from public, anon, authenticated;

grant execute on function
  public.tv_register(text, text),
  public.tv_sync(uuid, text, bigint, text),
  public.tv_push_content(uuid, text, jsonb, bigint),
  public.ping()
to anon, authenticated;

grant execute on function
  public.host_list_tvs(),
  public.host_claim_tv(text, text),
  public.host_save_content(uuid, jsonb, bigint),
  public.host_rename_tv(uuid, text),
  public.host_remove_tv(uuid),
  public.delete_my_account()
to authenticated;
