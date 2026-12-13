-- Require signed Kyber signatures for PQXDH one-time prekeys.
alter table public.device_prekeys
  add column if not exists signature text;

alter table public.device_prekeys
  add constraint device_prekeys_signature_by_type_check
  check (
    (key_type = 'ec' and signature is null)
    or (key_type = 'kyber' and signature is not null)
  );

create unique index if not exists user_devices_active_device_number_idx
  on public.user_devices (user_id, device_number)
  where revoked_at is null;

-- Serialize registration per account so two fresh installs cannot claim the
-- same libsignal device number.
create or replace function public.register_signal_device(
  p_device_id uuid,
  p_device_label text,
  p_identity_public_key text,
  p_registration_id integer,
  p_signed_prekey_id integer,
  p_signed_prekey_public text,
  p_signed_prekey_signature text,
  p_kyber_signed_prekey_id integer,
  p_kyber_signed_prekey_public text,
  p_kyber_signed_prekey_signature text
)
returns setof public.user_devices
language plpgsql
security definer
set search_path = ''
as $function$
declare
  v_user_id uuid := auth.uid();
  v_device_number smallint;
  v_existing public.user_devices%rowtype;
begin
  if v_user_id is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;

  if p_device_id is null
     or p_identity_public_key is null or length(p_identity_public_key) = 0
     or p_registration_id is null or p_registration_id < 1 or p_registration_id > 16380
     or p_signed_prekey_id is null or p_signed_prekey_id < 0
     or p_signed_prekey_public is null or length(p_signed_prekey_public) = 0
     or p_signed_prekey_signature is null or length(p_signed_prekey_signature) = 0
     or p_kyber_signed_prekey_id is null or p_kyber_signed_prekey_id < 0
     or p_kyber_signed_prekey_public is null or length(p_kyber_signed_prekey_public) = 0
     or p_kyber_signed_prekey_signature is null or length(p_kyber_signed_prekey_signature) = 0 then
    raise exception 'Invalid public device key material' using errcode = '22023';
  end if;

  perform pg_advisory_xact_lock(hashtext(v_user_id::text));

  select *
    into v_existing
    from public.user_devices d
   where d.id = p_device_id
   for update;

  if found then
    if v_existing.user_id <> v_user_id or v_existing.revoked_at is not null then
      raise exception 'Device identifier is already owned or revoked' using errcode = '42501';
    end if;

    update public.user_devices
       set device_label = coalesce(p_device_label, ''),
           identity_public_key = p_identity_public_key,
           registration_id = p_registration_id,
           signed_prekey_id = p_signed_prekey_id,
           signed_prekey_public = p_signed_prekey_public,
           signed_prekey_signature = p_signed_prekey_signature,
           kyber_signed_prekey_id = p_kyber_signed_prekey_id,
           kyber_signed_prekey_public = p_kyber_signed_prekey_public,
           kyber_signed_prekey_signature = p_kyber_signed_prekey_signature
     where id = p_device_id;
  else
    select coalesce(max(d.device_number), 0) + 1
      into v_device_number
      from public.user_devices d
     where d.user_id = v_user_id
       and d.revoked_at is null;

    if v_device_number > 255 then
      raise exception 'Maximum active 6PIN device count reached' using errcode = '54000';
    end if;

    insert into public.user_devices (
      id, user_id, device_label, identity_public_key,
      registration_id, device_number,
      signed_prekey_id, signed_prekey_public, signed_prekey_signature,
      kyber_signed_prekey_id, kyber_signed_prekey_public, kyber_signed_prekey_signature
    ) values (
      p_device_id, v_user_id, coalesce(p_device_label, ''), p_identity_public_key,
      p_registration_id, v_device_number,
      p_signed_prekey_id, p_signed_prekey_public, p_signed_prekey_signature,
      p_kyber_signed_prekey_id, p_kyber_signed_prekey_public, p_kyber_signed_prekey_signature
    );
  end if;

  return query select * from public.user_devices d where d.id = p_device_id;
end;
$function$;

revoke all on function public.register_signal_device(uuid, text, text, integer, integer, text, text, integer, text, text) from public;
revoke all on function public.register_signal_device(uuid, text, text, integer, integer, text, text, integer, text, text) from anon;
grant execute on function public.register_signal_device(uuid, text, text, integer, integer, text, text, integer, text, text) to authenticated;

-- Replace the claim RPC so a recipient gets the Kyber signature alongside
-- the public KEM key. The claim is atomic and only available to conversation members.
drop function if exists public.claim_device_prekey(uuid, uuid, text);

create function public.claim_device_prekey(
  p_conversation_id uuid,
  p_device_id uuid,
  p_key_type text
)
returns table (
  device_id uuid,
  key_type text,
  key_id integer,
  public_key text,
  signature text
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
      returning p.device_id, p.key_type, p.key_id, p.public_key, p.signature
    )
    select claimed.device_id, claimed.key_type, claimed.key_id, claimed.public_key, claimed.signature
    from claimed;
end;
$function$;

revoke all on function public.claim_device_prekey(uuid, uuid, text) from public;
revoke all on function public.claim_device_prekey(uuid, uuid, text) from anon;
grant execute on function public.claim_device_prekey(uuid, uuid, text) to authenticated;
