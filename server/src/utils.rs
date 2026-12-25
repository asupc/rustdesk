use dns_lookup::{lookup_addr, lookup_host};
use hbb_common::{bail, ResultType};
use sodiumoxide::crypto::sign;
use std::{
    env,
    net::{IpAddr, TcpStream},
    process, str,
};

fn print_help() {
    println!(
        "Usage:
    rustdesk-utils [command]\n
Available Commands:
    genkeypair                                   Generate a new keypair
    validatekeypair [public key] [secret key]    Validate an existing keypair
    doctor [rustdesk-server]                     Check for server connection problems
    account add <username> <password> [name]     Create an account on the server
    account list                                 List all server accounts
    account passwd <username> <new_password>     Reset an account password
    account delete <username>                    Delete an account and its synced devices"
    );
    process::exit(0x0001);
}

fn error_then_help(msg: &str) {
    println!("ERROR: {msg}\n");
    print_help();
}

fn gen_keypair() {
    let (pk, sk) = sign::gen_keypair();
    let public_key = base64::encode(pk);
    let secret_key = base64::encode(sk);
    println!("Public Key:  {public_key}");
    println!("Secret Key:  {secret_key}");
}

fn validate_keypair(pk: &str, sk: &str) -> ResultType<()> {
    let sk1 = base64::decode(sk);
    if sk1.is_err() {
        bail!("Invalid secret key");
    }
    let sk1 = sk1.unwrap();

    let secret_key = sign::SecretKey::from_slice(sk1.as_slice());
    if secret_key.is_none() {
        bail!("Invalid Secret key");
    }
    let secret_key = secret_key.unwrap();

    let pk1 = base64::decode(pk);
    if pk1.is_err() {
        bail!("Invalid public key");
    }
    let pk1 = pk1.unwrap();

    let public_key = sign::PublicKey::from_slice(pk1.as_slice());
    if public_key.is_none() {
        bail!("Invalid Public key");
    }
    let public_key = public_key.unwrap();

    let random_data_to_test = b"This is meh.";
    let signed_data = sign::sign(random_data_to_test, &secret_key);
    let verified_data = sign::verify(&signed_data, &public_key);
    if verified_data.is_err() {
        bail!("Key pair is INVALID");
    }
    let verified_data = verified_data.unwrap();

    if random_data_to_test != &verified_data[..] {
        bail!("Key pair is INVALID");
    }

    Ok(())
}

fn doctor_tcp(address: std::net::IpAddr, port: &str, desc: &str) {
    let start = std::time::Instant::now();
    let conn = format!("{address}:{port}");
    if let Ok(_stream) = TcpStream::connect(conn.as_str()) {
        let elapsed = std::time::Instant::now().duration_since(start);
        println!(
            "TCP Port {} ({}): OK in {} ms",
            port,
            desc,
            elapsed.as_millis()
        );
    } else {
        println!("TCP Port {port} ({desc}): ERROR");
    }
}

fn doctor_ip(server_ip_address: std::net::IpAddr, server_address: Option<&str>) {
    println!("\nChecking IP address: {server_ip_address}");
    println!("Is IPV4: {}", server_ip_address.is_ipv4());
    println!("Is IPV6: {}", server_ip_address.is_ipv6());

    // reverse dns lookup
    // TODO: (check) doesn't seem to do reverse lookup on OSX...
    let reverse = lookup_addr(&server_ip_address).unwrap();
    if let Some(server_address) = server_address {
        if reverse == server_address {
            println!("Reverse DNS lookup: '{reverse}' MATCHES server address");
        } else {
            println!(
                "Reverse DNS lookup: '{reverse}' DOESN'T MATCH server address '{server_address}'"
            );
        }
    }

    // TODO: ICMP ping?

    // port check TCP (UDP is hard to check)
    doctor_tcp(server_ip_address, "21114", "API");
    doctor_tcp(server_ip_address, "21115", "hbbs extra port for nat test");
    doctor_tcp(server_ip_address, "21116", "hbbs");
    doctor_tcp(server_ip_address, "21117", "hbbr tcp");
    doctor_tcp(server_ip_address, "21118", "hbbs websocket");
    doctor_tcp(server_ip_address, "21119", "hbbr websocket");

    // TODO: key check
}

fn doctor(server_address_unclean: &str) {
    let server_address3 = server_address_unclean.trim();
    let server_address2 = server_address3.to_lowercase();
    let server_address = server_address2.as_str();
    println!("Checking server:  {server_address}\n");
    if let Ok(server_ipaddr) = server_address.parse::<IpAddr>() {
        // user requested an ip address
        doctor_ip(server_ipaddr, None);
    } else {
        // the passed string is not an ip address
        let ips: Vec<std::net::IpAddr> = lookup_host(server_address).unwrap();
        println!("Found {} IP addresses: ", ips.len());

        ips.iter().for_each(|ip| println!(" - {ip}"));

        ips.iter()
            .for_each(|ip| doctor_ip(*ip, Some(server_address)));
    }
}

