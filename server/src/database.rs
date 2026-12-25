use async_trait::async_trait;
use hbb_common::{log, ResultType};
use sqlx::{
    sqlite::SqliteConnectOptions, ConnectOptions, Connection, Error as SqlxError, SqliteConnection,
};
use std::{ops::DerefMut, str::FromStr};
//use sqlx::postgres::PgPoolOptions;
//use sqlx::mysql::MySqlPoolOptions;

type Pool = deadpool::managed::Pool<DbPool>;

pub struct DbPool {
    url: String,
}

#[async_trait]
impl deadpool::managed::Manager for DbPool {
    type Type = SqliteConnection;
    type Error = SqlxError;
    async fn create(&self) -> Result<SqliteConnection, SqlxError> {
        let mut opt = SqliteConnectOptions::from_str(&self.url).unwrap();
        opt.log_statements(log::LevelFilter::Debug);
        SqliteConnection::connect_with(&opt).await
    }
    async fn recycle(
        &self,
        obj: &mut SqliteConnection,
    ) -> deadpool::managed::RecycleResult<SqlxError> {
        Ok(obj.ping().await?)
    }
}

#[derive(Clone)]
pub struct Database {
    pool: Pool,
}

#[derive(Default)]
pub struct Peer {
    pub guid: Vec<u8>,
    pub id: String,
    pub uuid: Vec<u8>,
    pub pk: Vec<u8>,
    pub user: Option<Vec<u8>>,
    pub info: String,
    pub status: Option<i64>,
}

#[derive(Clone, Debug, Default, sqlx::FromRow)]
pub struct AccountRecord {
    pub id: String,
    pub username: String,
    pub password_hash: String,
    pub display_name: String,
    pub token_version: i64,
}

#[derive(Clone, Debug, Default, sqlx::FromRow)]
pub struct AccountDeviceRecord {
    pub peer_id: String,
    pub device_name: String,
    pub platform: String,
    pub hostname: String,
    pub device_username: String,
    pub allow_same_account_passwordless: bool,
    pub updated_at: String,
}

#[derive(Clone, Debug, Default, sqlx::FromRow)]
pub struct AccountKeymapRecord {
    pub plans_json: String,
    pub selections_json: String,
    pub updated_at: String,
}

impl Database {
    pub async fn new(url: &str) -> ResultType<Database> {
        if !std::path::Path::new(url).exists() {
            std::fs::File::create(url).ok();
        }
        let n: usize = crate::common::get_arg_or("MAX_DATABASE_CONNECTIONS", "1".to_owned())
            .parse()
            .unwrap_or(1);
        log::debug!("MAX_DATABASE_CONNECTIONS={}", n);
        let pool = Pool::new(
            DbPool {
                url: url.to_owned(),
            },
            n,
        );
        let _ = pool.get().await?; // test
        let db = Database { pool };
        db.create_tables().await?;
        Ok(db)
    }

