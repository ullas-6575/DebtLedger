-- Apply after 20261024145351. Monthly totals survive detail deletion;
-- explicit Undo keeps a separate, recoverable original for 30 days.
alter table public.monthly_summaries
  add column transfer_in_minor bigint not null default 0 check (transfer_in_minor >= 0),
  add column transfer_out_minor bigint not null default 0 check (transfer_out_minor >= 0);

create table public.record_trash (
  user_id uuid not null references auth.users(id) on delete cascade,
  entity_type text not null check (entity_type in ('TRANSACTION','PRIVATE_MOVEMENT','LOAN','LOAN_EVENT')),
  entity_id uuid not null,
  payload jsonb not null,
  trashed_at bigint not null,
  delete_after bigint not null check (delete_after = trashed_at + 2592000000),
  primary key (user_id, entity_type, entity_id)
);
create index record_trash_expiry on public.record_trash(delete_after);
alter table public.record_trash enable row level security;
revoke all on public.record_trash from anon, authenticated;
grant select on public.record_trash to authenticated;
create policy owner_read on public.record_trash for select to authenticated
  using ((select auth.uid()) = user_id);

create or replace function private.account_balance(who uuid, account_name text)
returns bigint language sql stable set search_path='' as $$
 select coalesce((select sum(income_minor-expense_minor+transfer_in_minor-transfer_out_minor)
   from public.monthly_summaries where user_id=who and account=account_name),0)
 +coalesce((select sum(case when type='INCOME' then amount_minor else -amount_minor end)
   from public.transactions where user_id=who and account=account_name and summary_status='ACTIVE'),0)
 +coalesce((select sum(amount_minor) from public.transactions where user_id=who
   and destination=account_name and type='TRANSFER' and summary_status='ACTIVE'),0)
 +coalesce((select sum((principal_minor-repaid_minor)*case when lender_id=who then -1 else 1 end)
   from public.loans where status in('ACTIVE','PARTIALLY_REPAID','REPAID') and
   ((lender_id=who and lender_account=account_name) or (borrower_id=who and borrower_account=account_name))),0)
 +coalesce((select sum(case when kind in('BORROW','RECEIVE_REPAYMENT') then amount else -amount end)
   from public.legacy_movements where owner_id=who and account=account_name),0);
$$;

create or replace function private.ledger_compact(who uuid)
returns void language plpgsql set search_path='' as $$
declare
 stamp bigint := (extract(epoch from now())*1000)::bigint;
 cutoff bigint := (extract(epoch from (date_trunc('month',now() at time zone 'Asia/Dhaka') at time zone 'Asia/Dhaka'))*1000)::bigint;
 r record;