fn resolve_db_url() -> String {
    env::var("DB_URL")
        .ok()
        .map(|v| v.trim().to_owned())
        .filter(|v| !v.is_empty())
        .unwrap_or_else(|| "./db_v2.sqlite3".to_owned())
}

fn validate_account_credentials(username: &str, password: &str) -> ResultType<()> {
    let username = username.trim();
    if username.len() < 3 || username.len() > 64 {
        bail!("Username length must be between 3 and 64 characters");
    }
    if username.chars().any(|c| c.is_control() || c.is_whitespace()) {
        bail!("Username must not contain whitespace or control characters");
    }
    if password.chars().count() < 6 || password.len() > 72 {
        bail!("Password must be at least 6 characters and at most 72 UTF-8 bytes (bcrypt limit)");
    }
    Ok(())
}

fn handle_account_command(args: &[String]) -> ResultType<()> {
    if args.is_empty() {
        bail!("Missing account subcommand (add | list | passwd | delete)");
    }
    let db_url = resolve_db_url();
    let rt = hbb_common::tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()?;
    let sub = args[0].to_lowercase();
    rt.block_on(async move {
        let db = hbbs::database::Database::new(&db_url).await?;
        match sub.as_str() {
            "add" => {
                if args.len() < 3 {
                    bail!("Usage: rustdesk-utils account add <username> <password> [display_name]");
                }
                let username = args[1].trim();
                let password = args[2].as_str();
                validate_account_credentials(username, password)?;
                if db.get_account_by_username(username).await?.is_some() {
                    bail!("Account '{}' already exists", username);
                }
                let display_name = args
                    .get(3)
                    .map(|s| s.trim())
                    .filter(|s| !s.is_empty())
                    .unwrap_or(username);
                let hash = bcrypt::hash(password, bcrypt::DEFAULT_COST)?;
                let account = db.create_account(username, &hash, display_name).await?;
                println!(
                    "Account created: username={} display_name={} (db={})",
                    account.username, account.display_name, db_url
                );
                Ok(())
            }
            "list" => {
                let accounts = db.list_accounts().await?;
                if accounts.is_empty() {
                    println!("No accounts found in {}", db_url);
                } else {
                    for acc in accounts {
                        println!("{}	{}", acc.username, acc.display_name);
                    }
                }
                Ok(())
            }
            "passwd" => {
                if args.len() < 3 {
                    bail!("Usage: rustdesk-utils account passwd <username> <new_password>");
                }
                let username = args[1].trim();
                let new_password = args[2].as_str();
                validate_account_credentials(username, new_password)?;
                let hash = bcrypt::hash(new_password, bcrypt::DEFAULT_COST)?;
                if db.update_account_password(username, &hash).await? {
                    println!("Password updated for account '{}'", username);
                    Ok(())
                } else {
                    bail!("Account '{}' not found", username);
                }
            }
            "delete" => {
                if args.len() < 2 {
                    bail!("Usage: rustdesk-utils account delete <username>");
                }
                let username = args[1].trim();
                if db.delete_account_by_username(username).await? {
                    println!("Deleted account '{}'", username);
                    Ok(())
                } else {
                    bail!("Account '{}' not found", username);
                }
            }
            _ => bail!("Unknown account subcommand '{}'. Use add | list | passwd | delete", sub),
        }
    })
}

fn main() {
    let args: Vec<_> = env::args().collect();
    if args.len() <= 1 {
        print_help();
    }

    let command = args[1].to_lowercase();
    match command.as_str() {
        "genkeypair" => gen_keypair(),
        "validatekeypair" => {
            if args.len() <= 3 {
                error_then_help("You must supply both the public and the secret key");
            }
            let res = validate_keypair(args[2].as_str(), args[3].as_str());
            if let Err(e) = res {
                println!("{e}");
                process::exit(0x0001);
            }
            println!("Key pair is VALID");
        }
        "doctor" => {
            if args.len() <= 2 {
                error_then_help("You must supply the rustdesk-server address");
            }
            doctor(args[2].as_str());
        }
        "account" => {
            if let Err(e) = handle_account_command(&args[2..]) {
                eprintln!("ERROR: {e}");
                process::exit(0x0001);
            }
        }
        _ => print_help(),
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn account_password_rules_match_api_bcrypt_limits() {
        assert!(super::validate_account_credentials("alice", "123456").is_ok());
        assert!(super::validate_account_credentials("alice", "密码密码密码").is_ok());
        assert!(super::validate_account_credentials("alice", &"a".repeat(72)).is_ok());
        assert!(super::validate_account_credentials("alice", &"a".repeat(73)).is_err());
        assert!(super::validate_account_credentials("alice", &"密".repeat(36)).is_err());
        assert!(super::validate_account_credentials("alice", "12345").is_err());
        assert!(super::validate_account_credentials("alice", "密码1234").is_ok());
    }
}