    async fn create_tables(&self) -> ResultType<()> {
        sqlx::query!(
            "
            create table if not exists peer (
                guid blob primary key not null,
                id varchar(100) not null,
                uuid blob not null,
                pk blob not null,
                created_at datetime not null default(current_timestamp),
                user blob,
                status tinyint,
                note varchar(300),
                info text not null
            ) without rowid;
            create unique index if not exists index_peer_id on peer (id);
            create index if not exists index_peer_user on peer (user);
            create index if not exists index_peer_created_at on peer (created_at);
            create index if not exists index_peer_status on peer (status);
        "
        )
        .execute(self.pool.get().await?.deref_mut())
        .await?;
        sqlx::query(
            "
            create table if not exists account (
                id varchar(64) primary key not null,
                username varchar(64) not null unique,
                password_hash varchar(255) not null,
                display_name varchar(128) not null default '',
                token_version integer not null default 1,
                created_at datetime not null default(current_timestamp),
                updated_at datetime not null default(current_timestamp)
            );
            create table if not exists account_device (
                account_id varchar(64) not null,
                peer_id varchar(255) not null,
                device_name varchar(255) not null default '',
                platform varchar(64) not null default '',
                hostname varchar(255) not null default '',
                device_username varchar(255) not null default '',
                allow_same_account_passwordless integer not null default 0,
                updated_at datetime not null default(current_timestamp),
                primary key (account_id, peer_id)
            );
            create index if not exists index_account_device_account on account_device (account_id);
            create table if not exists account_keymap (
                account_id varchar(64) primary key not null,
                plans_json text not null default '[]',
                selections_json text not null default '{}',
                updated_at datetime not null default(current_timestamp)
            );
            create table if not exists server_config (
                key varchar(64) primary key not null,
                value text not null,
                updated_at datetime not null default(current_timestamp)
            );
            create table if not exists revoked_token (
                jti varchar(128) primary key not null,
                account_id varchar(64) not null default '',
                token_version integer not null default 0,
                revoked_at datetime not null default(current_timestamp)
            );
            create index if not exists index_revoked_token_account on revoked_token (account_id);
            create table if not exists consumed_tickets (
                jti varchar(128) primary key not null,
                exp_ts integer not null
            );
            create index if not exists index_consumed_tickets_exp on consumed_tickets (exp_ts);
        ",
        )
        .execute(self.pool.get().await?.deref_mut())
        .await?;
        // Safe migrations for existing databases.
        let has_token_version: i64 = sqlx::query_scalar(
            "select count(*) from pragma_table_info('account') where name = 'token_version'",
        )
        .fetch_one(self.pool.get().await?.deref_mut())
        .await?;
        if has_token_version == 0 {
            sqlx::query("alter table account add column token_version integer not null default 1")
                .execute(self.pool.get().await?.deref_mut())
                .await?;
        }
        let has_allow_passwordless: i64 = sqlx::query_scalar(
            "select count(*) from pragma_table_info('account_device') where name = 'allow_same_account_passwordless'",
        )
        .fetch_one(self.pool.get().await?.deref_mut())
        .await?;
        if has_allow_passwordless == 0 {
            sqlx::query("alter table account_device add column allow_same_account_passwordless integer not null default 0")
                .execute(self.pool.get().await?.deref_mut())
                .await?;
        }
        let has_custom_name: i64 = sqlx::query_scalar(
            "select count(*) from pragma_table_info('account_device') where name = 'custom_name'",
        )
        .fetch_one(self.pool.get().await?.deref_mut())
        .await?;
        if has_custom_name == 0 {
            sqlx::query("alter table account_device add column custom_name integer not null default 0")
                .execute(self.pool.get().await?.deref_mut())
                .await?;
            sqlx::query("update account_device set custom_name = 1 where device_name != '' and device_name != hostname")
                .execute(self.pool.get().await?.deref_mut())
                .await?;
        }
        Ok(())
    }

    pub async fn get_peer(&self, id: &str) -> ResultType<Option<Peer>> {
        Ok(sqlx::query_as!(
            Peer,
            "select guid, id, uuid, pk, user, status, info from peer where id = ?",
            id
        )
        .fetch_optional(self.pool.get().await?.deref_mut())
        .await?)
    }

    pub async fn insert_peer(
        &self,
        id: &str,
        uuid: &[u8],
        pk: &[u8],
        info: &str,
    ) -> ResultType<Vec<u8>> {
        let guid = uuid::Uuid::new_v4().as_bytes().to_vec();
        sqlx::query!(
            "insert into peer(guid, id, uuid, pk, info) values(?, ?, ?, ?, ?)",
            guid,
            id,
            uuid,
            pk,
            info
        )
        .execute(self.pool.get().await?.deref_mut())
        .await?;
        Ok(guid)
    }

    pub async fn update_pk(
        &self,
        guid: &Vec<u8>,
        id: &str,
        pk: &[u8],
        info: &str,
    ) -> ResultType<()> {
        sqlx::query!(
            "update peer set id=?, pk=?, info=? where guid=?",
            id,
            pk,
            info,
            guid
        )
        .execute(self.pool.get().await?.deref_mut())
        .await?;
        Ok(())
    }

    pub async fn create_account(
        &self,
        username: &str,
        password_hash: &str,
        display_name: &str,
    ) -> ResultType<AccountRecord> {
        let id = uuid::Uuid::new_v4().to_string();
        sqlx::query(
            "insert into account(id, username, password_hash, display_name) values(?, ?, ?, ?)",
        )
        .bind(&id)
        .bind(username)
        .bind(password_hash)
        .bind(display_name)
        .execute(self.pool.get().await?.deref_mut())
        .await?;
        Ok(AccountRecord {
            id,
            username: username.to_owned(),
            password_hash: password_hash.to_owned(),
            display_name: display_name.to_owned(),
            token_version: 1,
        })
    }

    pub async fn get_account_by_username(&self, username: &str) -> ResultType<Option<AccountRecord>> {
        let row = sqlx::query_as::<_, AccountRecord>(
            "select id, username, password_hash, display_name, token_version from account where username = ?",
        )
        .bind(username)
        .fetch_optional(self.pool.get().await?.deref_mut())
        .await?;
        Ok(row)
    }