begin
 perform pg_advisory_xact_lock(hashtextextended(who::text,42));
 insert into public.categories(id,user_id,name,icon,is_default,sort_order)
 select who::text||':other',who,'Others','📦',true,7
 where exists(select 1 from public.transactions where user_id=who and type='TRANSFER'
   and summary_status='ACTIVE' and occurred_at<cutoff)
 on conflict(id) do nothing;

 for r in
  select extract(year from to_timestamp(occurred_at/1000.0) at time zone 'Asia/Dhaka')::integer y,
   extract(month from to_timestamp(occurred_at/1000.0) at time zone 'Asia/Dhaka')::integer m,
   category_id,account,sum(inc)::bigint inc,sum(exp)::bigint exp,
   sum(tin)::bigint tin,sum(tout)::bigint tout,sum(n)::integer n
  from (
   select occurred_at,coalesce(category_id,who::text||':other') category_id,account,
    case when type='INCOME' then amount_minor else 0 end inc,
    case when type='EXPENSE' then amount_minor else 0 end exp,
    0::bigint tin,case when type='TRANSFER' then amount_minor else 0 end tout,1 n
   from public.transactions where user_id=who and summary_status='ACTIVE' and occurred_at<cutoff
   union all
   select occurred_at,who::text||':other',destination,0,0,amount_minor,0,0
   from public.transactions where user_id=who and summary_status='ACTIVE' and type='TRANSFER' and occurred_at<cutoff
  ) contributions group by 1,2,3,4
 loop
  insert into public.monthly_summaries(id,user_id,year,month,category_id,account,income_minor,expense_minor,
   transaction_count,generated_at,version,transfer_in_minor,transfer_out_minor)
  values(who::text||':'||r.y||':'||r.m||':'||r.category_id||':'||r.account,
   who,r.y,r.m,r.category_id,r.account,r.inc,r.exp,r.n,stamp,1,r.tin,r.tout)
  on conflict(user_id,year,month,category_id,account) do update set
   income_minor=public.monthly_summaries.income_minor+excluded.income_minor,
   expense_minor=public.monthly_summaries.expense_minor+excluded.expense_minor,
   transfer_in_minor=public.monthly_summaries.transfer_in_minor+excluded.transfer_in_minor,
   transfer_out_minor=public.monthly_summaries.transfer_out_minor+excluded.transfer_out_minor,
   transaction_count=public.monthly_summaries.transaction_count+excluded.transaction_count,
   generated_at=stamp,version=public.monthly_summaries.version+1;
 end loop;
 update public.transactions t set summary_status='TRASHED',summary_id=s.id,
  trashed_at=stamp,delete_after=stamp+2592000000,updated_at=stamp
 from public.monthly_summaries s where t.user_id=who and t.summary_status='ACTIVE' and t.occurred_at<cutoff
  and s.user_id=who and s.account=t.account and s.category_id=coalesce(t.category_id,who::text||':other')
  and s.year=extract(year from to_timestamp(t.occurred_at/1000.0) at time zone 'Asia/Dhaka')
  and s.month=extract(month from to_timestamp(t.occurred_at/1000.0) at time zone 'Asia/Dhaka');
 insert into public.deletions select id,user_id,stamp from public.transactions
  where user_id=who and delete_after<=stamp on conflict do nothing;
 delete from public.movements where owner_id=who and id in(select id from public.deletions where user_id=who);
 delete from public.transactions where user_id=who and delete_after<=stamp;
 delete from public.record_trash where user_id=who and delete_after<=stamp;
end $$;

alter function private.ledger_command(uuid,text,text,text,jsonb) rename to ledger_command_v4;
revoke all on function private.ledger_command_v4(uuid,text,text,text,jsonb) from public,anon,authenticated;

create function private.ledger_command(command_id uuid,entity_type text,entity_id text,action text,payload jsonb)
returns void language plpgsql security definer set search_path='' as $$
declare
 who uuid:=auth.uid(); stamp bigint:=(extract(epoch from now())*1000)::bigint;
 eid uuid; saved jsonb; trash public.record_trash; t public.transactions; m public.legacy_movements;
 l public.loans; e public.loan_events; r record; debt numeric:=0;
