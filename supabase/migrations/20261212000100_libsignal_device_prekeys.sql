-- 6PIN libsignal device metadata and one-time prekeys.
-- Existing device rows remain valid; new Android clients populate the new fields.
alter table public.user_devices
  add column if not exists registration_id integer,
  add column if not exists device_number smallint not null default 1,
  add column if not exists signed_prekey_id integer,
  add column if not exists kyber_signed_prekey_id integer,
  add column if not exists kyber_signed_prekey_public text,
  add column if not exists kyber_signed_prekey_signature text;

alter table public.user_devices
  add constraint user_devices_registration_id_check
    check (registration_id is null or registration_id between 1 and 16380),
  add constraint user_devices_device_number_check
    check (device_number between 1 and 255),
  add constraint user_devices_signed_prekey_id_check
    check (signed_prekey_id is null or signed_prekey_id >= 0),
  add constraint user_devices_kyber_signed_prekey_id_check
    check (kyber_signed_prekey_id is null or kyber_signed_prekey_id >= 0);

create table if not exists public.device_prekeys (
  device_id uuid not null references public.user_devices(id) on delete cascade,
  key_type text not null check (key_type in ('ec', 'kyber')),
  key_id integer not null check (key_id >= 0),
  public_key text not null,
  created_at timestamptz not null default now(),
  claimed_at timestamptz,
  claimed_by uuid references auth.users(id) on delete set null,
  primary key (device_id, key_type, key_id)
);

create index if not exists device_prekeys_available_idx
  on public.device_prekeys (device_id, key_type, created_at, key_id)
  where claimed_at is null;

alter table public.device_prekeys enable row level security;

grant select, insert, delete on table public.device_prekeys to authenticated;

drop policy if exists "Users manage own one-time prekeys" on public.device_prekeys;
create policy "Users manage own one-time prekeys"
  on public.device_prekeys
  for all
  to authenticated
  using (
    exists (
      select 1
      from public.user_devices d
      where d.id = device_prekeys.device_id
        and d.user_id = (select auth.uid())
    )
  )
  with check (
    exists (
      select 1
      from public.user_devices d
      where d.id = device_prekeys.device_id
        and d.user_id = (select auth.uid())
        and d.revoked_at is null
    )
  );

create or replace function public.claim_device_prekey(
  p_conversation_id uuid,
  p_device_id uuid,
  p_key_type text
)
returns table (
  device_id uuid,
  key_type text,
  key_id integer,
  public_key text
)
language plpgsql
security definer
set search_path = ''
as $function$
begin
  if auth.uid() is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;

  if p_key_type not in ('ec', 'kyber') then
    raise exception 'Unsupported prekey type' using errcode = '22023';
  end if;

  if not exists (
    select 1
    from public.conversation_members cm
    where cm.conversation_id = p_conversation_id
      and cm.user_id = (select auth.uid())
  ) then
    raise exception 'Conversation membership required' using errcode = '42501';
  end if;

  if not exists (
    select 1
    from public.user_devices d
    join public.conversation_members cm
      on cm.user_id = d.user_id
     and cm.conversation_id = p_conversation_id
    where d.id = p_device_id
      and d.revoked_at is null
  ) then
    raise exception 'Target device is not an active conversation member' using errcode = '42501';
  end if;

  return query
    with candidate as (
      select p.device_id, p.key_type, p.key_id
      from public.device_prekeys p
      where p.device_id = p_device_id
        and p.key_type = p_key_type
        and p.claimed_at is null
      order by p.created_at, p.key_id
      limit 1
      for update skip locked
    ),
    claimed as (
      update public.device_prekeys p
      set claimed_at = now(),
          claimed_by = (select auth.uid())
      from candidate c
      where p.device_id = c.device_id
        and p.key_type = c.key_type
        and p.key_id = c.key_id
      returning p.device_id, p.key_type, p.key_id, p.public_key
    )
    select claimed.device_id, claimed.key_type, claimed.key_id, claimed.public_key
    from claimed;
end;
$function$;

revoke all on function public.claim_device_prekey(uuid, uuid, text) from public;
revoke all on function public.claim_device_prekey(uuid, uuid, text) from anon;
grant execute on function public.claim_device_prekey(uuid, uuid, text) to authenticated;