    pub async fn get_account_by_id(&self, id: &str) -> ResultType<Option<AccountRecord>> {
        let row = sqlx::query_as::<_, AccountRecord>(
            "select id, username, password_hash, display_name, token_version from account where id = ?",
        )
        .bind(id)
        .fetch_optional(self.pool.get().await?.deref_mut())
        .await?;
        Ok(row)
    }

    pub async fn list_accounts(&self) -> ResultType<Vec<AccountRecord>> {
        let rows = sqlx::query_as::<_, AccountRecord>(
            "select id, username, password_hash, display_name, token_version from account order by username asc",
        )
        .fetch_all(self.pool.get().await?.deref_mut())
        .await?;
        Ok(rows)
    }

    pub async fn update_account_password(
        &self,
        username: &str,
        password_hash: &str,
    ) -> ResultType<bool> {
        let res = sqlx::query(
            "update account set password_hash = ?, token_version = token_version + 1, updated_at = current_timestamp where username = ?",
        )
        .bind(password_hash)
        .bind(username)
        .execute(self.pool.get().await?.deref_mut())
        .await?;
        if res.rows_affected() > 0 {
            if let Ok(Some(account)) = self.get_account_by_username(username).await {
                if let Err(err) = sqlx::query(
                    "delete from revoked_token where account_id = ? and token_version < ?",
                )
                .bind(&account.id)
                .bind(account.token_version)
                .execute(self.pool.get().await?.deref_mut())
                .await
                {
                    log::warn!("Failed to prune revoked tokens for {}: {}", account.id, err);
                }
            }
        }
        Ok(res.rows_affected() > 0)
    }

    pub async fn change_account_password(
        &self,
        account_id: &str,
        token_version: i64,
        password_hash: &str,
    ) -> ResultType<bool> {
        let res = sqlx::query(
            "update account set password_hash = ?, token_version = token_version + 1, updated_at = current_timestamp where id = ? and token_version = ?",
        )
        .bind(password_hash)
        .bind(account_id)
        .bind(token_version)
        .execute(self.pool.get().await?.deref_mut())
        .await?;
        if res.rows_affected() == 1 {
            if let Err(err) = sqlx::query(
                "delete from revoked_token where account_id = ? and token_version <= ?",
            )
            .bind(account_id)
            .bind(token_version)
            .execute(self.pool.get().await?.deref_mut())
            .await
            {
                log::warn!("Failed to prune revoked tokens for {}: {}", account_id, err);
            }
        }
        Ok(res.rows_affected() == 1)
    }

    pub async fn delete_account_by_username(&self, username: &str) -> ResultType<bool> {
        let Some(account) = self.get_account_by_username(username).await? else {
            return Ok(false);
        };
        let _ = sqlx::query("delete from account_device where account_id = ?")
            .bind(&account.id)
            .execute(self.pool.get().await?.deref_mut())
            .await?;
        let _ = sqlx::query("delete from account_keymap where account_id = ?")
            .bind(&account.id)
            .execute(self.pool.get().await?.deref_mut())
            .await?;
        let _ = sqlx::query("delete from revoked_token where account_id = ?")
            .bind(&account.id)
            .execute(self.pool.get().await?.deref_mut())
            .await?;
        let res = sqlx::query("delete from account where id = ?")
            .bind(&account.id)
            .execute(self.pool.get().await?.deref_mut())
            .await?;
        Ok(res.rows_affected() > 0)
    }

    pub async fn upsert_account_device(
        &self,
        account_id: &str,
        peer_id: &str,
        device_name: &str,
        platform: &str,
        hostname: &str,
        device_username: &str,
        allow_same_account_passwordless: Option<bool>,
    ) -> ResultType<()> {
        let insert_allow: i64 = if allow_same_account_passwordless == Some(true) {
            1
        } else {
            0
        };
        let update_allow: i64 = match allow_same_account_passwordless {
            Some(true) => 1,
            Some(false) => 0,
            None => -1,
        };
        sqlx::query(
            "insert into account_device(account_id, peer_id, device_name, platform, hostname, device_username, allow_same_account_passwordless, updated_at)
             values(?, ?, ?, ?, ?, ?, ?, current_timestamp)
             on conflict(account_id, peer_id) do update set
                device_name = case when account_device.custom_name = 1 then account_device.device_name when excluded.device_name != '' then excluded.device_name else account_device.device_name end,
                platform = case when excluded.platform != '' then excluded.platform else account_device.platform end,
                hostname = case when excluded.hostname != '' then excluded.hostname else account_device.hostname end,
                device_username = case when excluded.device_username != '' then excluded.device_username else account_device.device_username end,
                allow_same_account_passwordless = case when ? >= 0 then ? else account_device.allow_same_account_passwordless end,
                updated_at = current_timestamp",
        )
        .bind(account_id)
        .bind(peer_id)
        .bind(device_name)
        .bind(platform)
        .bind(hostname)
        .bind(device_username)
        .bind(insert_allow)
        .bind(update_allow)
        .bind(update_allow)
        .execute(self.pool.get().await?.deref_mut())
        .await?;
        Ok(())
    }

