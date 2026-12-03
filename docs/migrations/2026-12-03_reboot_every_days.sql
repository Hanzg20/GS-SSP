-- Reboot every N days (2026-12-03): 254 (4G SIM) came back from the 03:45 daily reboot with no
-- 4G signal and stayed offline 03:34 -> 11:07 (owner). Fewer reboots, fewer chances to lose the
-- network: 254 now every 14 days. 1 = every night (the default, 253 stays on it).
-- The cron job and its time (03:45 EST) are unchanged; a device is skipped while its last daily
-- REBOOT is younger than its interval (an hour of slack so the same 03:45 slot is hit).

begin;

alter table public.devices add column if not exists reboot_every_days integer not null default 1;
alter table public.devices drop constraint if exists devices_reboot_every_days_check;
alter table public.devices add constraint devices_reboot_every_days_check check (reboot_every_days between 1 and 60);
comment on column public.devices.reboot_every_days is
  'Days between the 03:45 EST daily reboots when daily_reboot is on (1 = every night). Set by sys admins in SQL.';
grant select (reboot_every_days) on public.devices to authenticated;

create or replace function public.ops_daily_reboot()
returns integer
language plpgsql
security definer
set search_path = public
as $$
declare n integer;
begin
  insert into device_commands (device_sn, command, payload)
  select d.sn, 'REBOOT', jsonb_build_object('reason', 'daily')
  from devices d
  where d.daily_reboot
    and d.is_active
    and d.last_seen > now() - interval '30 minutes'       -- offline: the command would only expire
    and not exists (                                        -- a sale in the last 10 min: skip tonight
      select 1 from transactions t
      where t.device_sn = d.sn and t.created_at > now() - interval '10 minutes')
    and not exists (                                        -- rebooted within its interval: not yet
      select 1 from device_commands c
      where c.device_sn = d.sn and c.command = 'REBOOT' and c.payload->>'reason' = 'daily'
        and c.created_at > now() - make_interval(days => d.reboot_every_days) + interval '1 hour');
  get diagnostics n = row_count;
  return n;
end $$;

revoke all on function public.ops_daily_reboot() from public, anon, authenticated;

update public.devices set reboot_every_days = 14 where sn = 'WP6350VQ36000254';

commit;

notify pgrst, 'reload schema';
