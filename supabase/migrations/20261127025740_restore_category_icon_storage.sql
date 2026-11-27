-- Older clients and transfer compaction still write this compatibility field.
alter table public.categories
  add column if not exists icon text not null default '📦'
  check (length(icon) between 1 and 16);

notify pgrst, 'reload schema';