    pub async fn get_account_device(
        &self,
        account_id: &str,
        peer_id: &str,
    ) -> ResultType<Option<AccountDeviceRecord>> {
        let row = sqlx::query_as::<_, AccountDeviceRecord>(
            "select peer_id, device_name, platform, hostname, device_username,
                    allow_same_account_passwordless, cast(updated_at as text) as updated_at
             from account_device
             where account_id = ? and (peer_id = ? or substr(peer_id, 1, length(?) + 1) = ? || '@')
             order by case when peer_id = ? then 0 else 1 end, updated_at desc
             limit 1",
        )
        .bind(account_id)
        .bind(peer_id)
        .bind(peer_id)
        .bind(peer_id)
        .bind(peer_id)
        .fetch_optional(self.pool.get().await?.deref_mut())
        .await?;
        Ok(row)
    }

    pub async fn set_account_device_alias(
        &self,
        account_id: &str,
        peer_id: &str,
        alias: &str,
        platform: &str,
        hostname: &str,
        device_username: &str,
    ) -> ResultType<()> {
        let alias = alias.trim();
        let custom_name: i64 = if alias.is_empty() { 0 } else { 1 };
        let insert_name = if alias.is_empty() { hostname.trim() } else { alias };
        sqlx::query(
            "insert into account_device(account_id, peer_id, device_name, custom_name, platform, hostname, device_username, updated_at)
             values(?, ?, ?, ?, ?, ?, ?, current_timestamp)
             on conflict(account_id, peer_id) do update set
                device_name = case when excluded.custom_name = 1 then excluded.device_name when excluded.hostname != '' then excluded.hostname else account_device.hostname end,
                custom_name = excluded.custom_name,
                platform = case when excluded.platform != '' then excluded.platform else account_device.platform end,
                hostname = case when excluded.hostname != '' then excluded.hostname else account_device.hostname end,
                device_username = case when excluded.device_username != '' then excluded.device_username else account_device.device_username end,
                updated_at = current_timestamp",
        )
        .bind(account_id)
        .bind(peer_id)
        .bind(insert_name)
        .bind(custom_name)
        .bind(platform.trim())
        .bind(hostname.trim())
        .bind(device_username.trim())
        .execute(self.pool.get().await?.deref_mut())
        .await?;
        Ok(())
    }

    pub async fn rename_account_device(
        &self,
        account_id: &str,
        peer_id: &str,
        device_name: &str,
    ) -> ResultType<bool> {
        let device_name = device_name.trim();
        let custom_name: i64 = if device_name.is_empty() { 0 } else { 1 };
        let res = sqlx::query(
            "insert into account_device(account_id, peer_id, device_name, custom_name)
             values(?, ?, ?, ?)
             on conflict(account_id, peer_id) do update set
                device_name = case when excluded.custom_name = 1 then excluded.device_name else account_device.hostname end,
                custom_name = excluded.custom_name,
                updated_at = current_timestamp",
        )
        .bind(account_id)
        .bind(peer_id)
        .bind(device_name)
        .bind(custom_name)
        .execute(self.pool.get().await?.deref_mut())
        .await?;
        sqlx::query(
            "update account_device set
                device_name = case when ? = 1 then ? else hostname end,
                custom_name = ?,
                updated_at = current_timestamp
             where account_id = ? and substr(peer_id, 1, length(?) + 1) = ? || '@'",
        )
        .bind(custom_name)
        .bind(device_name)
        .bind(custom_name)
        .bind(account_id)
        .bind(peer_id)
        .bind(peer_id)
        .execute(self.pool.get().await?.deref_mut())
        .await?;
        Ok(res.rows_affected() > 0)
    }

    pub async fn delete_account_device(&self, account_id: &str, peer_id: &str) -> ResultType<bool> {
        let res = sqlx::query(
            "delete from account_device where account_id = ? and (peer_id = ? or substr(peer_id, 1, length(?) + 1) = ? || '@')",
        )
        .bind(account_id)
        .bind(peer_id)
        .bind(peer_id)
        .bind(peer_id)
        .execute(self.pool.get().await?.deref_mut())
        .await?;
        Ok(res.rows_affected() > 0)
    }

