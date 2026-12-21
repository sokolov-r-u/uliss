alter table auth.users add column email_verified boolean not null default true;
update auth.users set status = 'ACTIVE' where status = 'PENDING_VERIFICATION';

create table auth.registration_link (
    email varchar(254) primary key,
    digest text unique not null,
    expires_at timestamptz not null,
    issued_at timestamptz not null
);

create table auth.mail_attempt (bucket text not null, attempted_at timestamptz not null);
create index mail_attempt_bucket_time on auth.mail_attempt(bucket, attempted_at);