begin
 if who is null then raise exception 'Authentication required' using errcode='42501'; end if;
 perform pg_advisory_xact_lock(68192734);
 if exists(select 1 from private.ledger_commands where id=command_id and user_id=who) then return; end if;
 if action not in('UNDO','RESTORE') or entity_type not in('TRANSACTION','PRIVATE_MOVEMENT','LOAN','LOAN_EVENT') then
  perform private.ledger_command_v4(command_id,entity_type,entity_id,action,payload);
  return;
 end if;
 eid:=entity_id::uuid;

 if action='UNDO' then
  if not exists(select 1 from public.record_trash x where x.user_id=who and x.entity_type=ledger_command.entity_type and x.entity_id=eid) then
   if entity_type='TRANSACTION' then
    if not exists(select 1 from public.deletions where id=eid and user_id=who) then
     select * into strict t from public.transactions where id=eid and user_id=who for update;
     saved:=to_jsonb(t);
     if t.summary_status='TRASHED' then
      update public.monthly_summaries set
       income_minor=income_minor-case when t.type='INCOME' then t.amount_minor else 0 end,
       expense_minor=expense_minor-case when t.type='EXPENSE' then t.amount_minor else 0 end,
       transfer_out_minor=transfer_out_minor-case when t.type='TRANSFER' then t.amount_minor else 0 end,
       transaction_count=transaction_count-1,version=version+1 where id=t.summary_id and user_id=who;
      if t.type='TRANSFER' then
       update public.monthly_summaries set transfer_in_minor=transfer_in_minor-t.amount_minor,version=version+1
       where user_id=who and account=t.destination and category_id=who::text||':other'
        and year=extract(year from to_timestamp(t.occurred_at/1000.0) at time zone 'Asia/Dhaka')
        and month=extract(month from to_timestamp(t.occurred_at/1000.0) at time zone 'Asia/Dhaka');
      end if;
     end if;
     delete from public.transactions where id=eid and user_id=who;
     delete from public.monthly_summaries where user_id=who and transaction_count=0
      and income_minor=0 and expense_minor=0 and transfer_in_minor=0 and transfer_out_minor=0;
     if exists(select 1 from unnest(array['CASH','BKASH','BANK']) a where private.account_balance(who,a)<0) then
      raise exception 'Undo would leave insufficient account balance';
     end if;
     delete from public.movements where id=eid and owner_id=who;
     insert into public.deletions values(eid,who,stamp);
    end if;
   else
    if entity_type='PRIVATE_MOVEMENT' then
     select to_jsonb(x) into saved from public.legacy_movements x where id=eid and owner_id=who;
    elsif entity_type='LOAN' then
     select to_jsonb(x) into saved from public.loans x where id=eid and lender_id=who and status<>'CANCELLED';
    else
     select to_jsonb(x) into saved from public.loan_events x join public.loans p on p.id=x.loan_id
      where x.id=eid and p.lender_id=who and x.status='CONFIRMED';
    end if;
    perform private.ledger_command_v4(command_id,entity_type,entity_id,action,payload);
   end if;
   if saved is not null then
    insert into public.record_trash values(who,entity_type,eid,saved,stamp,stamp+2592000000);
   end if;
  end if;
 else
  select * into trash from public.record_trash x
   where x.user_id=who and x.entity_type=ledger_command.entity_type and x.entity_id=eid for update;
  if not found then
   -- A new receipt for an already restored record is also harmless.
   if (entity_type='TRANSACTION' and exists(select 1 from public.transactions where id=eid and user_id=who)) or
      (entity_type='PRIVATE_MOVEMENT' and exists(select 1 from public.legacy_movements where id=eid and owner_id=who)) or
      (entity_type='LOAN' and exists(select 1 from public.loans where id=eid and lender_id=who and status in('ACTIVE','PARTIALLY_REPAID','REPAID'))) or
      (entity_type='LOAN_EVENT' and exists(select 1 from public.loan_events x join public.loans p on p.id=x.loan_id
       where x.id=eid and p.lender_id=who and x.status='CONFIRMED')) then
    insert into private.ledger_commands(id,user_id) values(command_id,who);
    return;
   end if;
   raise exception 'Record is not in recovery Trash or its recovery period expired';
  end if;
  if trash.delete_after<=stamp then raise exception 'Recovery period expired'; end if;

  if entity_type='TRANSACTION' then
   t:=jsonb_populate_record(null::public.transactions,trash.payload);
   if t.user_id is distinct from who or t.id is distinct from eid then raise exception 'Invalid recovery owner'; end if;
   if t.type<>'INCOME' and private.account_balance(who,t.account)<t.amount_minor then
    raise exception 'Insufficient account balance to restore this transaction';
   end if;
   delete from public.deletions where id=eid and user_id=who;
   t.summary_status:='ACTIVE'; t.summary_id:=null; t.trashed_at:=null; t.delete_after:=null;
   t.sync_status:='SYNCED'; t.updated_at:=stamp; t.version:=t.version+1;
   insert into public.transactions select (t).*;
  elsif entity_type='PRIVATE_MOVEMENT' then
   m:=jsonb_populate_record(null::public.legacy_movements,trash.payload);
   if m.owner_id is distinct from who or m.id is distinct from eid then raise exception 'Invalid recovery owner'; end if;
   if m.kind in('LEND','PAY_REPAYMENT') and private.account_balance(who,m.account)<m.amount then
    raise exception 'Insufficient account balance to restore this private record';
   end if;
   delete from public.deletions where id=eid and user_id=who;
   insert into public.legacy_movements select (m).*;
   for r in select * from public.legacy_movements where owner_id=who and person=m.person order by occurred_at,created_at,id loop
    if (r.kind='RECEIVE_REPAYMENT' and (debt<=0 or r.amount>debt)) or
       (r.kind='PAY_REPAYMENT' and (debt>=0 or r.amount> -debt)) then raise exception 'Restoring would invalidate later repayments'; end if;
    debt:=debt+case when r.kind in('LEND','PAY_REPAYMENT') then r.amount else -r.amount end;
   end loop;
  elsif entity_type='LOAN' then
   select * into strict l from public.loans where id=eid and lender_id=who for update;
   if l.status<>'CANCELLED' or l.repaid_minor<>0 then raise exception 'Loan changed and cannot be restored'; end if;
   if private.account_balance(who,l.lender_account)<l.principal_minor then raise exception 'Insufficient lender balance to restore loan'; end if;
   update public.loans set status='ACTIVE',version=version+1 where id=eid;
  else
   select * into strict e from public.loan_events where id=eid for update;
   select * into strict l from public.loans where id=e.loan_id and lender_id=who for update;
   if e.status<>'UNDONE' or l.status not in('ACTIVE','PARTIALLY_REPAID') then raise exception 'Loan changed and repayment cannot be restored'; end if;
   if e.amount_minor>l.principal_minor-l.repaid_minor then raise exception 'Repayment exceeds balance'; end if;
   if private.account_balance(l.borrower_id,l.borrower_account)<e.amount_minor then raise exception 'Insufficient borrower balance'; end if;
   update public.loans set repaid_minor=repaid_minor+e.amount_minor,
    status=case when repaid_minor+e.amount_minor=principal_minor then 'REPAID' else 'PARTIALLY_REPAID' end,
    fully_repaid_at=case when repaid_minor+e.amount_minor=principal_minor then stamp end,version=version+1 where id=l.id;
   update public.loan_events set status='CONFIRMED' where id=eid;
   update public.loan_events set status='REJECTED' where loan_id=l.id and status='PENDING' and
    (l.repaid_minor+e.amount_minor=l.principal_minor or (type='REPAYMENT' and amount_minor>l.principal_minor-l.repaid_minor-e.amount_minor));
  end if;
  delete from public.record_trash x where x.user_id=who and x.entity_type=ledger_command.entity_type and x.entity_id=eid;
  perform private.ledger_compact(who);
 end if;
 if not exists(select 1 from private.ledger_commands where id=command_id and user_id=who) then
  insert into private.ledger_commands(id,user_id) values(command_id,who);
 end if;