    pub async fn disable_same_account_passwordless(&self, account_id: &str, peer_id: &str) -> ResultType<()> {
        sqlx::query(
            "update account_device set allow_same_account_passwordless = 0, updated_at = current_timestamp
             where account_id = ? and (peer_id = ? or substr(peer_id, 1, length(?) + 1) = ? || '@')",
        )
        .bind(account_id)
        .bind(peer_id)
        .bind(peer_id)
        .bind(peer_id)
        .execute(self.pool.get().await?.deref_mut())
        .await?;
        Ok(())
    }

    pub async fn list_account_devices(&self, account_id: &str) -> ResultType<Vec<AccountDeviceRecord>> {
        let rows = sqlx::query_as::<_, AccountDeviceRecord>(
            "select peer_id, device_name, platform, hostname, device_username,
                    allow_same_account_passwordless, cast(updated_at as text) as updated_at
             from account_device where account_id = ? order by updated_at desc, peer_id asc",
        )
        .bind(account_id)
        .fetch_all(self.pool.get().await?.deref_mut())
        .await?;
        Ok(rows)
    }

    pub async fn get_account_keymap(
        &self,
        account_id: &str,
    ) -> ResultType<Option<AccountKeymapRecord>> {
        let row = sqlx::query_as::<_, AccountKeymapRecord>(
            "select plans_json, selections_json, cast(updated_at as text) as updated_at
             from account_keymap where account_id = ?",
        )
        .bind(account_id)
        .fetch_optional(self.pool.get().await?.deref_mut())
        .await?;
        Ok(row)
    }

    pub async fn upsert_account_keymap(
        &self,
        account_id: &str,
        plans_json: &str,
        selections_json: &str,
    ) -> ResultType<()> {
        sqlx::query(
            "insert into account_keymap(account_id, plans_json, selections_json, updated_at)
             values(?, ?, ?, current_timestamp)
             on conflict(account_id) do update set
                plans_json = excluded.plans_json,
                selections_json = excluded.selections_json,
                updated_at = current_timestamp",
        )
        .bind(account_id)
        .bind(plans_json)
        .bind(selections_json)
        .execute(self.pool.get().await?.deref_mut())
        .await?;
        Ok(())
    }

    pub async fn get_server_config(&self, key: &str) -> ResultType<Option<String>> {
        let value = sqlx::query_scalar::<_, String>(
            "select value from server_config where key = ?",
        )
        .bind(key)
        .fetch_optional(self.pool.get().await?.deref_mut())
        .await?;
        Ok(value)
    }

    pub async fn set_server_config_if_absent(&self, key: &str, value: &str) -> ResultType<String> {
        sqlx::query(
            "insert into server_config(key, value, updated_at) values(?, ?, current_timestamp)
             on conflict(key) do update set
                value = case when trim(server_config.value) = '' then excluded.value else server_config.value end,
                updated_at = case when trim(server_config.value) = '' then current_timestamp else server_config.updated_at end",
        )
        .bind(key)
        .bind(value)
        .execute(self.pool.get().await?.deref_mut())
        .await?;
        let stored = self.get_server_config(key).await?;
        let resolved = stored
            .map(|v| v.trim().to_owned())
            .filter(|v| !v.is_empty())
            .unwrap_or_else(|| value.to_owned());
        Ok(resolved)
    }

    pub async fn revoke_token(
        &self,
        jti: &str,
        account_id: &str,
        token_version: i64,
    ) -> ResultType<()> {
        sqlx::query(
            "insert or ignore into revoked_token(jti, account_id, token_version, revoked_at)
             values(?, ?, ?, current_timestamp)",
        )
        .bind(jti)
        .bind(account_id)
        .bind(token_version)
        .execute(self.pool.get().await?.deref_mut())
        .await?;
        Ok(())
    }

    pub async fn is_token_revoked(&self, jti: &str) -> ResultType<bool> {
        let row = sqlx::query_scalar::<_, i64>(
            "select 1 from revoked_token where jti = ?",
        )
        .bind(jti)
        .fetch_optional(self.pool.get().await?.deref_mut())
        .await?;
        Ok(row.is_some())
    }

    pub async fn prune_consumed_tickets(&self, cutoff_ts: i64) -> ResultType<()> {
        sqlx::query("delete from consumed_tickets where exp_ts < ?")
            .bind(cutoff_ts)
            .execute(self.pool.get().await?.deref_mut())
            .await?;
        Ok(())
    }

