use std::collections::HashMap;
use std::sync::Mutex;
use std::time::Instant;

struct LoginAttempt {
    failures: u32,
    locked_until: Option<Instant>,
    last_failure: Instant,
}

static ATTEMPTS: Mutex<Option<HashMap<String, LoginAttempt>>> = Mutex::new(None);

fn get_attempts() -> std::sync::MutexGuard<'static, Option<HashMap<String, LoginAttempt>>> {
    let mut guard = ATTEMPTS.lock().unwrap();
    if guard.is_none() {
        *guard = Some(HashMap::new());
    }
    guard
}

/// Lockout tiers: (failure count threshold, lockout duration in seconds)
const LOCKOUT_TIERS: &[(u32, u64)] = &[
    (3, 300),     // after 3 failures: 5 min lockout
    (6, 3600),    // after 6 failures: 1 hour lockout
    (9, 43200),   // after 9 failures: 12 hour lockout
    (12, 86400),  // after 12 failures: 24 hour lockout
];

/// An entry stops counting towards a lockout once it is neither locked nor recent.
const RETENTION_SECS: u64 = 86400;
/// Prune once the table grows past this, so a distributed guessing attack cannot grow it
/// without bound.
const PRUNE_THRESHOLD: usize = 256;

/// The limiter is keyed by (identifier, client ip) rather than identifier alone. Keying by
/// the account identifier alone let anyone who knew a username lock that user out of their
/// own account indefinitely, at no cost to themselves.
fn key(identifier: &str, ip: &str) -> String {
    format!("{}|{}", identifier.to_lowercase(), ip)
}

/// Drop entries that are neither locked nor recent. Called when the table has grown large
/// enough that unbounded growth would matter.
fn prune(attempts: &mut HashMap<String, LoginAttempt>) {
    let now = Instant::now();
    attempts.retain(|_, entry| {
        let locked = entry.locked_until.is_some_and(|until| now < until);
        let recent = now.duration_since(entry.last_failure).as_secs() < RETENTION_SECS;
        locked || recent
    });
}

/// Check if login is allowed for the given identifier from the given client ip.
/// Returns Ok(()) if allowed, Err((message, remaining_seconds)) if locked out.
pub fn check_login_allowed(identifier: &str, ip: &str) -> Result<(), (String, i64)> {
    let mut guard = get_attempts();
    let attempts = guard.as_mut().unwrap();
    let k = key(identifier, ip);

    if let Some(entry) = attempts.get(&k) {
        if let Some(locked_until) = entry.locked_until {
            if Instant::now() < locked_until {
                let remaining = locked_until.duration_since(Instant::now()).as_secs() as i64;
                return Err((
                    format!("account locked, try again in {} seconds", remaining),
                    remaining,
                ));
            }
        }
    }

    Ok(())
}

/// Record a failed login attempt. Applies lockout if threshold is reached.
pub fn record_failure(identifier: &str, ip: &str) {
    let mut guard = get_attempts();
    let attempts = guard.as_mut().unwrap();
    if attempts.len() > PRUNE_THRESHOLD {
        prune(attempts);
    }
    let k = key(identifier, ip);

    let entry = attempts.entry(k).or_insert(LoginAttempt {
        failures: 0,
        locked_until: None,
        last_failure: Instant::now(),
    });

    entry.failures += 1;
    entry.last_failure = Instant::now();

    // Check if we should apply a lockout
    for &(threshold, duration_secs) in LOCKOUT_TIERS.iter().rev() {
        if entry.failures >= threshold {
            entry.locked_until = Some(Instant::now() + std::time::Duration::from_secs(duration_secs));
            break;
        }
    }
}

/// Clear failed login attempts on successful login.
pub fn clear_failures(identifier: &str, ip: &str) {
    let mut guard = get_attempts();
    let attempts = guard.as_mut().unwrap();
    let k = key(identifier, ip);
    attempts.remove(&k);
}