end $$;
revoke all on function private.ledger_command(uuid,text,text,text,jsonb) from public,anon;
grant execute on function private.ledger_command(uuid,text,text,text,jsonb) to authenticated;
create or replace function public.ledger_command(command_id uuid,entity_type text,entity_id text,action text,payload jsonb)
returns void language sql security invoker set search_path='' as $$
 select private.ledger_command(command_id,entity_type,entity_id,action,payload)
$$;

-- Keep the existing snapshot contract and add recoverable originals as JSON text
-- so Room can cache them without custom JSON column converters.
alter function private.ledger_snapshot() rename to ledger_snapshot_v4;
revoke all on function private.ledger_snapshot_v4() from public,anon,authenticated;
create function private.ledger_snapshot() returns jsonb language plpgsql security definer set search_path='' as $$
declare who uuid:=auth.uid(); result jsonb;
begin
 if who is null then raise exception 'Authentication required' using errcode='42501'; end if;
 result:=private.ledger_snapshot_v4();
 return result||jsonb_build_object('recovery_supported',true,'trash',coalesce((
  select jsonb_agg(to_jsonb(t)||jsonb_build_object('payload',t.payload::text))
  from public.record_trash t where user_id=who
 ),'[]'::jsonb));
end $$;
revoke all on function private.ledger_snapshot() from public,anon;
grant execute on function private.ledger_snapshot() to authenticated;
create or replace function public.ledger_snapshot() returns jsonb language sql security invoker set search_path='' as $$
 select private.ledger_snapshot()
$$;

create or replace function private.ledger_sweep() returns void language plpgsql set search_path='' as $$
declare who uuid;
begin
 perform pg_advisory_xact_lock(68192734);
 for who in select user_id from public.transactions union select user_id from public.record_trash loop
  perform private.ledger_compact(who);
 end loop;
end $$;
do $$ begin
 if exists(select 1 from pg_extension where extname='pg_cron') then
  perform cron.schedule('ledger-trash-cleanup','17 * * * *','select private.ledger_sweep()');
 end if;
end $$;