    pub async fn is_ticket_consumed(&self, jti: &str, cutoff_ts: i64) -> ResultType<bool> {
        let row = sqlx::query_scalar::<_, i64>(
            "select 1 from consumed_tickets where jti = ? and exp_ts >= ?",
        )
        .bind(jti)
        .bind(cutoff_ts)
        .fetch_optional(self.pool.get().await?.deref_mut())
        .await?;
        Ok(row.is_some())
    }

    pub async fn record_consumed_ticket(&self, jti: &str, exp_ts: i64, cutoff_ts: i64) -> ResultType<bool> {
        self.prune_consumed_tickets(cutoff_ts).await?;
        let res = sqlx::query("insert or ignore into consumed_tickets(jti, exp_ts) values(?, ?)")
            .bind(jti)
            .bind(exp_ts)
            .execute(self.pool.get().await?.deref_mut())
            .await?;
        Ok(res.rows_affected() == 1)
    }
}

#[cfg(test)]
mod tests {
    use hbb_common::tokio;
    #[tokio::test]
    async fn password_change_invalidates_tokens_and_rejects_stale_updates() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("password.sqlite3");
        let db = super::Database::new(path.to_str().unwrap()).await.unwrap();
        let account = db.create_account("alice", "old-hash", "Alice").await.unwrap();
        let other = db.create_account("bob", "bob-hash", "Bob").await.unwrap();
        assert!(db.change_account_password(&account.id, account.token_version, "new-hash").await.unwrap());
        assert!(!db.change_account_password(&account.id, account.token_version, "stale-hash").await.unwrap());
        let updated = db.get_account_by_id(&account.id).await.unwrap().unwrap();
        assert_eq!(updated.password_hash, "new-hash");
        assert_eq!(updated.token_version, account.token_version + 1);
        assert_eq!(db.get_account_by_id(&other.id).await.unwrap().unwrap().password_hash, "bob-hash");
        drop(db);
        let db = super::Database::new(path.to_str().unwrap()).await.unwrap();
        assert_eq!(db.get_account_by_id(&account.id).await.unwrap().unwrap().token_version, updated.token_version);
    }

    #[tokio::test]
    async fn server_config_and_revoked_tokens_persist_across_reopen() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("config-revoked.sqlite3");
        let url = path.to_str().unwrap();
        let db = super::Database::new(url).await.unwrap();
        let alice = db.create_account("alice", "hash-a", "Alice").await.unwrap();
        let bob = db.create_account("bob", "hash-b", "Bob").await.unwrap();

        assert_eq!(db.get_server_config("api_jwt_secret").await.unwrap(), None);
        assert_eq!(
            db.set_server_config_if_absent("api_jwt_secret", "first-secret").await.unwrap(),
            "first-secret"
        );
        assert_eq!(
            db.set_server_config_if_absent("api_jwt_secret", "second-secret").await.unwrap(),
            "first-secret"
        );

        db.revoke_token("jti-alice-v1", &alice.id, alice.token_version).await.unwrap();
        db.revoke_token("jti-alice-v2", &alice.id, alice.token_version + 1).await.unwrap();
        db.revoke_token("jti-bob-v1", &bob.id, bob.token_version).await.unwrap();
        assert!(db.is_token_revoked("jti-alice-v1").await.unwrap());
        assert!(!db.is_token_revoked("jti-missing").await.unwrap());

        drop(db);
        let db = super::Database::new(url).await.unwrap();
        assert_eq!(
            db.get_server_config("api_jwt_secret").await.unwrap().as_deref(),
            Some("first-secret")
        );
        assert!(db.is_token_revoked("jti-alice-v1").await.unwrap());
        assert!(db.is_token_revoked("jti-alice-v2").await.unwrap());
        assert!(db.is_token_revoked("jti-bob-v1").await.unwrap());

        // Password change prunes only <= old token_version for alice.
        assert!(db.change_account_password(&alice.id, alice.token_version, "hash-a2").await.unwrap());
        assert!(!db.is_token_revoked("jti-alice-v1").await.unwrap());
        assert!(db.is_token_revoked("jti-alice-v2").await.unwrap());
        assert!(db.is_token_revoked("jti-bob-v1").await.unwrap());

        // CLI password update prunes remaining < new token_version for alice.
        assert!(db.update_account_password("alice", "hash-a3").await.unwrap());
        assert!(!db.is_token_revoked("jti-alice-v2").await.unwrap());
        assert!(db.is_token_revoked("jti-bob-v1").await.unwrap());

        // Account deletion removes bob's revoked tokens too.
        assert!(db.delete_account_by_username("bob").await.unwrap());
        assert!(!db.is_token_revoked("jti-bob-v1").await.unwrap());
    }

    #[tokio::test]
    async fn account_device_remarks_survive_sync_and_restart() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("account.sqlite3");
        let url = path.to_str().unwrap();
        let db = super::Database::new(url).await.unwrap();
        db.upsert_account_device("account", "123456789", "host", "Windows", "host", "", Some(true))
            .await.unwrap();
        assert!(db.rename_account_device("account", "123456789", "Office PC").await.unwrap());
        drop(db);
        let db = super::Database::new(url).await.unwrap();
        db.upsert_account_device("account", "123456789", "new-host", "Linux", "new-host", "user", None)
            .await.unwrap();
        let device = db.get_account_device("account", "123456789").await.unwrap().unwrap();
        assert_eq!(device.device_name, "Office PC");
        assert_eq!(device.hostname, "new-host");
        assert_eq!(device.platform, "Linux");
        assert!(device.allow_same_account_passwordless);
        assert!(db.get_account_device("other-account", "123456789").await.unwrap().is_none());

        db.rename_account_device("account", "123456789", "").await.unwrap();
        // Empty rename clears custom_name and backfills device_name with current hostname.
        assert_eq!(db.get_account_device("account", "123456789").await.unwrap().unwrap().device_name, "new-host");
        db.upsert_account_device("account", "123456789", "host", "", "host", "", None)
            .await.unwrap();
        assert_eq!(db.get_account_device("account", "123456789").await.unwrap().unwrap().device_name, "host");
        assert!(db.rename_account_device("account", "987654321", "New device").await.unwrap());
        let inserted = db.get_account_device("account", "987654321").await.unwrap().unwrap();
        assert_eq!(inserted.device_name, "New device");
        assert!(!inserted.allow_same_account_passwordless);
    }

    #[tokio::test]
    async fn account_device_address_book_alias_and_legacy_suffixes() {
        use std::ops::DerefMut;
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("ab-alias.sqlite3");
        let url = path.to_str().unwrap();
        let db = super::Database::new(url).await.unwrap();
        db.upsert_account_device("account", "123456789", "host", "Windows", "host", "u", None)
            .await.unwrap();
        db.rename_account_device("account", "123456789", "Custom").await.unwrap();

        // Address book explicit alias overrides custom_name and survives auto-sync.
        db.set_account_device_alias("account", "123456789", "AB Name", "Linux", "host2", "u2")
            .await.unwrap();
        db.upsert_account_device("account", "123456789", "host3", "", "host3", "", None)
            .await.unwrap();
        let rec = db.get_account_device("account", "123456789").await.unwrap().unwrap();
        assert_eq!(rec.device_name, "AB Name");
        assert_eq!(rec.hostname, "host3");

        // Empty alias clears custom_name so later sync refreshes the name again.
        db.set_account_device_alias("account", "123456789", "  ", "", "host3", "")
            .await.unwrap();
        db.upsert_account_device("account", "123456789", "synced-name", "", "", "", None)
            .await.unwrap();
        let rec = db.get_account_device("account", "123456789").await.unwrap().unwrap();
        assert_eq!(rec.device_name, "synced-name");

        // Legacy rows with `@server` suffix are matched, renamed and deleted by pure id.
        sqlx::query("insert into account_device(account_id, peer_id, device_name, hostname, allow_same_account_passwordless) values('account', '555666777@relay', 'Old', 'h', 1)")
            .execute(db.pool.get().await.unwrap().deref_mut())
            .await.unwrap();
        let found = db.get_account_device("account", "555666777").await.unwrap().unwrap();
        assert_eq!(found.peer_id, "555666777@relay");
        assert!(found.allow_same_account_passwordless);
        assert!(db.rename_account_device("account", "555666777", "NewAlias").await.unwrap());
        assert!(db.get_account_device("account", "555666777").await.unwrap().unwrap().device_name == "NewAlias");
        db.disable_same_account_passwordless("account", "555666777").await.unwrap();
        assert!(!db.get_account_device("account", "555666777").await.unwrap().unwrap().allow_same_account_passwordless);
        assert!(db.delete_account_device("account", "555666777").await.unwrap());
        assert!(db.get_account_device("account", "555666777").await.unwrap().is_none());
        let remaining = db.list_account_devices("account").await.unwrap();
        assert!(remaining.iter().all(|r| !r.peer_id.starts_with("555666777")));
    }

    #[tokio::test]
    async fn consumed_tickets_persist_and_prune_across_reopen() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("consumed.sqlite3");
        let url = path.to_str().unwrap();
        let db = super::Database::new(url).await.unwrap();
        let now = chrono::Utc::now().timestamp();
        assert!(db.record_consumed_ticket("jti-1", now + 60, now).await.unwrap());
        assert!(!db.record_consumed_ticket("jti-1", now + 60, now).await.unwrap());
        assert!(db.is_ticket_consumed("jti-1", now).await.unwrap());
        assert!(!db.is_ticket_consumed("jti-1", now + 120).await.unwrap());
        assert!(db.record_consumed_ticket("jti-old", now - 100, now).await.unwrap());
        assert!(!db.is_ticket_consumed("jti-old", now).await.unwrap());
        drop(db);

        let db = super::Database::new(url).await.unwrap();
        assert!(db.is_ticket_consumed("jti-1", now).await.unwrap());
        assert!(!db.is_ticket_consumed("jti-old", now).await.unwrap());
        db.prune_consumed_tickets(now + 3600).await.unwrap();
        assert!(!db.is_ticket_consumed("jti-1", now).await.unwrap());
    }

    #[tokio::test]
    async fn legacy_tables_without_passwordless_and_token_version_migrate() {
        use sqlx::{Connection, Executor};
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("legacy-cols.sqlite3");
        let url = path.to_str().unwrap();
        std::fs::File::create(&path).unwrap();
        let mut connection = sqlx::SqliteConnection::connect(url).await.unwrap();
        connection.execute(
            "create table account (
                id varchar(64) primary key not null, username varchar(64) not null unique,
                password_hash varchar(255) not null, display_name varchar(128) not null default '',
                created_at datetime not null default(current_timestamp), updated_at datetime not null default(current_timestamp));
             insert into account(id, username, password_hash, display_name) values('acc-1', 'alice', 'hash', 'Alice');
             create table account_device (
                account_id varchar(64) not null, peer_id varchar(255) not null,
                device_name varchar(255) not null default '', platform varchar(64) not null default '',
                hostname varchar(255) not null default '', device_username varchar(255) not null default '',
                updated_at datetime not null default(current_timestamp), primary key(account_id, peer_id));
             insert into account_device(account_id, peer_id, device_name, hostname) values('acc-1', '123456789', 'host', 'host');",
        ).await.unwrap();
        connection.close().await.unwrap();

        let db = super::Database::new(url).await.unwrap();
        let acc = db.get_account_by_username("alice").await.unwrap().unwrap();
        assert_eq!(acc.token_version, 1);
        assert!(db.change_account_password(&acc.id, acc.token_version, "hash2").await.unwrap());
        assert!(!db.get_account_device("acc-1", "123456789").await.unwrap().unwrap().allow_same_account_passwordless);
        db.disable_same_account_passwordless("acc-1", "123456789").await.unwrap();
    }

    #[tokio::test]
    async fn account_device_remarks_migrate_from_existing_database() {
        use sqlx::{Connection, Executor};
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("legacy.sqlite3");
        std::fs::File::create(&path).unwrap();
        let url = path.to_str().unwrap();
        let mut connection = sqlx::SqliteConnection::connect(url).await.unwrap();
        connection.execute("create table account_device (
            account_id text not null, peer_id text not null, device_name text not null default '',
            platform text not null default '', hostname text not null default '',
            device_username text not null default '', updated_at datetime default current_timestamp,
            primary key(account_id, peer_id));
            insert into account_device(account_id, peer_id, device_name, hostname)
            values('account', '123456789', 'Office PC', 'host'),
                  ('account', '987654321', 'host', 'host');").await.unwrap();
        connection.close().await.unwrap();
        let db = super::Database::new(url).await.unwrap();
        for id in ["123456789", "987654321"] {
            db.upsert_account_device("account", id, "new-host", "", "new-host", "", None)
                .await.unwrap();
        }
        assert_eq!(db.get_account_device("account", "123456789").await.unwrap().unwrap().device_name, "Office PC");
        assert_eq!(db.get_account_device("account", "987654321").await.unwrap().unwrap().device_name, "new-host");
    }

    #[test]
    fn test_insert() {
        insert();
    }

    #[tokio::main(flavor = "multi_thread")]
    async fn insert() {
        let db = super::Database::new("test.sqlite3").await.unwrap();
        let mut jobs = vec![];
        for i in 0..10000 {
            let cloned = db.clone();
            let id = i.to_string();
            let a = tokio::spawn(async move {
                let empty_vec = Vec::new();
                cloned
                    .insert_peer(&id, &empty_vec, &empty_vec, "")
                    .await
                    .unwrap();
            });
            jobs.push(a);
        }
        for i in 0..10000 {
            let cloned = db.clone();
            let id = i.to_string();
            let a = tokio::spawn(async move {
                cloned.get_peer(&id).await.unwrap();
            });
            jobs.push(a);
        }
        hbb_common::futures::future::join_all(jobs).await;
    }
}
