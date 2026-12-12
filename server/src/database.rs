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
}

#[derive(Clone, Debug, Default, sqlx::FromRow)]
pub struct AccountDeviceRecord {
    pub peer_id: String,
    pub device_name: String,
    pub platform: String,
    pub hostname: String,
    pub device_username: String,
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
                updated_at datetime not null default(current_timestamp),
                primary key (account_id, peer_id)
            );
            create index if not exists index_account_device_account on account_device (account_id);
        ",
        )
        .execute(self.pool.get().await?.deref_mut())
        .await?;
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
        })
    }

    pub async fn get_account_by_username(&self, username: &str) -> ResultType<Option<AccountRecord>> {
        let row = sqlx::query_as::<_, AccountRecord>(
            "select id, username, password_hash, display_name from account where username = ?",
        )
        .bind(username)
        .fetch_optional(self.pool.get().await?.deref_mut())
        .await?;
        Ok(row)
    }

    pub async fn get_account_by_id(&self, id: &str) -> ResultType<Option<AccountRecord>> {
        let row = sqlx::query_as::<_, AccountRecord>(
            "select id, username, password_hash, display_name from account where id = ?",
        )
        .bind(id)
        .fetch_optional(self.pool.get().await?.deref_mut())
        .await?;
        Ok(row)
    }

    pub async fn upsert_account_device(
        &self,
        account_id: &str,
        peer_id: &str,
        device_name: &str,
        platform: &str,
        hostname: &str,
        device_username: &str,
    ) -> ResultType<()> {
        sqlx::query(
            "insert into account_device(account_id, peer_id, device_name, platform, hostname, device_username, updated_at)
             values(?, ?, ?, ?, ?, ?, current_timestamp)
             on conflict(account_id, peer_id) do update set
                device_name = case when excluded.device_name != '' then excluded.device_name else account_device.device_name end,
                platform = case when excluded.platform != '' then excluded.platform else account_device.platform end,
                hostname = case when excluded.hostname != '' then excluded.hostname else account_device.hostname end,
                device_username = case when excluded.device_username != '' then excluded.device_username else account_device.device_username end,
                updated_at = current_timestamp",
        )
        .bind(account_id)
        .bind(peer_id)
        .bind(device_name)
        .bind(platform)
        .bind(hostname)
        .bind(device_username)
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
        let res = sqlx::query(
            "update account_device set device_name = ?, updated_at = current_timestamp where account_id = ? and peer_id = ?",
        )
        .bind(device_name)
        .bind(account_id)
        .bind(peer_id)
        .execute(self.pool.get().await?.deref_mut())
        .await?;
        Ok(res.rows_affected() > 0)
    }

    pub async fn delete_account_device(&self, account_id: &str, peer_id: &str) -> ResultType<bool> {
        let res = sqlx::query("delete from account_device where account_id = ? and peer_id = ?")
            .bind(account_id)
            .bind(peer_id)
            .execute(self.pool.get().await?.deref_mut())
            .await?;
        Ok(res.rows_affected() > 0)
    }

    pub async fn list_account_devices(&self, account_id: &str) -> ResultType<Vec<AccountDeviceRecord>> {
        let rows = sqlx::query_as::<_, AccountDeviceRecord>(
            "select peer_id, device_name, platform, hostname, device_username, cast(updated_at as text) as updated_at
             from account_device where account_id = ? order by updated_at desc, peer_id asc",
        )
        .bind(account_id)
        .fetch_all(self.pool.get().await?.deref_mut())
        .await?;
        Ok(rows)
    }
}

#[cfg(test)]
mod tests {
    use hbb_common::tokio;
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
