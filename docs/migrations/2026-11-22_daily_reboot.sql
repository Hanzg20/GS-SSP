-- Daily reboot (2026-11-22): 253 stopped responding to taps after 22 days up (leaked ad screens,
-- fixed in AdActivity). A nightly REBOOT clears that kind of slow build-up. Opt-in per device.
-- Runs 08:45 UTC = 03:45 EST (04:45 EDT), after the 03:30 auto batch close.

alter table public.devices add column if not exists daily_reboot boolean not null default false;
grant select (daily_reboot) on public.devices to authenticated;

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
      where t.device_sn = d.sn and t.created_at > now() - interval '10 minutes');
  get diagnostics n = row_count;
  return n;
end $$;

revoke all on function public.ops_daily_reboot() from public, anon, authenticated;

select cron.unschedule('daily-reboot') where exists (select 1 from cron.job where jobname = 'daily-reboot');
select cron.schedule('daily-reboot', '45 8 * * *', 'select public.ops_daily_reboot()');

update public.devices set daily_reboot = true
where sn in ('WP6350VQ36000253', 'WP6350VQ36000254');
