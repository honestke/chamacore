-- ChamaCore schema. Money is integer cents (KES). The ledger is double-entry and
-- append-only: the database itself refuses unbalanced, cross-group, edited or
-- deleted entries, whatever the application does.

create table chama_groups (
    id                 uuid primary key,
    name               text not null check (char_length(name) between 3 and 100),
    account_code       text not null unique check (account_code ~ '^[A-Z0-9]{3,12}$'),
    contribution_cents bigint not null check (contribution_cents > 0),
    interest_rate_bps  int not null check (interest_rate_bps between 0 and 2000),
    max_loan_multiple  numeric(4, 2) not null check (max_loan_multiple > 0 and max_loan_multiple <= 10),
    created_by         text not null,
    created_at         timestamptz not null default now()
);

create table members (
    id         uuid primary key,
    group_id   uuid not null references chama_groups (id),
    member_no  int not null check (member_no > 0),
    subject    text not null,
    name       text not null check (char_length(name) between 2 and 100),
    phone      text not null check (phone ~ '^254[17][0-9]{8}$'),
    role       text not null check (role in ('CHAIR', 'TREASURER', 'SECRETARY', 'MEMBER')),
    status     text not null default 'ACTIVE' check (status in ('ACTIVE', 'EXITED')),
    joined_at  timestamptz not null default now(),
    unique (group_id, member_no),
    unique (group_id, subject),
    unique (group_id, phone)
);

create table accounts (
    id        uuid primary key,
    group_id  uuid not null references chama_groups (id),
    code      text not null,
    name      text not null,
    type      text not null check (type in ('ASSET', 'LIABILITY', 'EQUITY', 'INCOME')),
    member_id uuid references members (id),
    unique (group_id, code)
);

create table journal_entries (
    id              uuid primary key,
    group_id        uuid not null references chama_groups (id),
    kind            text not null,
    reference       text not null,
    idempotency_key text not null,
    description     text not null,
    created_by      text not null,
    created_at      timestamptz not null default now(),
    unique (group_id, idempotency_key)
);

create table journal_lines (
    id           bigint generated always as identity primary key,
    entry_id     uuid not null references journal_entries (id),
    account_id   uuid not null references accounts (id),
    amount_cents bigint not null check (amount_cents <> 0) -- debit > 0, credit < 0
);
create index journal_lines_account_idx on journal_lines (account_id);
create index journal_lines_entry_idx on journal_lines (entry_id);

-- Checked at commit, so all lines of an entry are inserted first.
create function check_entry() returns trigger language plpgsql as $$
declare
    total bigint;
    lines int;
begin
    select coalesce(sum(amount_cents), 0), count(*) into total, lines
      from journal_lines where entry_id = new.entry_id;
    if total <> 0 or lines < 2 then
        raise exception 'journal entry % is unbalanced (sum %, % lines)', new.entry_id, total, lines using errcode = '23514';
    end if;
    if exists (select 1 from journal_lines l
                 join accounts a on a.id = l.account_id
                 join journal_entries e on e.id = l.entry_id
                where l.entry_id = new.entry_id and a.group_id <> e.group_id) then
        raise exception 'journal entry % uses another group''s accounts', new.entry_id using errcode = '23514';
    end if;
    return null;
end $$;

create function check_entry_header() returns trigger language plpgsql as $$
begin
    if not exists (select 1 from journal_lines where entry_id = new.id) then
        raise exception 'journal entry % has no lines', new.id using errcode = '23514';
    end if;
    return null;
end $$;

create constraint trigger journal_lines_balanced after insert on journal_lines
    deferrable initially deferred for each row execute function check_entry();
create constraint trigger journal_entries_have_lines after insert on journal_entries
    deferrable initially deferred for each row execute function check_entry_header();

create table loans (
    id              uuid primary key,
    group_id        uuid not null references chama_groups (id),
    member_id       uuid not null references members (id),
    principal_cents bigint not null check (principal_cents > 0),
    interest_cents  bigint not null check (interest_cents >= 0),
    term_months     int not null check (term_months between 1 and 36),
    purpose         text not null check (char_length(purpose) between 3 and 200),
    status          text not null check (status in ('REQUESTED', 'APPROVED', 'REJECTED', 'DISBURSED', 'REPAID')),
    requested_at    timestamptz not null default now(),
    disbursed_at    timestamptz,
    repaid_at       timestamptz
);
create unique index loans_one_open_per_member on loans (member_id) where status in ('REQUESTED', 'APPROVED', 'DISBURSED');

create table loan_decisions (
    loan_id     uuid not null references loans (id),
    official_id uuid not null references members (id),
    decision    text not null check (decision in ('APPROVE', 'REJECT')),
    decided_at  timestamptz not null default now(),
    primary key (loan_id, official_id)
);

create table mpesa_receipts (
    trans_id     text primary key,
    group_id     uuid references chama_groups (id),
    member_id    uuid references members (id),
    bill_ref     text not null,
    amount_cents bigint not null check (amount_cents > 0),
    outcome      text not null,
    received_at  timestamptz not null default now()
);

create table outbox (
    id           bigint generated always as identity primary key,
    group_id     uuid not null,
    event_type   text not null,
    payload      jsonb not null,
    created_at   timestamptz not null default now(),
    published_at timestamptz
);
create index outbox_unpublished_idx on outbox (id) where published_at is null;

create table audit_log (
    id         bigint generated always as identity primary key,
    group_id   uuid,
    actor      text not null,
    action     text not null,
    detail     jsonb not null default '{}',
    created_at timestamptz not null default now()
);
create index audit_log_group_idx on audit_log (group_id, id);

-- Append-only records: money movements, decisions, receipts and the audit trail.
create function reject_change() returns trigger language plpgsql as $$
begin
    raise exception '% is append-only', tg_table_name using errcode = '42501';
end $$;

do $$
declare t text;
begin
    foreach t in array array['journal_entries', 'journal_lines', 'loan_decisions', 'mpesa_receipts', 'audit_log'] loop
        execute format('create trigger %I before update or delete on %I for each row execute function reject_change()', t || '_no_change', t);
        execute format('create trigger %I before truncate on %I for each statement execute function reject_change()', t || '_no_truncate', t);
    end loop;
end $$;
