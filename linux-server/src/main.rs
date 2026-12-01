mod account;
mod browser;
mod capture;
mod connections;
mod cursor;
mod desktop_unlock;
mod devices;
mod display;
mod http;
mod keyboard;
mod linux_account;
mod lock_recovery;
mod media;
mod model;
mod mouse;
mod owner;
mod private_control;
mod session;
mod state_paths;
mod tls;

use model::HostInfo;
use std::fs;
use std::io::{Read, Write};
use std::net::TcpListener;
#[cfg(test)]
use std::net::TcpStream;
use std::os::unix::fs::OpenOptionsExt;
#[cfg(test)]
use std::os::unix::fs::PermissionsExt;
use std::path::Path;
use std::path::PathBuf;
use std::process::Command;
#[cfg(test)]
use std::sync::OnceLock;
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

const DEFAULT_BIND: &str = "127.0.0.1:47991";
const CONFIG_DIR: &str = ".config/omaremote";
const TOKEN_FILE: &str = "credential.token";
const CAPTURE_SCALE: f64 = 0.75;
const PAIRING_ATTEMPTS: u8 = 5;

struct PairingState {
    code: String,
    expires: Instant,
    used: bool,
    attempts_left: u8,
}

fn main() -> std::io::Result<()> {
    let arguments: Vec<_> = std::env::args().skip(1).collect();
    if arguments
        .first()
        .is_some_and(|v| v == "--run-media-recorder")
    {
        return media::run_recorder(&arguments[1..]);
    }
    let option = |name: &str| {
        arguments
            .windows(2)
            .find(|pair| pair[0] == name)
            .map(|pair| pair[1].clone())
    };
    private_control::validate_lab(&option("--bind").unwrap_or_else(|| DEFAULT_BIND.into()))?;
    let registry_path = credential_path().with_file_name("devices.json");
    let registry = Arc::new(Mutex::new(devices::Registry::new(registry_path)));
    if arguments.iter().any(|arg| arg == "--prepare-lock-adapter") {
        desktop_unlock::directory(credential_path().parent().unwrap(), true)?;
        println!("ready");
        return Ok(());
    }
    if arguments
        .iter()
        .any(|arg| arg == "--secure-private-auth-adapter")
    {
        desktop_unlock::secure_private_auth_socket(credential_path().parent().unwrap())?;
        println!("ready");
        return Ok(());
    }
    if arguments.iter().any(|arg| arg == "--secure-lock-adapter") {
        desktop_unlock::secure_socket(credential_path().parent().unwrap())?;
        println!("ready");
        return Ok(());
    }
    if arguments.iter().any(|arg| arg == "--benchmark-capture") {
        let capture = capture::LiveCapture::start()?;
        let started = Instant::now();
        let first = capture.frame()?;
        let first_ms = started.elapsed().as_secs_f64() * 1000.0;
        let mut bytes = first.len();
        for _ in 1..120 {
            bytes += capture.frame()?.len();
        }
        println!(
            "capture_frames=120 first_frame_ms={first_ms:.1} elapsed_ms={:.1} bytes={bytes}",
            started.elapsed().as_secs_f64() * 1000.0
        );
        return Ok(());
    }
    if arguments.iter().any(|arg| arg == "--check-session") {
        lock_recovery::check_active()?;
        println!("Desktop session verified");
        return Ok(());
    }
    if arguments.iter().any(|arg| arg == "--auth-broker") {
        return linux_account::run_broker(credential_path().parent().unwrap());
    }
    if arguments.iter().any(|arg| arg == "--pam-check") {
        match linux_account::check_stdin() {
            Ok(()) => return Ok(()),
            Err(error) if error.kind() == std::io::ErrorKind::PermissionDenied => {
                std::process::exit(1)
            }
            Err(_) => std::process::exit(2),
        }
    }
    if let Some(operation) = option("--owner-request") {
        let generation = option("--generation")
            .map(|value| {
                value
                    .parse::<u64>()
                    .map_err(|_| std::io::Error::other("invalid session generation"))
            })
            .transpose()?;
        let response = owner::request_with_generation(
            credential_path().parent().unwrap(),
            &operation,
            option("--device-id").as_deref(),
            generation,
            option("--instance").as_deref(),
        )?;
        println!("{response}");
        return Ok(());
    }
    if arguments.iter().any(|arg| arg == "--list-devices") {
        for (id, name) in registry
            .lock()
            .map_err(|_| std::io::Error::other("registry unavailable"))?
            .list()?
        {
            println!("{id}\t{name}");
        }
        return Ok(());
    }
    if let Some(id) = option("--revoke-device") {
        registry
            .lock()
            .map_err(|_| std::io::Error::other("registry unavailable"))?
            .revoke(&id)?;
        println!("Device revoked");
        return Ok(());
    }
    let marker = credential_path().with_file_name("active-session");
    let _host_lock = lock_recovery::acquire(marker.parent().unwrap())?;
    let startup_recovery = lock_recovery::secure_pending(&marker, false)
        .and_then(|()| display::recover(marker.parent().unwrap()))
        .and_then(|()| lock_recovery::finish_pending(&marker));
    if let Err(error) = startup_recovery {
        eprintln!("startup recovery requires attention; host remains unavailable: {error}");
        // The service must not restart into another physical-lock cycle.
        // All journals remain intact; no listener or remote lease is opened.
        std::process::exit(78);
    }
    if arguments.iter().any(|arg| arg == "--recover-lock") {
        return Ok(());
    }
    let tls_config =
        match (option("--tls-cert"), option("--tls-key")) {
            (Some(cert), Some(key)) => Some(tls::load(Path::new(&cert), Path::new(&key))?),
            (None, None) if arguments.iter().any(|arg| arg == "--insecure-dev-http") => None,
            _ => return Err(std::io::Error::other(
                "TLS certificate and key required; plaintext testing requires --insecure-dev-http",
            )),
        };
    let bind = std::env::args()
        .skip(1)
        .collect::<Vec<_>>()
        .windows(2)
        .find(|pair| pair[0] == "--bind")
        .map(|pair| pair[1].clone())
        .unwrap_or_else(|| DEFAULT_BIND.to_string());

    validate_development_transport(&bind, tls_config.is_some())?;
    let listener = TcpListener::bind(&bind)?;
    let bound_address = listener.local_addr()?;
    let token = load_or_create_token()?;
    let pairing = Arc::new(Mutex::new(PairingState {
        code: pairing_code()?,
        expires: Instant::now(),
        used: true,
        attempts_left: PAIRING_ATTEMPTS,
    }));
    let fingerprint = option("--tls-cert")
        .map(|cert| tls::fingerprint(Path::new(&cert)))
        .transpose()?;
    let mut initial_session = session::Session::default();
    initial_session.media_bind = Some(bound_address);
    let activity = Arc::new(Mutex::new(initial_session));
    let _owner_server = owner::start(
        marker.parent().unwrap(),
        Arc::clone(&pairing),
        fingerprint
            .as_ref()
            .map(|value| value.replace(':', "").to_ascii_lowercase()),
        Arc::clone(&registry),
        Arc::clone(&activity),
    )?;
    if !arguments.iter().any(|arg| arg == "--no-notification") {
        show_ready_notification();
    }
    let watchdog_activity = Arc::clone(&activity);
    let watchdog_registry = Arc::clone(&registry);
    thread::spawn(move || loop {
        thread::sleep(Duration::from_millis(200));
        if let Ok(mut state) = watchdog_activity.lock() {
            state.expire(Instant::now());
            let revoked = state.media_owner().is_some_and(|owner| {
                !watchdog_registry
                    .lock()
                    .map(|r| r.authorized(owner))
                    .unwrap_or(false)
            });
            if revoked {
                state.close();
            } else if state.media_unhealthy() {
                state.interrupt();
            }
            if state.lock_retry_ready(Instant::now()) {
                match lock_session(&mut state) {
                    Ok(()) => {
                        state.acknowledge_lock();
                        state.clear_diagnostic();
                    }
                    Err(error) => {
                        state.record_diagnostic("recovery", "display_recovery_required");
                        state.lock_retry_failed(Instant::now());
                        eprintln!("session recovery failed; retry is delayed: {error}");
                    }
                }
            }
        }
    });
    eprintln!("omaremote-host listening on {bound_address}");

    let workers = connections::WorkerLimit::new(32);
    for stream in listener.incoming() {
        match stream {
            Ok(stream) => {
                let Some(permit) = workers.acquire() else {
                    continue;
                };
                let request_budget = connections::RequestBudget::new(Duration::from_secs(10));
                let connection_token = token.clone();
                let connection_activity = Arc::clone(&activity);
                let connection_pairing = Arc::clone(&pairing);
                let connection_tls = tls_config.clone();
                let connection_registry = Arc::clone(&registry);
                if let Err(error) = thread::Builder::new()
                    .name("omaremote-request".into())
                    .spawn(move || {
                        let _permit = permit;
                        let result = (|| -> std::io::Result<()> {
                            connections::configure_interactive(&stream)?;
                            let mut stream = request_budget.wrap(stream);
                            if let Some(config) = connection_tls {
                                let server = rustls::ServerConnection::new(config)
                                    .map_err(std::io::Error::other)?;
                                let mut secured = rustls::StreamOwned::new(server, stream);
                                handle(
                                    &mut secured,
                                    &connection_token,
                                    &connection_activity,
                                    &connection_pairing,
                                    Some(&connection_registry),
                                    Some(&request_budget),
                                )
                            } else {
                                handle(
                                    &mut stream,
                                    &connection_token,
                                    &connection_activity,
                                    &connection_pairing,
                                    Some(&connection_registry),
                                    Some(&request_budget),
                                )
                            }
                        })();
                        if let Err(error) = result {
                            eprintln!("request failed: {error}");
                        }
                    })
                {
                    eprintln!("request worker unavailable: {error}");
                }
            }
            Err(error) => eprintln!("accept failed: {error}"),
        }
    }
    Ok(())
}

fn handle(
    stream: &mut (impl Read + Write),
    token: &str,
    activity: &Arc<Mutex<session::Session>>,
    pairing: &Arc<Mutex<PairingState>>,
    registry: Option<&Arc<Mutex<devices::Registry>>>,
    request_budget: Option<&connections::RequestBudget>,
) -> std::io::Result<()> {
    // Only successful authenticated session controls may persist. Each request
    // revalidates the registry and lease, with fresh bounded parsing time.
    for index in 0..4096 {
        if index > 0 {
            if let Some(budget) = request_budget {
                budget.restart(Duration::from_secs(5))?;
            }
        }
        if !handle_once(
            stream,
            token,
            activity,
            pairing,
            registry,
            request_budget,
            index < 4095,
        )? {
            break;
        }
    }
    Ok(())
}

fn handle_once(
    stream: &mut (impl Read + Write),
    token: &str,
    activity: &Arc<Mutex<session::Session>>,
    pairing: &Arc<Mutex<PairingState>>,
    registry: Option<&Arc<Mutex<devices::Registry>>>,
    request_budget: Option<&connections::RequestBudget>,
    may_persist: bool,
) -> std::io::Result<bool> {
    let request = match http::read_request(stream) {
        Ok(request) => request,
        Err(_) => {
            stream.write_all(
                b"HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
            )?;
            return Ok(false);
        }
    };
    let request_body = request.body.as_str();
    if let Some(budget) = request_budget {
        budget.complete();
    }
    let is_post = request.method == "POST";
    let path = request.path.as_str();
    if request.method != "POST"
        && matches!(
            path,
            "/input"
                | "/session/close"
                | "/session/heartbeat"
                | "/session/visibility"
                | "/register"
                | "/login"
                | "/media/start"
                | "/media/prepare"
                | "/media/cancel"
                | "/media/signal"
        )
    {
        stream.write_all(b"HTTP/1.1 405 Method Not Allowed\r\nAllow: POST\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")?;
        return Ok(false);
    }
    let supplied_token = request
        .authorization
        .as_deref()
        .and_then(|value| value.strip_prefix("Bearer "))
        .unwrap_or("");
    let authenticated = match registry {
        Some(registry) => registry
            .lock()
            .map(|registry| registry.authorized(supplied_token))
            .unwrap_or(false),
        None => supplied_token == token, // isolated protocol tests only
    };

    if path == "/stream" && authenticated {
        if private_control::enabled()
            || activity
                .lock()
                .map_err(|_| std::io::Error::other("session unavailable"))?
                .display_resource
                .is_some()
        {
            let body = b"{\"error\":\"managed_requires_webrtc\"}";
            stream.write_all(format!("HTTP/1.1 409 Conflict\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",body.len()).as_bytes())?;
            stream.write_all(body)?;
            return Ok(false);
        }
        if registry.is_some() && request.protocol.as_deref() != Some("2") {
            stream.write_all(
                b"HTTP/1.1 426 Upgrade Required\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
            )?;
            return Ok(false);
        }
        return stream_frames(
            stream,
            activity,
            registry,
            supplied_token,
            request.session.as_deref(),
        )
        .map(|()| false);
    }
    // Validate ownership and execute each control operation under the same
    // session lock. Concurrent requests cannot interleave modifiers or inject
    // input after a close/replacement passed its state check.
    let mut control_state = if authenticated
        && registry.is_some()
        && matches!(
            path,
            "/input" | "/clipboard" | "/session/close" | "/media/events" | "/media/signal"
        ) {
        Some(
            activity
                .lock()
                .map_err(|_| std::io::Error::other("session unavailable"))?,
        )
    } else {
        None
    };
    if path == "/login" && is_post {
        eprintln!("linux_login_request");
    }
    if path == "/media/start" && authenticated {
        eprintln!("media_start_request");
    }
    if path == "/session/close" && authenticated {
        // Fixed marker counts all authenticated close requests, including rejected
        // leases, without exposing tokens, addresses or session identifiers.
        eprintln!("session_close_request");
    }
    if let Some(state) = control_state.as_mut() {
        state.expire_background(Instant::now());
        if state
            .private_control
            .as_ref()
            .is_some_and(|control| !control.healthy())
        {
            state.interrupt();
        }
    }
    if control_state.as_ref().is_some_and(|state| {
        !state.owned_by(supplied_token, request.session.as_deref().unwrap_or(""))
    }) {
        let interrupted = matches!(path, "/media/events" | "/media/signal")
            && control_state.as_ref().is_some_and(|state| {
                state.interrupted_for(supplied_token, request.session.as_deref().unwrap_or(""))
            });
        let body = if interrupted {
            "{\"error\":\"media_session_interrupted\"}"
        } else if path == "/session/close" {
            if control_state
                .as_ref()
                .is_some_and(|state| state.needs_lock() || state.display_operation.is_some())
            {
                "{\"error\":\"session_recovering\"}"
            } else {
                "{\"error\":\"session_cleanup_complete\"}"
            }
        } else {
            "{\"error\":\"session_not_current\"}"
        };
        drop(control_state);
        stream.write_all(format!("HTTP/1.1 409 Conflict\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len()).as_bytes())?;
        return Ok(false);
    }

    if path == "/session/close" && authenticated && close_lock_policy(request_body).is_err() {
        stream.write_all(
            b"HTTP/1.1 400 Bad Request\r\nContent-Type: application/json\r\nContent-Length: 31\r\nConnection: close\r\n\r\n{\"error\":\"invalid_lock_policy\"}",
        )?;
        return Ok(false);
    }
    let (status, content_type, body) = match path {
        "/desktop/capabilities" if authenticated && request.method == "GET" => {
            match display::policy(credential_path().parent().unwrap()) {
                Ok(policy) => (
                    "200 OK",
                    "application/json",
                    policy.json().to_string().into_bytes(),
                ),
                Err(_) => (
                    "503 Service Unavailable",
                    "application/json",
                    b"{\"error\":\"desktop_capabilities_unavailable\"}".to_vec(),
                ),
            }
        }
        "/desktop/capabilities" if authenticated => (
            "405 Method Not Allowed",
            "application/json",
            b"{\"error\":\"method_not_allowed\"}".to_vec(),
        ),
        "/desktop/capabilities" => (
            "401 Unauthorized",
            "application/json",
            b"{\"error\":\"unauthorized\"}".to_vec(),
        ),
        "/host/info" if authenticated && request.method == "GET" => {
            ("200 OK", "application/json", host_info_json().into_bytes())
        }
        "/host/info" if authenticated => (
            "405 Method Not Allowed",
            "application/json",
            b"{\"error\":\"method_not_allowed\"}".to_vec(),
        ),
        "/host/info" => (
            "401 Unauthorized",
            "application/json",
            b"{\"error\":\"unauthorized\"}".to_vec(),
        ),
        "/media/prepare" if authenticated && registry.is_some() && startup_tickets_supported() => {
            let ticket = display::resource()?;
            let mut state = activity
                .lock()
                .map_err(|_| std::io::Error::other("session unavailable"))?;
            if state.prepare_ticket(Instant::now(), supplied_token, &ticket) {
                (
                    "200 OK",
                    "application/json",
                    serde_json::json!({"ticket": ticket})
                        .to_string()
                        .into_bytes(),
                )
            } else {
                (
                    "503 Service Unavailable",
                    "application/json",
                    br#"{"error":"startup_capacity"}"#.to_vec(),
                )
            }
        }
        "/media/cancel" if authenticated && registry.is_some() && startup_tickets_supported() => {
            let value = json_value(request_body).ok();
            let ticket = value
                .as_ref()
                .and_then(|value| value.get("ticket")?.as_str())
                .filter(|id| valid_startup_ticket(id));
            let mut state = activity
                .lock()
                .map_err(|_| std::io::Error::other("session unavailable"))?;
            match ticket.and_then(|id| state.cancel_ticket(Instant::now(), supplied_token, id)) {
                Some(true) => ("204 No Content", "application/json", Vec::new()),
                Some(false) => (
                    "409 Conflict",
                    "application/json",
                    br#"{"error":"startup_cleanup_pending"}"#.to_vec(),
                ),
                None => (
                    "409 Conflict",
                    "application/json",
                    br#"{"error":"startup_ticket_unknown"}"#.to_vec(),
                ),
            }
        }
        "/media/prepare" | "/media/cancel" => (
            "401 Unauthorized",
            "application/json",
            br#"{"error":"unauthorized"}"#.to_vec(),
        ),
        "/media/start" if authenticated && registry.is_some() => {
            match media_start_request(request_body).and_then(
                |(layout, lock_on_disconnect, profile, cursor_tracking)| {
                    start_media_request(
                        activity,
                        registry,
                        supplied_token,
                        MediaStartOptions {
                            ticket: json_value(request_body).ok().and_then(|value| {
                                value.get("startup_ticket")?.as_str().map(str::to_owned)
                            }),
                            previous: request.session.clone(),
                            requested: layout,
                            lock_on_disconnect,
                            profile,
                            cursor_tracking,
                        },
                    )
                },
            ) {
                Ok(value) => ("200 OK", "application/json", value.to_string().into_bytes()),
                Err(error) => {
                    let (status, code) = session_error(&error);
                    if let Ok(mut state) = activity.lock() {
                        let failure = error.to_string();
                        let reason = if matches!(
                            failure.as_str(),
                            "invalid_workspace_recovery" | "workspace_bank_plan_missing"
                        ) {
                            "invalid_workspace_recovery"
                        } else {
                            match code {
                                "session_recovering" => "previous_session_recovery",
                                "desktop_resize_inhibited" => "display_recovery_required",
                                "desktop_no_active_session" => "host_unavailable",
                                "linux_login_required" => "auth_required",
                                "media_unavailable" => "media_start_failed",
                                _ => "display_recovery_required",
                            }
                        };
                        state.record_diagnostic("media_start", reason);
                    }
                    eprintln!("media_session_start_failed: {}", error.kind());
                    (
                        status,
                        "application/json",
                        serde_json::json!({"error":code}).to_string().into_bytes(),
                    )
                }
            }
        }
        "/media/events" if authenticated => {
            let cursor = control_state
                .as_ref()
                .and_then(|s| s.cursor_tracker.as_ref())
                .and_then(cursor::Tracker::pending);
            match control_state.as_mut().and_then(|s| s.media.as_mut()) {
                Some(media) => {
                    let mut events = media.events();
                    if let Some((sequence, point)) = cursor {
                        let candidate =
                            serde_json::json!({"type":"cursor","x":point.x,"y":point.y});
                        let fits = serde_json::to_vec(&events)
                            .map(|body| body.len() + candidate.to_string().len() + 2 <= 131072)
                            .unwrap_or(false);
                        if fits {
                            events.push(candidate);
                            if let Some(tracker) = control_state
                                .as_ref()
                                .and_then(|s| s.cursor_tracker.as_ref())
                            {
                                tracker.acknowledge(sequence);
                            }
                        }
                    }
                    ("200 OK", "application/json", serde_json::to_vec(&events)?)
                }
                None => (
                    "409 Conflict",
                    "application/json",
                    b"{\"error\":\"media_session_closed\"}".to_vec(),
                ),
            }
        }
        "/media/signal" if authenticated => {
            let result = json_value(request_body)
                .map_err(|_| {
                    std::io::Error::new(std::io::ErrorKind::InvalidInput, "invalid media signal")
                })
                .and_then(|value| {
                    control_state
                        .as_mut()
                        .and_then(|s| s.media.as_mut())
                        .ok_or_else(|| {
                            std::io::Error::new(
                                std::io::ErrorKind::NotConnected,
                                "media session closed",
                            )
                        })?
                        .signal(&value)
                });
            match result {
                Ok(()) => ("204 No Content", "application/json", Vec::new()),
                Err(error) if error.kind() == std::io::ErrorKind::InvalidInput => (
                    "400 Bad Request",
                    "application/json",
                    b"{\"error\":\"invalid_media_signal\"}".to_vec(),
                ),
                Err(_) => (
                    "409 Conflict",
                    "application/json",
                    b"{\"error\":\"media_session_closed\"}".to_vec(),
                ),
            }
        }
        "/media/start" | "/media/events" | "/media/signal" => (
            "401 Unauthorized",
            "application/json",
            b"{\"error\":\"unauthorized\"}".to_vec(),
        ),
        "/session/visibility" if authenticated && registry.is_some() => {
            let visibility = json_value(request_body)
                .ok()
                .as_ref()
                .and_then(parse_visibility);
            match visibility {
                Some((sequence, background)) => {
                    let mut state = activity
                        .lock()
                        .map_err(|_| std::io::Error::other("session unavailable"))?;
                    if state.set_visibility(
                        Instant::now(),
                        supplied_token,
                        request.session.as_deref().unwrap_or(""),
                        sequence,
                        background,
                    ) {
                        ("204 No Content", "application/json", Vec::new())
                    } else {
                        (
                            "409 Conflict",
                            "application/json",
                            b"{\"error\":\"session_visibility_rejected\"}".to_vec(),
                        )
                    }
                }
                None => (
                    "400 Bad Request",
                    "application/json",
                    b"{\"error\":\"invalid_session_visibility\"}".to_vec(),
                ),
            }
        }
        "/session/visibility" => (
            "401 Unauthorized",
            "application/json",
            b"{\"error\":\"unauthorized\"}".to_vec(),
        ),
        "/session/heartbeat" if authenticated => {
            if activity
                .lock()
                .map(|mut state| {
                    let now = Instant::now();
                    let lease = request.session.as_deref().unwrap_or("");
                    if let Some((sequence, background)) = json_value(request_body)
                        .ok()
                        .as_ref()
                        .and_then(parse_visibility)
                    {
                        // A delayed heartbeat may carry a stale transition.
                        // It cannot change the newer visibility state.
                        state.set_visibility(now, supplied_token, lease, sequence, background);
                    }
                    state.heartbeat(now, supplied_token, lease)
                })
                .unwrap_or(false)
            {
                ("204 No Content", "application/json", Vec::new())
            } else {
                (
                    "409 Conflict",
                    "application/json",
                    b"{\"error\":\"session_closed\"}".to_vec(),
                )
            }
        }
        "/session/heartbeat" => (
            "401 Unauthorized",
            "application/json",
            b"{\"error\":\"unauthorized\"}".to_vec(),
        ),
        "/login" if is_post && registry.is_some() => {
            let user = json_string(request_body, "username").unwrap_or_default();
            let password = json_string(request_body, "password").unwrap_or_default();
            match account::login(
                &credential_path().with_file_name("account.json"),
                &user,
                &password,
            ) {
                Ok(()) => {
                    eprintln!("linux_sign_in: accepted");
                    if let Err(error) = prepare_authenticated_desktop(activity, &user, &password) {
                        eprintln!("desktop_unlock_failed: {error}");
                        (
                            if error.kind() == std::io::ErrorKind::WouldBlock {
                                "409 Conflict"
                            } else {
                                "423 Locked"
                            },
                            "application/json",
                            if error.kind() == std::io::ErrorKind::WouldBlock {
                                b"{\"error\":\"session_recovering\"}".to_vec()
                            } else {
                                b"{\"error\":\"desktop_unlock_unavailable\"}".to_vec()
                            },
                        )
                    } else {
                        let name = json_string(request_body, "device_name")
                            .unwrap_or_else(|_| "Android client".into());
                        match registry
                            .unwrap()
                            .lock()
                            .map_err(|_| std::io::Error::other("registry unavailable"))?
                            .reuse_or_issue(
                                &json_string(request_body, "device_token").unwrap_or_default(),
                                &name,
                            ) {
                            Ok((id, token)) => (
                                "200 OK",
                                "application/json",
                                serde_json::json!({"token":token,"device_id":id})
                                    .to_string()
                                    .into_bytes(),
                            ),
                            Err(error) if error.to_string() == "invalid device name" => (
                                "400 Bad Request",
                                "application/json",
                                b"{\"error\":\"invalid_device_name\"}".to_vec(),
                            ),
                            Err(_) => (
                                "503 Service Unavailable",
                                "application/json",
                                b"{\"error\":\"storage_unavailable\"}".to_vec(),
                            ),
                        }
                    }
                }
                Err(account::LoginError::NotConfigured) => (
                    "503 Service Unavailable",
                    "application/json",
                    b"{\"error\":\"account_not_configured\"}".to_vec(),
                ),
                Err(account::LoginError::Busy) => (
                    "429 Too Many Requests",
                    "application/json",
                    b"{\"error\":\"login_throttled\"}".to_vec(),
                ),
                Err(account::LoginError::InProgress) => (
                    "409 Conflict",
                    "application/json",
                    b"{\"error\":\"login_in_progress\"}".to_vec(),
                ),
                Err(account::LoginError::Rejected) => (
                    "401 Unauthorized",
                    "application/json",
                    b"{\"error\":\"login_rejected\"}".to_vec(),
                ),
                Err(account::LoginError::Unavailable) => (
                    "503 Service Unavailable",
                    "application/json",
                    b"{\"error\":\"storage_unavailable\"}".to_vec(),
                ),
            }
        }
        "/register" if is_post => match register_device(request_body, token, pairing) {
            Ok(body) => {
                if let Some(registry) = registry {
                    let name = json_string(request_body, "device_name")
                        .unwrap_or_else(|_| "Android client".into());
                    match registry
                        .lock()
                        .map_err(|_| std::io::Error::other("registry unavailable"))?
                        .issue(&name)
                    {
                        Ok((id, device_token)) => (
                            "200 OK",
                            "application/json",
                            serde_json::json!({"token":device_token,"device_id":id})
                                .to_string()
                                .into_bytes(),
                        ),
                        Err(error) if error.to_string() == "invalid device name" => (
                            "400 Bad Request",
                            "application/json",
                            b"{\"error\":\"invalid_device_name\"}".to_vec(),
                        ),
                        Err(_) => (
                            "503 Service Unavailable",
                            "application/json",
                            b"{\"error\":\"registration_storage_failed\"}".to_vec(),
                        ),
                    }
                } else {
                    ("200 OK", "application/json", body.into_bytes())
                }
            }
            Err(message) => (
                "403 Forbidden",
                "application/json",
                format!("{{\"error\":\"{message}\"}}").into_bytes(),
            ),
        },
        "/health" => ("200 OK", "application/json", health_json().into_bytes()),
        "/session/check" if authenticated => match lock_recovery::check_active() {
            Ok(()) => ("204 No Content", "application/json", Vec::new()),
            Err(error) => {
                eprintln!("desktop_readiness_failed: {error}");
                (
                    "503 Service Unavailable",
                    "application/json",
                    b"{\"error\":\"desktop_session_unavailable\"}".to_vec(),
                )
            }
        },
        "/session/check" => (
            "401 Unauthorized",
            "application/json",
            b"{\"error\":\"unauthorized\"}".to_vec(),
        ),
        "/" => (
            "200 OK",
            "application/json",
            "{\"service\":\"omaremote-host\",\"status\":\"ready\"}"
                .as_bytes()
                .to_vec(),
        ),
        "/input" if authenticated => {
            match handle_session_input(request_body, control_state.as_deref_mut()) {
                Ok(()) => ("204 No Content", "application/json", Vec::new()),
                Err(error) if error.kind() == std::io::ErrorKind::Unsupported => (
                    "409 Conflict",
                    "application/json",
                    b"{\"error\":\"private_input_unavailable\"}".to_vec(),
                ),
                Err(error) if error.kind() == std::io::ErrorKind::InvalidInput => (
                    "400 Bad Request",
                    "application/json",
                    b"{\"error\":\"invalid_input\"}".to_vec(),
                ),
                Err(_) => (
                    "500 Internal Server Error",
                    "application/json",
                    b"{\"error\":\"input_failed\"}".to_vec(),
                ),
            }
        }
        "/input" => (
            "401 Unauthorized",
            "application/json",
            b"{\"error\":\"unauthorized\"}".to_vec(),
        ),
        "/clipboard"
            if authenticated
                && control_state
                    .as_ref()
                    .is_some_and(|state| state.private_control.is_some()) =>
        {
            let result = if is_post {
                let control = control_state
                    .as_deref_mut()
                    .unwrap()
                    .private_control
                    .as_mut()
                    .unwrap();
                json_string(request_body, "text")
                    .map_err(|_| {
                        std::io::Error::new(
                            std::io::ErrorKind::InvalidInput,
                            "invalid clipboard text",
                        )
                    })
                    .and_then(|text| control.clipboard_set(&text))
                    .map(|()| None)
            } else {
                let started = control_state
                    .as_deref_mut()
                    .unwrap()
                    .private_control
                    .as_mut()
                    .unwrap()
                    .clipboard_start_read();
                drop(control_state.take());
                started
                    .and_then(|()| {
                        read_private_clipboard(
                            activity,
                            registry.unwrap(),
                            supplied_token,
                            request.session.as_deref().unwrap_or(""),
                        )
                    })
                    .map(Some)
            };
            match result {
                Ok(Some(text)) => ("200 OK", "text/plain; charset=utf-8", text.into_bytes()),
                Ok(None) => ("204 No Content", "text/plain", Vec::new()),
                Err(error) => {
                    let (status, body) = match error.kind() {
                        std::io::ErrorKind::InvalidInput => (
                            "400 Bad Request",
                            b"{\"error\":\"invalid_clipboard_text\"}".as_slice(),
                        ),
                        std::io::ErrorKind::FileTooLarge => (
                            "413 Payload Too Large",
                            b"{\"error\":\"clipboard_too_large\"}".as_slice(),
                        ),
                        std::io::ErrorKind::Unsupported => (
                            "415 Unsupported Media Type",
                            b"{\"error\":\"clipboard_not_text\"}".as_slice(),
                        ),
                        std::io::ErrorKind::TimedOut => (
                            "504 Gateway Timeout",
                            b"{\"error\":\"clipboard_timeout\"}".as_slice(),
                        ),
                        std::io::ErrorKind::WouldBlock => (
                            "409 Conflict",
                            b"{\"error\":\"clipboard_changed_or_unavailable\"}".as_slice(),
                        ),
                        _ => {
                            if let Some(state) = control_state.as_deref_mut() {
                                state.close();
                            } else if let Ok(mut state) = activity.lock() {
                                if state.owned_by(
                                    supplied_token,
                                    request.session.as_deref().unwrap_or(""),
                                ) {
                                    state.close();
                                }
                            }
                            (
                                "500 Internal Server Error",
                                b"{\"error\":\"clipboard_failed\"}".as_slice(),
                            )
                        }
                    };
                    (status, "application/json", body.to_vec())
                }
            }
        }
        "/clipboard" if authenticated && is_post => {
            match json_string(request_body, "text").and_then(|text| set_clipboard(&text)) {
                Ok(()) => ("204 No Content", "text/plain", Vec::new()),
                Err(_) => (
                    "500 Internal Server Error",
                    "application/json",
                    b"{\"error\":\"clipboard_failed\"}".to_vec(),
                ),
            }
        }
        "/clipboard" if authenticated => match get_clipboard() {
            Ok(text) => ("200 OK", "text/plain; charset=utf-8", text.into_bytes()),
            Err(_) => (
                "500 Internal Server Error",
                "application/json",
                b"{\"error\":\"clipboard_failed\"}".to_vec(),
            ),
        },
        "/clipboard" => (
            "401 Unauthorized",
            "application/json",
            b"{\"error\":\"unauthorized\"}".to_vec(),
        ),
        "/session/close" if authenticated => {
            let mut state = if let Some(state) = control_state.take() {
                state
            } else {
                activity
                    .lock()
                    .map_err(|_| std::io::Error::other("session unavailable"))?
            };
            let requested_policy = close_lock_policy(request_body)?;
            // Existing private clients may send the shared-mode opt-out on
            // close. Preserve their successful secure close, while never
            // applying opt-out to a protected private controller.
            let requested_policy = if private_control::enabled() || state.private_control.is_some()
            {
                requested_policy.map(|_| true)
            } else {
                requested_policy
            };
            {
                let marker = credential_path().with_file_name("active-session");
                if let Some(policy) = requested_policy {
                    lock_recovery::set_disconnect_lock_policy(&marker, policy)?;
                    state.set_lock_on_disconnect(policy);
                }
                let lock_on_disconnect = state.lock_on_disconnect();
                state.close();
                let cleanup = if state.display_operation.is_some() {
                    Err(std::io::Error::new(
                        std::io::ErrorKind::WouldBlock,
                        "display operation still in progress",
                    ))
                } else if !lock_on_disconnect {
                    display::recover(marker.parent().unwrap())
                        .and_then(|()| lock_recovery::release_unlocked(&marker))
                } else {
                    lock_session(&mut state)
                };
                match cleanup {
                    Ok(()) => {
                        state.acknowledge_lock();
                        ("204 No Content", "application/json", Vec::new())
                    }
                    Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => (
                        "409 Conflict",
                        "application/json",
                        b"{\"error\":\"session_recovering\"}".to_vec(),
                    ),
                    Err(_) => (
                        "500 Internal Server Error",
                        "application/json",
                        b"{\"error\":\"lock_failed\"}".to_vec(),
                    ),
                }
            }
        }
        "/session/close" => (
            "401 Unauthorized",
            "application/json",
            b"{\"error\":\"unauthorized\"}".to_vec(),
        ),
        _ => (
            "404 Not Found",
            "application/json",
            b"{\"error\":\"not_found\"}".to_vec(),
        ),
    };
    drop(control_state);

    let keep_alive = may_persist
        && request.keep_alive
        && authenticated
        && status.starts_with("2")
        && (is_post
            && matches!(
                path,
                "/input"
                    | "/clipboard"
                    | "/session/heartbeat"
                    | "/session/visibility"
                    | "/media/signal"
            )
            || request.method == "GET" && path == "/media/events");
    let connection = if keep_alive { "keep-alive" } else { "close" };
    let response = format!(
        "HTTP/1.1 {status}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nConnection: {connection}\r\n\r\n",
        body.len(),
    );
    stream.write_all(response.as_bytes())?;
    stream.write_all(&body)?;
    stream.flush()?;
    Ok(keep_alive)
}

fn prepare_authenticated_desktop(
    activity: &Arc<Mutex<session::Session>>,
    user: &str,
    password: &str,
) -> std::io::Result<()> {
    let mut state = activity
        .lock()
        .map_err(|_| std::io::Error::other("session unavailable"))?;
    state.expire(Instant::now());
    if state.needs_lock() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::WouldBlock,
            "disconnect recovery pending",
        ));
    }
    if !lock_recovery::desktop_locked()? {
        return Ok(());
    }
    if state.display_resource.is_some() {
        // A local lock ends the old managed controller before fresh native
        // authentication. Retain journals on failure for watchdog recovery.
        state.close();
        lock_session(&mut state)?;
        state.acknowledge_lock();
    }
    lock_recovery::check_active()?;
    let marker = credential_path().with_file_name("active-session");
    if !desktop_unlock::available(marker.parent().unwrap()) {
        return Err(std::io::Error::other(
            "native lock adapter is not installed or ready",
        ));
    }
    lock_recovery::mark(&marker)?;
    state.prepare_unlock(Instant::now());
    eprintln!("desktop_unlock: requesting native password authentication");
    // The watchdog relocks if no stream claims the desktop within 15 seconds.
    // This marker also survives host death during native authentication.
    let result = desktop_unlock::request(marker.parent().unwrap(), user, password).and_then(|()| {
        if lock_recovery::desktop_locked()? {
            Err(std::io::Error::other("native unlock not confirmed"))
        } else {
            Ok(())
        }
    });
    if result.is_err() {
        state.close();
    } else {
        eprintln!("desktop_unlock: native unlock confirmed");
    }
    result
}

fn validate_development_transport(bind: &str, encrypted: bool) -> std::io::Result<()> {
    if !encrypted {
        let address: std::net::SocketAddr = bind.parse().map_err(|_| {
            std::io::Error::other("development HTTP requires an explicit loopback IP")
        })?;
        if !address.ip().is_loopback() {
            return Err(std::io::Error::other(
                "TLS is required for LAN/Tailscale; development HTTP is loopback-only",
            ));
        }
    }
    Ok(())
}

fn session_error(error: &std::io::Error) -> (&'static str, &'static str) {
    match error.kind() {
        std::io::ErrorKind::Unsupported if error.to_string() == "desktop_resize_inhibited" => {
            ("409 Conflict", "desktop_resize_inhibited")
        }
        std::io::ErrorKind::InvalidInput
            if error.to_string() == "invalid video quality profile" =>
        {
            ("400 Bad Request", "invalid_media_request")
        }
        std::io::ErrorKind::InvalidInput => ("400 Bad Request", "invalid_desktop_layout"),
        std::io::ErrorKind::Unsupported => ("409 Conflict", "desktop_layout_unavailable"),
        std::io::ErrorKind::WouldBlock if error.to_string() == "desktop_layout_rate_limited" => {
            ("429 Too Many Requests", "desktop_layout_rate_limited")
        }
        std::io::ErrorKind::AlreadyExists => ("409 Conflict", "session_not_current"),
        std::io::ErrorKind::WouldBlock => ("409 Conflict", "session_recovering"),
        std::io::ErrorKind::NotFound => ("503 Service Unavailable", "desktop_no_active_session"),
        std::io::ErrorKind::PermissionDenied => ("423 Locked", "linux_login_required"),
        _ => ("503 Service Unavailable", "media_unavailable"),
    }
}

fn parse_visibility(value: &serde_json::Value) -> Option<(u64, bool)> {
    let object = value.as_object()?;
    if object.len() != 2 {
        return None;
    }
    let sequence = object.get("sequence")?.as_u64()?;
    (sequence > 0).then_some((sequence, object.get("background")?.as_bool()?))
}

fn media_start_request(
    body: &str,
) -> std::io::Result<(
    Option<display::Layout>,
    bool,
    media::VideoQualityProfile,
    bool,
)> {
    let value = if body.trim().is_empty() {
        serde_json::json!({})
    } else {
        json_value(body).map_err(|_| {
            std::io::Error::new(std::io::ErrorKind::InvalidInput, "invalid media request")
        })?
    };
    let object = value
        .as_object()
        .filter(|object| {
            object.keys().all(|key| {
                key == "layout"
                    || key == "lock_on_disconnect"
                    || key == "video_quality_profile"
                    || key == "cursor_tracking"
                    || key == "startup_ticket"
                        && object[key].as_str().is_some_and(valid_startup_ticket)
            })
        })
        .ok_or_else(|| {
            std::io::Error::new(std::io::ErrorKind::InvalidInput, "invalid media request")
        })?;
    let lock_on_disconnect = object
        .get("lock_on_disconnect")
        .map(|value| {
            value.as_bool().ok_or_else(|| {
                std::io::Error::new(std::io::ErrorKind::InvalidInput, "invalid lock policy")
            })
        })
        .transpose()?
        .unwrap_or(true);
    let layout = object
        .get("layout")
        .map(|layout| {
            display::Layout::from_start(&serde_json::json!({"layout": layout}).to_string())
        })
        .transpose()?
        .flatten();
    let profile_value = object
        .get("video_quality_profile")
        .map(|value| {
            value.as_str().ok_or_else(|| {
                std::io::Error::new(
                    std::io::ErrorKind::InvalidInput,
                    "invalid video quality profile",
                )
            })
        })
        .transpose()?;
    let profile = media::VideoQualityProfile::parse(profile_value)?;
    let cursor_tracking = object
        .get("cursor_tracking")
        .map(|value| {
            value.as_bool().ok_or_else(|| {
                std::io::Error::new(
                    std::io::ErrorKind::InvalidInput,
                    "invalid cursor tracking request",
                )
            })
        })
        .transpose()?
        .unwrap_or(false);
    Ok((layout, lock_on_disconnect, profile, cursor_tracking))
}

fn close_lock_policy(body: &str) -> std::io::Result<Option<bool>> {
    let value = if body.trim().is_empty() {
        serde_json::json!({})
    } else {
        json_value(body).map_err(|_| {
            std::io::Error::new(std::io::ErrorKind::InvalidInput, "invalid close request")
        })?
    };
    let object = value
        .as_object()
        .filter(|object| object.keys().all(|key| key == "lock"))
        .ok_or_else(|| {
            std::io::Error::new(std::io::ErrorKind::InvalidInput, "invalid close request")
        })?;
    object
        .get("lock")
        .map(|value| {
            value.as_bool().ok_or_else(|| {
                std::io::Error::new(std::io::ErrorKind::InvalidInput, "invalid lock policy")
            })
        })
        .transpose()
}

struct MediaStartOptions {
    ticket: Option<String>,
    previous: Option<String>,
    requested: Option<display::Layout>,
    lock_on_disconnect: bool,
    profile: media::VideoQualityProfile,
    cursor_tracking: bool,
}

fn startup_tickets_supported() -> bool {
    !display::enabled() && !private_control::enabled()
}

fn valid_startup_ticket(id: &str) -> bool {
    id.len() == 48
        && id
            .bytes()
            .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
}

fn start_media_request(
    activity: &Arc<Mutex<session::Session>>,
    registry: Option<&Arc<Mutex<devices::Registry>>>,
    token: &str,
    options: MediaStartOptions,
) -> std::io::Result<serde_json::Value> {
    let Some(ticket) = options.ticket.clone() else {
        return start_media_session(activity, registry, token, options);
    };
    let rejected = || {
        std::io::Error::new(
            std::io::ErrorKind::AlreadyExists,
            "startup ticket unavailable",
        )
    };
    if !startup_tickets_supported() || options.requested.is_some() {
        return Err(rejected());
    }
    let decision = activity
        .lock()
        .map_err(|_| std::io::Error::other("session unavailable"))?
        .start_ticket(Instant::now(), token, &ticket);
    match decision {
        session::Startup::Reject => return Err(rejected()),
        session::Startup::Replay(reply) => return Ok(reply),
        session::Startup::Begin => {}
    }
    let result = start_media_session(activity, registry, token, options);
    let mut state = activity
        .lock()
        .map_err(|_| std::io::Error::other("session unavailable"))?;
    let authorized = registry.is_some_and(|devices| {
        devices
            .lock()
            .map(|devices| devices.authorized(token))
            .unwrap_or(false)
    });
    if !authorized && state.owned_by(token, &ticket) {
        state.close();
    }
    let live = authorized && state.owned_by(token, &ticket);
    if !state.finish_ticket(&ticket, result.as_ref().ok().filter(|_| live).cloned())
        || result.is_ok() && !live
    {
        return Err(rejected());
    }
    result
}

fn start_media_session(
    activity: &Arc<Mutex<session::Session>>,
    registry: Option<&Arc<Mutex<devices::Registry>>>,
    token: &str,
    options: MediaStartOptions,
) -> std::io::Result<serde_json::Value> {
    let MediaStartOptions {
        ticket,
        previous,
        requested,
        lock_on_disconnect,
        profile,
        cursor_tracking,
    } = options;
    let _permit = media::launch_permit()?;
    if !lock_on_disconnect && private_control::enabled() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::Unsupported,
            "disconnect lock opt-out unavailable",
        ));
    }
    if private_control::enabled() && requested.is_none() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::Unsupported,
            "private lab requires managed layout",
        ));
    }
    if requested.is_some() && !display::enabled() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::Unsupported,
            "adaptive display disabled",
        ));
    }
    let private = {
        let state = activity
            .lock()
            .map_err(|_| std::io::Error::other("session unavailable"))?;
        if state.private_control.is_some()
            && !state.owned_by(token, previous.as_deref().unwrap_or(""))
        {
            return Err(std::io::Error::new(
                std::io::ErrorKind::AlreadyExists,
                "private controller changed",
            ));
        }
        if !state.can_start(token) {
            return Err(std::io::Error::new(
                std::io::ErrorKind::AlreadyExists,
                "managed desktop has another controller",
            ));
        }
        if state.layout_rate_limited(requested, Instant::now()) {
            return Err(std::io::Error::new(
                std::io::ErrorKind::WouldBlock,
                "desktop_layout_rate_limited",
            ));
        }
        state.private_control.is_some()
    };
    // Reject an unsupported or changed DPI policy before creating/rotating a
    // session, marking recovery or stopping a working stream. The worker checks
    // it again against the actual transaction snapshot before compositor writes.
    if let Some(layout) = requested {
        display::check_policy(credential_path().parent().unwrap(), layout)?;
    }
    if private {
        return resize_private_media(
            activity,
            registry,
            token,
            previous.as_deref(),
            requested.ok_or_else(|| {
                std::io::Error::new(std::io::ErrorKind::Unsupported, "managed output required")
            })?,
            profile,
        );
    }
    // Configure under the session mutex before committing the replacement.
    // A late game guard refusal must leave the old peer, lease and exit policy
    // intact. The mutex fences old input until geometry and lease commit.
    let (lease, generation) = begin_ticketed_desktop_session(
        activity,
        registry,
        token,
        previous.as_deref(),
        lock_on_disconnect,
        requested,
        ticket.as_deref(),
    )?;
    let config = {
        let mut state = activity
            .lock()
            .map_err(|_| std::io::Error::other("session unavailable"))?;
        if !state.active(generation) {
            return Err(std::io::Error::new(
                std::io::ErrorKind::WouldBlock,
                "session replaced",
            ));
        }
        let result = (|| -> std::io::Result<serde_json::Value> {
            let mut config = media::configuration(state.display_output.as_ref(), state.media_bind)?;
            config["cursor"] = match state.display_output.as_ref() {
                Some(output) => managed_cursor(&config, output)?,
                None => serde_json::Value::Null,
            };
            if private_control::enabled() {
                state.private_control = Some(private_control::Control::connect(
                    state
                        .display_output
                        .as_ref()
                        .ok_or_else(|| std::io::Error::other("managed output required"))?,
                    &lease,
                )?);
            }
            config["token"] = serde_json::json!(token);
            config["lease"] = serde_json::json!(lease);
            config["video_quality_profile"] = serde_json::json!(profile.as_str());
            Ok(config)
        })();
        if result.is_err() {
            state.close();
        }
        result?
    };
    let tracker = cursor_tracking.then(|| cursor::Tracker::start(&config));
    let cursor = tracker
        .as_ref()
        .and_then(cursor::Tracker::initial)
        .map(|p| serde_json::json!({"x":p.x,"y":p.y}))
        .unwrap_or(serde_json::Value::Null);
    finish_media_start(activity, &lease, generation, config, tracker, cursor)
}

fn resize_private_media(
    activity: &Arc<Mutex<session::Session>>,
    registry: Option<&Arc<Mutex<devices::Registry>>>,
    token: &str,
    previous: Option<&str>,
    layout: display::Layout,
    profile: media::VideoQualityProfile,
) -> std::io::Result<serde_json::Value> {
    if registry.is_some_and(|r| !r.lock().map(|r| r.authorized(token)).unwrap_or(false)) {
        return Err(std::io::Error::new(
            std::io::ErrorKind::PermissionDenied,
            "device revoked",
        ));
    }
    let lease = display::resource()?;
    let (generation, config) = {
        let mut state = activity
            .lock()
            .map_err(|_| std::io::Error::other("session unavailable"))?;
        if !state.owned_by(token, previous.unwrap_or("")) || state.needs_lock() {
            return Err(std::io::Error::new(
                std::io::ErrorKind::AlreadyExists,
                "private controller changed",
            ));
        }
        if !state
            .private_control
            .as_ref()
            .is_some_and(|control| control.healthy())
        {
            state.interrupt();
            return Err(std::io::Error::new(
                std::io::ErrorKind::WouldBlock,
                "private desktop interrupted",
            ));
        }
        if registry.is_some() {
            if lock_recovery::desktop_locked()? {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::PermissionDenied,
                    "fresh Linux authentication required",
                ));
            }
            lock_recovery::check_active()?;
            lock_recovery::mark(&credential_path().with_file_name("active-session"))?;
        }
        let old = state
            .display_output
            .clone()
            .ok_or_else(|| std::io::Error::other("managed output unavailable"))?;
        let resource = state
            .display_resource
            .clone()
            .ok_or_else(|| std::io::Error::other("display resource unavailable"))?;
        if state.display_operation.is_some() {
            return Err(std::io::Error::new(
                std::io::ErrorKind::WouldBlock,
                "display operation busy",
            ));
        }
        let generation =
            state.rotate_private(Instant::now(), token, previous.unwrap_or(""), &lease)?;
        state.reserve_display_operation(generation, token, &lease)?;
        let configured = (|| -> std::io::Result<_> {
            state.set_display_operation_resource(generation, token, &lease, resource.clone())?;
            state
                .private_control
                .as_mut()
                .unwrap()
                .prepare_resize(layout, &lease)?;
            drop(state);

            let output =
                display::configure(credential_path().parent().unwrap(), layout, &resource)?;
            if output.name != old.name {
                return Err(std::io::Error::other("managed output identity changed"));
            }
            let mut state = activity
                .lock()
                .map_err(|_| std::io::Error::other("session unavailable"))?;
            if !state.display_operation_valid(generation, token, &lease) {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::WouldBlock,
                    "display operation superseded",
                ));
            }
            state.display_output = Some(output);
            state.layout_changed = Some(Instant::now());
            let mut config = media::configuration(state.display_output.as_ref(), state.media_bind)?;
            config["cursor"] = managed_cursor(&config, state.display_output.as_ref().unwrap())?;
            state.private_control.as_mut().unwrap().commit_resize()?;
            state.finish_display_operation(generation, token, &lease);
            Ok(config)
        })();
        let mut config = match configured {
            Ok(config) => config,
            Err(error) => {
                if let Ok(mut state) = activity.lock() {
                    if state.display_operation_valid(generation, token, &lease) {
                        state.close();
                    }
                    state.release_display_operation(generation, token, &lease);
                }
                return Err(error);
            }
        };
        config["token"] = serde_json::json!(token);
        config["lease"] = serde_json::json!(lease);
        config["video_quality_profile"] = serde_json::json!(profile.as_str());
        (generation, config)
    };
    let cursor = config["cursor"].clone();
    finish_media_start(activity, &lease, generation, config, None, cursor)
}

fn finish_media_start(
    activity: &Arc<Mutex<session::Session>>,
    lease: &str,
    generation: u64,
    config: serde_json::Value,
    tracker: Option<cursor::Tracker>,
    cursor: serde_json::Value,
) -> std::io::Result<serde_json::Value> {
    let dimensions = (config["width"].clone(), config["height"].clone());
    let profile = config["video_quality_profile"].clone();
    let reaped = Arc::new(std::sync::atomic::AtomicBool::new(true));
    {
        let mut state = activity
            .lock()
            .map_err(|_| std::io::Error::other("session unavailable"))?;
        if !state.active(generation) {
            return Err(std::io::Error::new(
                std::io::ErrorKind::WouldBlock,
                "session replaced",
            ));
        }
        state.watch_ticket_worker(lease, Arc::clone(&reaped));
    }
    let media = media::Media::start(config, reaped);
    let mut state = activity
        .lock()
        .map_err(|_| std::io::Error::other("session unavailable"))?;
    if !state.active(generation) {
        return Err(std::io::Error::new(
            std::io::ErrorKind::WouldBlock,
            "session replaced",
        ));
    }
    match media {
        Ok(media) => {
            state.media = Some(media);
            state.cursor_tracker = tracker;
            state.clear_diagnostic();
            Ok(
                serde_json::json!({"session":lease,"width":dimensions.0,"height":dimensions.1,"transport":"webrtc",
                "desktop_layout":state.display_output.as_ref().map(|o|o.layout.json()),"layout_epoch":generation,"cursor":cursor,
                "lock_on_disconnect":state.lock_on_disconnect(),"video_quality_profile":profile}),
            )
        }
        Err(error) => {
            state.record_diagnostic("media_start", "media_start_failed");
            state.close();
            Err(error)
        }
    }
}

fn managed_frame_point(x: u32, y: u32, layout: display::Layout) -> std::io::Result<(u32, u32)> {
    let (width, height) = media::managed_dimensions(layout)?;
    if x >= width || y >= height {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "pointer outside current frame",
        ));
    }
    let scale = layout.scale as f64 / 100.0;
    let logical_width = (layout.width as f64 / scale).round() as u32;
    let logical_height = (layout.height as f64 / scale).round() as u32;
    Ok((
        ((x as f64 * logical_width as f64 / width as f64).round() as u32).min(logical_width - 1),
        ((y as f64 * logical_height as f64 / height as f64).round() as u32).min(logical_height - 1),
    ))
}

fn managed_cursor(
    config: &serde_json::Value,
    selected: &display::Output,
) -> std::io::Result<serde_json::Value> {
    let width = config["width"]
        .as_u64()
        .ok_or_else(|| std::io::Error::other("invalid cursor geometry"))? as u32;
    let height = config["height"]
        .as_u64()
        .ok_or_else(|| std::io::Error::other("invalid cursor geometry"))? as u32;
    let origin = (
        config["origin_x"]
            .as_f64()
            .ok_or_else(|| std::io::Error::other("invalid cursor origin"))?,
        config["origin_y"]
            .as_f64()
            .ok_or_else(|| std::io::Error::other("invalid cursor origin"))?,
    );
    let scale = selected.layout.scale as f64 / 100.0;
    let factor_x = width as f64 / (selected.layout.width as f64 / scale).round();
    let factor_y = height as f64 / (selected.layout.height as f64 / scale).round();
    let position = Command::new("timeout")
        .args(["--kill-after=1s", "2s", "hyprctl", "-j", "cursorpos"])
        .output()
        .ok()
        .filter(|p| p.status.success())
        .and_then(|p| serde_json::from_slice::<serde_json::Value>(&p.stdout).ok());
    let point = position
        .and_then(|p| {
            Some((
                (p["x"].as_f64()? - origin.0) * factor_x,
                (p["y"].as_f64()? - origin.1) * factor_y,
            ))
        })
        .filter(|(x, y)| {
            x.is_finite()
                && y.is_finite()
                && *x >= 0.0
                && *y >= 0.0
                && *x < width as f64
                && *y < height as f64
        });
    let (x, y) = match point {
        Some((x, y)) => (
            (x.round() as u32).min(width - 1),
            (y.round() as u32).min(height - 1),
        ),
        None => {
            let point = (width / 2, height / 2);
            if !move_pointer_to(
                point.0,
                point.1,
                Some(&selected.name),
                Some(selected.layout),
            )?
            .success()
            {
                return Err(std::io::Error::other(
                    "managed cursor initialization failed",
                ));
            }
            point
        }
    };
    Ok(serde_json::json!({"x":x,"y":y}))
}

fn begin_desktop_session(
    activity: &Arc<Mutex<session::Session>>,
    registry: Option<&Arc<Mutex<devices::Registry>>>,
    token: &str,
    previous_lease: Option<&str>,
    lock_on_disconnect: bool,
) -> std::io::Result<(String, u64)> {
    begin_desktop_session_with_layout(
        activity,
        registry,
        token,
        previous_lease,
        lock_on_disconnect,
        None,
    )
}

struct InitialSessionOperation<'a> {
    activity: &'a Arc<Mutex<session::Session>>,
    generation: u64,
    owner: &'a str,
    lease: &'a str,
    lock_on_disconnect: bool,
    committed: bool,
}

impl Drop for InitialSessionOperation<'_> {
    fn drop(&mut self) {
        if !self.committed {
            if let Ok(mut state) = self.activity.lock() {
                state.abort_initial_operation(
                    self.generation,
                    self.owner,
                    self.lease,
                    self.lock_on_disconnect,
                );
            }
        }
    }
}

fn begin_desktop_session_with_layout(
    activity: &Arc<Mutex<session::Session>>,
    registry: Option<&Arc<Mutex<devices::Registry>>>,
    token: &str,
    previous_lease: Option<&str>,
    lock_on_disconnect: bool,
    requested: Option<display::Layout>,
) -> std::io::Result<(String, u64)> {
    begin_ticketed_desktop_session(
        activity,
        registry,
        token,
        previous_lease,
        lock_on_disconnect,
        requested,
        None,
    )
}

fn begin_ticketed_desktop_session(
    activity: &Arc<Mutex<session::Session>>,
    registry: Option<&Arc<Mutex<devices::Registry>>>,
    token: &str,
    previous_lease: Option<&str>,
    lock_on_disconnect: bool,
    requested: Option<display::Layout>,
    ticket: Option<&str>,
) -> std::io::Result<(String, u64)> {
    let lease = match ticket {
        Some(id) => id.to_owned(),
        None => display::resource()?,
    };
    // Keep the rollback guard outside the closure: error unwinding must drop
    // its MutexGuard before rollback acquires the session mutex again.
    let mut reservation = None;
    let result = (|| -> std::io::Result<u64> {
        let mut state = activity
            .lock()
            .map_err(|_| std::io::Error::other("session unavailable"))?;
        state.expire_background(Instant::now());
        if ticket.is_some_and(|id| !state.ticket_allows_start(token, id)) {
            return Err(std::io::Error::new(
                std::io::ErrorKind::AlreadyExists,
                "startup cancelled",
            ));
        }
        if previous_lease.is_some_and(|lease| !state.can_resume(token, lease)) {
            return Err(std::io::Error::new(
                std::io::ErrorKind::AlreadyExists,
                "automatic resume conflicts with a newer session",
            ));
        }
        if state.needs_lock() {
            return Err(std::io::Error::new(
                std::io::ErrorKind::WouldBlock,
                "session lock recovery pending",
            ));
        }
        if !state.can_start(token) {
            return Err(std::io::Error::new(
                std::io::ErrorKind::AlreadyExists,
                "managed desktop has another controller",
            ));
        }
        let durable_policy = if state.controller().is_some() {
            state.lock_on_disconnect()
        } else {
            lock_on_disconnect
        };
        if registry.is_some() {
            if lock_recovery::desktop_locked()? {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::PermissionDenied,
                    "locked desktop requires fresh Linux authentication",
                ));
            }
            lock_recovery::check_active().map_err(|_| {
                std::io::Error::new(
                    std::io::ErrorKind::NotFound,
                    "active desktop session unavailable",
                )
            })?;
            // Keep an existing stream's durable policy until the replacement
            // is committed, including a late worker-side guard refusal.
            lock_recovery::mark_with_policy(
                &credential_path().with_file_name("active-session"),
                durable_policy,
            )?;
        }
        let resource = if requested.is_some() {
            Some(
                state
                    .display_resource
                    .clone()
                    .unwrap_or(display::resource()?),
            )
        } else {
            None
        };
        let generation = state.reserve_initial_operation(token, &lease)?;
        reservation = Some(InitialSessionOperation {
            activity,
            generation,
            owner: token,
            lease: &lease,
            lock_on_disconnect: durable_policy,
            committed: false,
        });
        if let Some(resource) = resource.as_ref() {
            state.set_display_operation_resource(generation, token, &lease, resource.clone())?;
        }
        drop(state);
        let prepared_display = if let (Some(layout), Some(resource_lease)) =
            (requested, resource.as_deref())
        {
            match display::configure(credential_path().parent().unwrap(), layout, resource_lease) {
                Ok(output) => Some((resource_lease.to_owned(), output)),
                Err(error) if display::resize_inhibited(&error) => {
                    if let Ok(mut state) = activity.lock() {
                        state.cancel_display_operation(generation, token, &lease);
                    }
                    return Err(error);
                }
                Err(error) => {
                    if let Ok(mut state) = activity.lock() {
                        if state.initial_operation_valid(generation, token, &lease) {
                            state.display_resource = resource.clone();
                            state.close();
                        }
                        state.release_display_operation(generation, token, &lease);
                    }
                    return Err(error);
                }
            }
        } else {
            None
        };
        let mut state = activity
            .lock()
            .map_err(|_| std::io::Error::other("session unavailable"))?;
        if ticket.is_some_and(|id| !state.ticket_allows_start(token, id)) {
            return Err(std::io::Error::new(
                std::io::ErrorKind::AlreadyExists,
                "startup cancelled",
            ));
        }
        if !state.initial_operation_valid(generation, token, &lease) {
            state.release_display_operation(generation, token, &lease);
            return Err(std::io::Error::new(
                std::io::ErrorKind::WouldBlock,
                "display operation superseded",
            ));
        }
        if requested.is_none() && !state.permits_initial_commit(Instant::now()) {
            state.release_display_operation(generation, token, &lease);
            return Err(std::io::Error::new(
                std::io::ErrorKind::WouldBlock,
                "shared desktop entered background",
            ));
        }
        if let Some((resource, output)) = prepared_display {
            state.display_resource = Some(resource);
            state.display_output = Some(output);
            state.layout_changed = Some(Instant::now());
        }
        if state.mouse_buttons() != 0 {
            mouse::release_all()?;
            state.set_mouse_buttons(0);
        }
        state.commit_initial_operation_with_policy(
            generation,
            token,
            &lease,
            lock_on_disconnect,
            || {
                if registry.is_some() {
                    lock_recovery::mark_with_policy(
                        &credential_path().with_file_name("active-session"),
                        lock_on_disconnect,
                    )?;
                }
                Ok(())
            },
        )
    })();
    let generation = result?;
    if let Some(guard) = reservation.as_mut() {
        guard.committed = true;
    }
    drop(reservation);
    Ok((lease, generation))
}

fn stream_frames(
    stream: &mut (impl Read + Write),
    activity: &Arc<Mutex<session::Session>>,
    registry: Option<&Arc<Mutex<devices::Registry>>>,
    token: &str,
    previous_lease: Option<&str>,
) -> std::io::Result<()> {
    let (lease, generation) = match begin_desktop_session(
        activity,
        registry,
        token,
        previous_lease,
        true,
    ) {
        Ok(value) => value,
        Err(error) => {
            eprintln!("desktop_session_start_failed: {error}");
            let (status, code) = match error.kind() {
                std::io::ErrorKind::AlreadyExists => ("409 Conflict", "session_not_current"),
                std::io::ErrorKind::WouldBlock => ("409 Conflict", "session_recovering"),
                std::io::ErrorKind::NotFound => {
                    ("503 Service Unavailable", "desktop_no_active_session")
                }
                std::io::ErrorKind::PermissionDenied => ("423 Locked", "linux_login_required"),
                _ => ("503 Service Unavailable", "desktop_state_unavailable"),
            };
            if let Ok(mut state) = activity.lock() {
                let reason = match code {
                    "session_not_current" => "auth_required",
                    "session_recovering" => "previous_session_recovery",
                    "desktop_no_active_session" => "host_unavailable",
                    "linux_login_required" => "auth_required",
                    _ => "display_recovery_required",
                };
                state.record_diagnostic("session_start", reason);
            }
            let body = format!("{{\"error\":\"{code}\"}}");
            stream.write_all(format!("HTTP/1.1 {status}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",body.len()).as_bytes())?;
            return stream.write_all(body.as_bytes());
        }
    };
    let (capture, first_frame) = match capture::LiveCapture::start()
        .and_then(|capture| capture.frame().map(|frame| (capture, frame)))
    {
        Ok((capture, frame)) => {
            eprintln!("desktop capture: persistent MJPEG, 30 FPS target");
            (Some(capture), frame)
        }
        Err(error) => {
            eprintln!("desktop capture: compatibility mode: {error}");
            (None, capture::frame()?)
        }
    };
    let mut first_frame = Some(first_frame);
    stream.write_all(format!("HTTP/1.1 200 OK\r\nX-Omaremote-Protocol: 2\r\nX-Omaremote-Session: {lease}\r\nX-Omaremote-Relative-Drag: 1\r\nContent-Type: multipart/x-mixed-replace; boundary=omaremote-frame\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n").as_bytes())?;
    loop {
        if !activity
            .lock()
            .map(|state| state.active(generation))
            .unwrap_or(false)
        {
            return Ok(());
        }
        if let Some(registry) = registry {
            if !registry
                .lock()
                .map(|registry| registry.authorized(token))
                .unwrap_or(false)
            {
                return Err(std::io::Error::other("device authorization revoked"));
            }
        }
        let frame = match (first_frame.take(), &capture) {
            (Some(frame), _) => frame,
            (None, Some(capture)) => capture.frame()?,
            (None, None) => capture::frame()?,
        };
        if !activity
            .lock()
            .map(|state| state.active(generation))
            .unwrap_or(false)
        {
            return Ok(());
        }
        let header = format!(
            "--omaremote-frame\r\nContent-Type: image/jpeg\r\nContent-Length: {}\r\n\r\n",
            frame.len()
        );
        stream.write_all(header.as_bytes())?;
        stream.write_all(&frame)?;
        stream.write_all(b"\r\n")?;
        stream.flush()?;
        if capture.is_none() {
            thread::sleep(Duration::from_millis(80));
        }
    }
}

fn handle_session_input(body: &str, state: Option<&mut session::Session>) -> std::io::Result<()> {
    let kind = json_string(body, "type")?;
    if kind == "open-browser" {
        if json_value(body)?
            .as_object()
            .is_none_or(|object| object.keys().any(|key| key != "type"))
        {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidInput,
                "browser action does not accept arguments",
            ));
        }
        if state
            .as_ref()
            .is_some_and(|state| state.private_control.is_some())
        {
            return Err(std::io::Error::new(
                std::io::ErrorKind::Unsupported,
                "browser action unavailable in private mode",
            ));
        }
        return browser::open();
    }
    if let Some(state) = state.as_ref() {
        if state.private_control.is_some()
            && !matches!(
                kind.as_str(),
                "pointer" | "release-buttons" | "scroll" | "key" | "text"
            )
        {
            return Err(std::io::Error::new(
                std::io::ErrorKind::Unsupported,
                "private lab input type unavailable",
            ));
        }
    }
    if kind == "text" {
        if let Some(state) = state {
            if let Some(control) = state.private_control.as_mut() {
                let text = json_string(body, "text").map_err(|_| {
                    std::io::Error::new(
                        std::io::ErrorKind::InvalidInput,
                        "invalid private text input",
                    )
                })?;
                let result = control.text(&text);
                if result
                    .as_ref()
                    .is_err_and(|e| e.kind() != std::io::ErrorKind::InvalidInput)
                {
                    state.close();
                }
                return result;
            }
            return handle_input_on(
                body,
                state
                    .display_output
                    .as_ref()
                    .map(|output| output.name.as_str()),
            );
        }
        return handle_input(body);
    }
    if kind == "key" {
        if let Some(state) = state {
            if let Some(control) = state.private_control.as_mut() {
                let key = json_string(body, "key").map_err(|_| {
                    std::io::Error::new(
                        std::io::ErrorKind::InvalidInput,
                        "invalid private keyboard chord",
                    )
                })?;
                let result = control.chord(&key);
                if result
                    .as_ref()
                    .is_err_and(|error| error.kind() != std::io::ErrorKind::InvalidInput)
                {
                    state.close();
                }
                return result;
            }
            return handle_input_on(
                body,
                state
                    .display_output
                    .as_ref()
                    .map(|output| output.name.as_str()),
            );
        }
        return handle_input(body);
    }
    if kind == "scroll" {
        let steps = json_signed_number(body, "amount").map_err(|_| {
            std::io::Error::new(std::io::ErrorKind::InvalidInput, "invalid scroll amount")
        })?;
        if let Some(state) = state {
            if let Some(control) = state.private_control.as_mut() {
                let result = control.scroll(steps);
                if result
                    .as_ref()
                    .is_err_and(|error| error.kind() != std::io::ErrorKind::InvalidInput)
                {
                    state.close();
                }
                return result;
            }
            return handle_input_on(
                body,
                state
                    .display_output
                    .as_ref()
                    .map(|output| output.name.as_str()),
            );
        }
        return handle_input(body);
    }
    if !matches!(
        kind.as_str(),
        "pointer" | "pointer-buttons" | "release-buttons"
    ) {
        return match state.as_ref().and_then(|s| s.display_output.as_ref()) {
            Some(output) => handle_input_on(body, Some(&output.name)),
            None => handle_input(body),
        };
    }
    let state = state.ok_or_else(|| std::io::Error::other("pointer requires an active owner"))?;
    if kind == "release-buttons" {
        if let Some(control) = state.private_control.as_mut() {
            return control.release_buttons();
        }
        mouse::release_all()?;
        state.set_mouse_buttons(0);
        return Ok(());
    }
    let buttons = json_number(body, "buttons")?;
    if buttons > 7 {
        return Err(std::io::Error::other("unsupported pointer buttons"));
    }
    let position = if kind == "pointer" {
        Some((json_number(body, "x")?, json_number(body, "y")?))
    } else {
        None
    };
    if let Some(control) = state.private_control.as_mut() {
        let (x, y) = position.ok_or_else(|| std::io::Error::other("pointer position required"))?;
        let selected = state
            .display_output
            .as_ref()
            .ok_or_else(|| std::io::Error::other("managed output unavailable"))?;
        let (x, y) = managed_frame_point(x, y, selected.layout)?;
        let result = control.pointer(x, y, buttons as u8);
        if result.is_err() {
            state.close();
        }
        return result;
    }
    let result = (|| {
        if let Some((x, y)) = position {
            if !move_pointer_to(
                x,
                y,
                state.display_output.as_ref().map(|o| o.name.as_str()),
                state.display_output.as_ref().map(|o| o.layout),
            )?
            .success()
            {
                return Err(std::io::Error::other("pointer move failed"));
            }
        }
        mouse::transition(state.mouse_buttons(), buttons as u8)
    })();
    if result.is_ok() {
        state.set_mouse_buttons(buttons as u8);
    } else if mouse::release_all().is_ok() {
        state.set_mouse_buttons(0);
    } else {
        // Delivery may have stopped after any prefix. Retain an uncertain mask
        // so a replacement cannot expose a desktop before cleanup succeeds.
        state.set_mouse_buttons(7);
    }
    result
}

fn handle_input(body: &str) -> std::io::Result<()> {
    handle_input_on(body, None)
}

fn handle_input_on(body: &str, selected: Option<&str>) -> std::io::Result<()> {
    let kind = json_string(body, "type")?;
    if kind == "tap" {
        let x = json_number(body, "x")?;
        let y = json_number(body, "y")?;
        let move_status = move_pointer_to(x, y, selected, None)?;
        let click_status = ydotool_command()
            .args(["click", "--next-delay=1", "0xC0"])
            .status()?;
        if move_status.success() && click_status.success() {
            return Ok(());
        }
    }
    if kind == "move" {
        if selected.is_some() {
            return Err(std::io::Error::other(
                "managed desktop requires bounded pointer coordinates",
            ));
        }
        let dx = json_signed_number(body, "dx")?;
        let dy = json_signed_number(body, "dy")?;
        if move_pointer_relative(dx, dy)?.success() {
            return Ok(());
        }
    }
    if kind == "button" {
        let button = json_string(body, "button")?;
        let code = match button.as_str() {
            "right" => "0xC1",
            "middle" => "0xC2",
            "left" => "0xC0",
            _ => return Err(std::io::Error::other("unsupported button")),
        };
        if ydotool_command()
            .args(["click", "--next-delay=1", code])
            .status()?
            .success()
        {
            return Ok(());
        }
    }
    if kind == "key" {
        let key = json_string(body, "key")?;
        let sequence = keyboard::chord(&key)?;
        let result = ydotool_command()
            .arg("key")
            .arg("--key-delay=1")
            .args(sequence)
            .status();
        if result.as_ref().is_ok_and(|status| status.success()) {
            return Ok(());
        }
        // A client/daemon failure may have delivered only a chord prefix.
        // Attempt bounded release of every modifier this backend can press.
        let _ = ydotool_command()
            .args(["key", "--key-delay=0", "29:0", "56:0", "42:0", "125:0"])
            .status();
        return Err(std::io::Error::other(
            "keyboard delivery failed; partial input is possible",
        ));
    }
    if kind == "scroll" {
        let amount = json_signed_number(body, "amount")?;
        if ydotool_command()
            .args(["mousemove", "--wheel", "--", "0", &amount.to_string()])
            .status()?
            .success()
        {
            return Ok(());
        }
    }
    if kind == "text" {
        let text = json_string(body, "text")?;
        if text.len() > 4096 {
            return Err(std::io::Error::other(
                "text exceeds input limit; use clipboard for larger transfers",
            ));
        }
        if text
            .chars()
            .any(|c| c.is_control() && !matches!(c, '\n' | '\r' | '\t'))
        {
            return Err(std::io::Error::other("unsupported text control character"));
        }
        // wtype uses the compositor's virtual keyboard and Unicode keymap, with
        // no default per-character delay or modification of the user's clipboard.
        return keyboard::type_text(&text);
    }
    Err(std::io::Error::other("unsupported input"))
}

fn read_private_clipboard(
    activity: &Arc<Mutex<session::Session>>,
    registry: &Mutex<devices::Registry>,
    owner: &str,
    lease: &str,
) -> std::io::Result<String> {
    let deadline = Instant::now() + Duration::from_secs(3);
    let mut bytes = Vec::new();
    let mut expected = None;
    loop {
        if Instant::now() >= deadline {
            return Err(std::io::Error::new(
                std::io::ErrorKind::TimedOut,
                "clipboard timeout",
            ));
        }
        if !registry
            .lock()
            .map(|devices| devices.authorized(owner))
            .unwrap_or(false)
        {
            return Err(std::io::Error::new(
                std::io::ErrorKind::WouldBlock,
                "device authorization changed",
            ));
        }
        let next = {
            let mut state = activity
                .lock()
                .map_err(|_| std::io::Error::other("session unavailable"))?;
            if !state.owned_by(owner, lease) {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::WouldBlock,
                    "session changed",
                ));
            }
            state
                .private_control
                .as_mut()
                .ok_or_else(|| {
                    std::io::Error::new(std::io::ErrorKind::WouldBlock, "session changed")
                })?
                .clipboard_poll_read(bytes.len(), expected)?
        };
        // No session/control lock is held while waiting for an application.
        // Pointer input and authenticated heartbeats remain serviceable.
        let Some((total, chunk)) = next else {
            thread::sleep(Duration::from_millis(10));
            continue;
        };
        expected = Some(total);
        bytes.extend_from_slice(&chunk);
        if bytes.len() == total {
            let value = String::from_utf8(bytes).map_err(|_| {
                std::io::Error::new(std::io::ErrorKind::Unsupported, "clipboard not text")
            })?;
            if value.contains('\0') {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::Unsupported,
                    "clipboard not text",
                ));
            }
            return Ok(value);
        }
    }
}

fn get_clipboard() -> std::io::Result<String> {
    let mut child = Command::new("timeout")
        .args([
            "--kill-after=1s",
            "2s",
            "wl-paste",
            "--type",
            "text",
            "--no-newline",
        ])
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::null())
        .spawn()?;
    let mut bytes = Vec::new();
    let read = child
        .stdout
        .take()
        .ok_or_else(|| std::io::Error::other("clipboard pipe unavailable"))?
        .take(65_537)
        .read_to_end(&mut bytes);
    let status = child.wait()?;
    read?;
    if !status.success() || bytes.len() > 65_536 {
        return Err(std::io::Error::other("clipboard unavailable or too large"));
    }
    String::from_utf8(bytes).map_err(|_| std::io::Error::other("clipboard is not UTF-8 text"))
}

fn set_clipboard(text: &str) -> std::io::Result<()> {
    if text.len() > 65_536 {
        return Err(std::io::Error::other("clipboard text too large"));
    }
    let mut child = Command::new("timeout")
        .args([
            "--kill-after=1s",
            "2s",
            "wl-copy",
            "--type",
            "text/plain;charset=utf-8",
            "--sensitive",
        ])
        .stdin(std::process::Stdio::piped())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .spawn()?;
    let written = child
        .stdin
        .take()
        .ok_or_else(|| std::io::Error::other("clipboard pipe unavailable"))?
        .write_all(text.as_bytes());
    let status = child.wait()?;
    written?;
    if status.success() {
        Ok(())
    } else {
        Err(std::io::Error::other("wl-copy failed"))
    }
}

fn lock_session(state: &mut session::Session) -> std::io::Result<()> {
    let marker = credential_path().with_file_name("active-session");
    let lock_on_disconnect = lock_recovery::disconnect_lock_policy(&marker)?;
    if !lock_on_disconnect {
        // The negotiated public opt-out still fences input and restores the
        // owned display, but deliberately never requests native locking.
        return display::recover(marker.parent().unwrap())
            .and_then(|()| lock_recovery::release_unlocked(&marker));
    }
    if state.lock_security_confirmed() {
        // A local unlock after a successful security phase must not cause a
        // cleanup failure to lock the user out repeatedly. Require the lock
        // still to be secure before touching displays, without requesting it.
        lock_recovery::verify_pending_secure(&marker)?;
    } else {
        lock_recovery::secure_pending(&marker, true)?;
        state.confirm_lock_security();
    }
    display::recover(marker.parent().unwrap())?;
    lock_recovery::finish_pending(&marker)
}

fn json_number(body: &str, key: &str) -> std::io::Result<u32> {
    json_value(body)?[key]
        .as_u64()
        .filter(|value| *value <= 32768)
        .map(|value| value as u32)
        .ok_or_else(|| std::io::Error::other("invalid input coordinate"))
}

fn json_signed_number(body: &str, key: &str) -> std::io::Result<i32> {
    json_value(body)?[key]
        .as_i64()
        .filter(|value| (-32768..=32768).contains(value))
        .map(|value| value as i32)
        .ok_or_else(|| std::io::Error::other("invalid signed input value"))
}

fn move_pointer_to(
    x: u32,
    y: u32,
    selected: Option<&str>,
    layout: Option<display::Layout>,
) -> std::io::Result<std::process::ExitStatus> {
    let output = Command::new("timeout")
        .args(["--kill-after=1s", "2s", "hyprctl", "monitors", "-j"])
        .output()?;
    if !output.status.success() {
        return Err(std::io::Error::other("monitor geometry unavailable"));
    }
    let monitors: serde_json::Value = serde_json::from_slice(&output.stdout)
        .map_err(|_| std::io::Error::other("invalid monitor geometry"))?;
    let monitors = if let Some(name) = selected {
        let matches: Vec<_> = monitors
            .as_array()
            .ok_or_else(|| std::io::Error::other("invalid outputs"))?
            .iter()
            .filter(|o| o["name"].as_str() == Some(name) && o["disabled"] != true)
            .cloned()
            .collect();
        if matches.len() != 1 || matches[0]["transform"].as_i64() != Some(0) {
            return Err(std::io::Error::other("managed output unavailable"));
        }
        serde_json::Value::Array(matches)
    } else {
        monitors
    };
    let origin = desktop_origin(&monitors)?;
    let (target_x, target_y) = if let Some(layout) = layout {
        let actual = &monitors[0];
        if selected.is_none()
            || actual["width"].as_u64() != Some(layout.width as u64)
            || actual["height"].as_u64() != Some(layout.height as u64)
            || actual["scale"]
                .as_f64()
                .is_none_or(|v| (v - layout.scale as f64 / 100.0).abs() > 0.000001)
        {
            return Err(std::io::Error::new(
                std::io::ErrorKind::WouldBlock,
                "managed geometry changed",
            ));
        }
        let point = managed_frame_point(x, y, layout)?;
        (origin.0 + point.0 as f64, origin.1 + point.1 as f64)
    } else {
        frame_to_desktop(x, y, origin)
    };
    if !point_on_output(&monitors, target_x, target_y) {
        return Err(std::io::Error::other(
            "pointer target outside active outputs",
        ));
    }
    // Relative uinput deltas are accelerated by the compositor. An exact touch
    // target must use Hyprland's coordinate dispatcher instead.
    // New Omarchy installations use Lua configuration. Older Hyprlang instances
    // accept the legacy dispatcher. Both operations are idempotent exact warps.
    let lua = format!("hl.dsp.cursor.move({{ x = {target_x:.0}, y = {target_y:.0} }})");
    let attempts = [
        vec!["dispatch".to_owned(), lua],
        vec![
            "dispatch".to_owned(),
            "movecursor".to_owned(),
            format!("{target_x:.0}"),
            format!("{target_y:.0}"),
        ],
    ];
    for args in attempts {
        let warp = Command::new("timeout")
            .args(["--kill-after=1s", "2s", "hyprctl"])
            .args(args)
            .output()?;
        if warp.status.success() && String::from_utf8_lossy(&warp.stdout).trim() == "ok" {
            return Ok(warp.status);
        }
    }
    Err(std::io::Error::other(
        "compositor pointer positioning failed",
    ))
}

fn move_pointer_relative(dx: i32, dy: i32) -> std::io::Result<std::process::ExitStatus> {
    ydotool_command()
        .args(["mousemove", "--", &dx.to_string(), &dy.to_string()])
        .status()
}

fn ydotool_command() -> Command {
    let mut command = Command::new("timeout");
    command
        .args(["--kill-after=1s", "2s", "ydotool"])
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null());
    command
}

fn desktop_origin(monitors: &serde_json::Value) -> std::io::Result<(f64, f64)> {
    let outputs = monitors
        .as_array()
        .ok_or_else(|| std::io::Error::other("invalid outputs"))?;
    let mut origin: Option<(f64, f64)> = None;
    for output in outputs
        .iter()
        .filter(|output| output["disabled"].as_bool() != Some(true))
    {
        let x = output["x"]
            .as_f64()
            .ok_or_else(|| std::io::Error::other("missing output x"))?;
        let y = output["y"]
            .as_f64()
            .ok_or_else(|| std::io::Error::other("missing output y"))?;
        origin = Some(
            origin
                .map(|(ox, oy)| (ox.min(x), oy.min(y)))
                .unwrap_or((x, y)),
        );
    }
    origin.ok_or_else(|| std::io::Error::other("no active outputs"))
}

fn frame_to_desktop(x: u32, y: u32, origin: (f64, f64)) -> (f64, f64) {
    // grim -s overrides the output image scale in logical compositor space.
    // Applying the physical monitor scale again would shrink pointer travel.
    (
        (origin.0 + x as f64 / CAPTURE_SCALE).round(),
        (origin.1 + y as f64 / CAPTURE_SCALE).round(),
    )
}

fn point_on_output(monitors: &serde_json::Value, x: f64, y: f64) -> bool {
    monitors.as_array().is_some_and(|outputs| {
        outputs.iter().any(|output| {
            if output["disabled"].as_bool() == Some(true) {
                return false;
            }
            let Some(ox) = output["x"].as_f64() else {
                return false;
            };
            let Some(oy) = output["y"].as_f64() else {
                return false;
            };
            let Some(scale) = output["scale"].as_f64().filter(|s| *s > 0.0) else {
                return false;
            };
            let Some(mut width) = output["width"].as_f64() else {
                return false;
            };
            let Some(mut height) = output["height"].as_f64() else {
                return false;
            };
            let Some(transform) = output["transform"].as_u64().filter(|t| *t <= 7) else {
                return false;
            };
            if transform % 2 == 1 {
                std::mem::swap(&mut width, &mut height);
            }
            x >= ox && y >= oy && x < ox + width / scale && y < oy + height / scale
        })
    })
}

fn json_string(body: &str, key: &str) -> std::io::Result<String> {
    json_value(body)?[key]
        .as_str()
        .filter(|value| !value.contains('\0'))
        .map(str::to_owned)
        .ok_or_else(|| std::io::Error::other("invalid string field"))
}

fn json_value(body: &str) -> std::io::Result<serde_json::Value> {
    serde_json::from_str::<serde_json::Value>(body)
        .ok()
        .filter(|value| value.is_object())
        .ok_or_else(|| std::io::Error::other("invalid JSON object"))
}

fn credential_path() -> PathBuf {
    #[cfg(test)]
    if let Some(root) = TEST_CREDENTIAL_ROOT
        .get_or_init(|| Mutex::new(None))
        .lock()
        .unwrap()
        .clone()
    {
        return root.join(TOKEN_FILE);
    }
    if let Some(dir) = std::env::var_os("OMAREMOTE_STATE_DIR") {
        return PathBuf::from(dir).join(TOKEN_FILE);
    }
    PathBuf::from(std::env::var_os("HOME").unwrap_or_default())
        .join(CONFIG_DIR)
        .join(TOKEN_FILE)
}

#[cfg(test)]
static TEST_CREDENTIAL_ROOT: OnceLock<Mutex<Option<PathBuf>>> = OnceLock::new();

#[cfg(test)]
fn set_test_credential_root(root: Option<PathBuf>) {
    *TEST_CREDENTIAL_ROOT
        .get_or_init(|| Mutex::new(None))
        .lock()
        .unwrap() = root;
}

fn load_or_create_token() -> std::io::Result<String> {
    let path = credential_path();
    load_token_at(&path)
}

fn load_token_at(path: &Path) -> std::io::Result<String> {
    // Linux O_NOFOLLOW: never read or truncate a symlink as a credential file.
    const O_NOFOLLOW: i32 = 0o400000;
    state_paths::ensure_state_directory(
        path.parent()
            .ok_or_else(|| std::io::Error::other("credential has no parent directory"))?,
    )?;
    match fs::OpenOptions::new()
        .read(true)
        .custom_flags(O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)
    {
        Ok(file) => {
            state_paths::validate_private_file(&file, false, "invalid credential file")?;
            let mut token = String::new();
            file.take(1024).read_to_string(&mut token)?;
            let token = token.trim();
            if token.len() != 48 || !token.bytes().all(|b| b.is_ascii_hexdigit()) {
                return Err(std::io::Error::other("invalid credential file"));
            }
            return Ok(token.to_owned());
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => return Err(error),
    }
    let mut bytes = [0_u8; 24];
    let mut random = fs::File::open("/dev/urandom")?;
    random.read_exact(&mut bytes)?;
    let token = bytes
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect::<String>();
    let mut file = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .custom_flags(O_NOFOLLOW)
        .open(path)?;
    file.write_all(format!("{token}\n").as_bytes())?;
    file.sync_all()?;
    state_paths::validate_private_file(&file, false, "invalid credential file")?;
    Ok(token)
}

fn pairing_code() -> std::io::Result<String> {
    let mut bytes = [0_u8; 4];
    let mut random = fs::File::open("/dev/urandom")?;
    random.read_exact(&mut bytes)?;
    let number = u32::from_ne_bytes(bytes) % 1_000_000;
    Ok(format!("{number:06}"))
}

fn show_ready_notification() {
    let notification = Command::new("notify-send")
        .args([
            "--app-name=Omaremote",
            "Omaremote ready",
            "Connect using this computer's address and your Linux username/password.",
        ])
        .status()
        .map(|status| status.success())
        .unwrap_or(false);
    if !notification {
        let _ = Command::new("hyprctl")
            .args([
                "notify",
                "5",
                "10000",
                "0",
                "Omaremote ready: connect using your Linux username/password.",
            ])
            .status();
    }
}

fn register_device(
    body: &str,
    token: &str,
    pairing: &Arc<Mutex<PairingState>>,
) -> Result<String, &'static str> {
    let mut state = pairing.lock().map_err(|_| "pairing_unavailable")?;
    if state.used || Instant::now() >= state.expires || state.attempts_left == 0 {
        return Err("pairing_rejected");
    }
    state.attempts_left -= 1;
    let supplied = json_string(body, "code").map_err(|_| "pairing_rejected")?;
    if supplied.len() != 6
        || !supplied.bytes().all(|b| b.is_ascii_digit())
        || supplied != state.code
    {
        return Err("pairing_rejected");
    }
    state.used = true;
    Ok(format!("{{\"token\":\"{}\"}}", escape_json(token)))
}

fn health_json() -> String {
    let host = HostInfo::local();
    serde_json::json!({"protocol":2,"name":host.name,"version":host.version,"platform":host.platform,
        "session":host.session,"capture":host.capture,"registration":host.registration,
        "capabilities":{"startup_ticket_v1":startup_tickets_supported(),"adaptive_layout":display::enabled(),"adaptive_layout_policy":if display::enabled(){display::POLICY_VERSION}else{0},"cursor_tracking_v1":true,"relative_drag_v1":!private_control::enabled() && !display::enabled(),"browser_focus_v1":browser::available(),"browser_new_window_v1":browser::available(),"video_quality_profiles":["balanced","text_clarity","save_data"],"host_info":true,"private_console":false,"experimental_private_console_lab":private_control::enabled(),"disconnect_lock_policy":!private_control::enabled()}}).to_string()
}

fn bounded_host_text(value: &str) -> Option<String> {
    if value.is_empty() || value.len() > 256 || value.chars().any(|c| c.is_control()) {
        return None;
    }
    Some(value.to_owned())
}

fn bounded_file(path: &str, limit: usize) -> Option<String> {
    let file = fs::File::open(path).ok()?;
    let mut contents = String::new();
    file.take((limit + 1) as u64)
        .read_to_string(&mut contents)
        .ok()?;
    (contents.len() <= limit).then_some(contents)
}

fn host_info_json() -> String {
    let os_name = bounded_file("/etc/os-release", 16 * 1024)
        .and_then(|contents| {
            contents.lines().find_map(|line| {
                let value = line.strip_prefix("PRETTY_NAME=")?.trim();
                let value = value
                    .strip_prefix('"')
                    .and_then(|v| v.strip_suffix('"'))
                    .unwrap_or(value);
                bounded_host_text(value)
            })
        })
        .unwrap_or_else(|| "Linux".to_string());
    let host = HostInfo::local();
    let cpu_model = bounded_file("/proc/cpuinfo", 64 * 1024).and_then(|contents| {
        contents.lines().find_map(|line| {
            let value = line.split_once(':').and_then(|(key, value)| {
                (key.trim() == "model name" || key.trim() == "Hardware").then_some(value.trim())
            })?;
            bounded_host_text(value)
        })
    });
    let memory_total_mib = bounded_file("/proc/meminfo", 64 * 1024).and_then(|contents| {
        contents.lines().find_map(|line| {
            let mut fields = line.split_whitespace();
            if fields.next()? != "MemTotal:" {
                return None;
            }
            let kib = fields.next()?.parse::<u64>().ok()?;
            let mib = kib / 1024;
            (mib > 0 && mib <= 1_048_576).then_some(mib)
        })
    });
    let mut value = serde_json::json!({
        "version": 1,
        "os_name": os_name,
        "host_version": host.version,
        "session": host.session,
    });
    if let Some(cpu) = cpu_model {
        value["cpu_model"] = serde_json::json!(cpu);
    }
    if let Some(memory) = memory_total_mib {
        value["memory_total_mib"] = serde_json::json!(memory);
    }
    value.to_string()
}

fn escape_json(value: &str) -> String {
    value.replace('\\', "\\\\").replace('"', "\\\"")
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn development_http_cannot_bind_to_lan_tailscale_or_wildcard_interfaces() {
        for address in [
            "0.0.0.0:47991",
            "[::]:47991",
            "192.168.1.5:47991",
            "100.64.1.5:47991",
            "localhost:47991",
        ] {
            assert!(validate_development_transport(address, false).is_err());
        }
        assert!(validate_development_transport("127.0.0.1:47991", false).is_ok());
        assert!(validate_development_transport("[::1]:47991", false).is_ok());
        assert!(validate_development_transport("0.0.0.0:47991", true).is_ok());
    }

    #[test]
    fn blocked_display_helper_does_not_hold_session_mutex_or_commit_stale_start() {
        let _override_lock = display::test_override_lock();
        struct TestOverrides;
        impl Drop for TestOverrides {
            fn drop(&mut self) {
                display::set_test_helper(None);
                display::set_test_enabled(false);
                display::set_test_trusted_root(None);
                set_test_credential_root(None);
            }
        }
        let _overrides = TestOverrides;
        // /tmp is intentionally not accepted by the production state-path
        // trust policy on this host (its namespace owner is not uid 0). Keep
        // this disposable fixture below the repo's trusted build tree.
        let root = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("target")
            .join(format!(
                "omaremote-blocked-display-{}",
                pairing_code().unwrap()
            ));
        fs::create_dir(&root).unwrap();
        fs::set_permissions(&root, fs::Permissions::from_mode(0o700)).unwrap();
        let state_root = root.join("state");
        fs::create_dir(&state_root).unwrap();
        fs::set_permissions(&state_root, fs::Permissions::from_mode(0o700)).unwrap();
        display::set_test_trusted_root(Some(root.clone()));
        set_test_credential_root(Some(state_root));
        let marker = root.join("blocked");
        let release = root.join("release");
        let helper = root.join("helper.py");
        let script = format!(
            "import json,os,time,sys\nv=json.load(sys.stdin)\nopen({:?},'w').close()\nwhile not os.path.exists({:?}): time.sleep(.01)\nprint(json.dumps({{'ok':True,'output':'OMAREMOTE-00000000000000000000000000000000','width':v['width'],'height':v['height'],'scale':v['scale']}}),flush=True)\n",
            marker.display().to_string(), release.display().to_string()
        );
        fs::write(&helper, script).unwrap();
        fs::set_permissions(&helper, fs::Permissions::from_mode(0o700)).unwrap();
        display::set_test_helper(Some(helper.clone()));
        display::set_test_enabled(true);
        let activity = Arc::new(Mutex::new(session::Session::default()));
        let worker_activity = Arc::clone(&activity);
        let worker = thread::spawn(move || {
            begin_desktop_session_with_layout(
                &worker_activity,
                None,
                "phone",
                None,
                false,
                Some(display::Layout {
                    width: 800,
                    height: 600,
                    scale: 100,
                }),
            )
        });
        for _ in 0..300 {
            if marker.exists() {
                break;
            }
            thread::sleep(Duration::from_millis(10));
        }
        if !marker.exists() {
            let result = worker.join().unwrap();
            let _ = fs::remove_dir_all(root);
            panic!("display helper did not reach barrier: {result:?}");
        }
        {
            let mut state = activity.lock().unwrap();
            assert!(state.display_operation.is_some());
            assert!(state.reserve_initial_operation("other", "lease-b").is_err());
            state.close();
            assert!(state.display_resource.is_none());
            assert!(state.display_output.is_none());
            assert!(state.display_operation.is_some());
            assert!(state.reserve_initial_operation("new", "lease-c").is_err());
        }
        fs::write(&release, b"release").unwrap();
        assert!(worker.join().unwrap().is_err());
        let state = activity.lock().unwrap();
        assert!(state.display_output.is_none());
        assert!(state.display_operation.is_none());
        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn initial_display_helper_success_commits_new_generation() {
        let _override_lock = display::test_override_lock();
        struct TestOverrides;
        impl Drop for TestOverrides {
            fn drop(&mut self) {
                display::set_test_helper(None);
                display::set_test_enabled(false);
                display::set_test_trusted_root(None);
                set_test_credential_root(None);
            }
        }
        let _overrides = TestOverrides;
        let root = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("target")
            .join(format!(
                "omaremote-initial-display-{}",
                pairing_code().unwrap()
            ));
        fs::create_dir(&root).unwrap();
        fs::set_permissions(&root, fs::Permissions::from_mode(0o700)).unwrap();
        let state_root = root.join("state");
        fs::create_dir(&state_root).unwrap();
        fs::set_permissions(&state_root, fs::Permissions::from_mode(0o700)).unwrap();
        let helper = root.join("helper.py");
        fs::write(
            &helper,
            "import json,sys\nv=json.load(sys.stdin)\nprint(json.dumps({'ok':True,'output':'OMAREMOTE-00000000000000000000000000000000','width':v['width'],'height':v['height'],'scale':v['scale']}),flush=True)\n",
        )
        .unwrap();
        fs::set_permissions(&helper, fs::Permissions::from_mode(0o700)).unwrap();
        display::set_test_trusted_root(Some(root.clone()));
        set_test_credential_root(Some(state_root));
        display::set_test_helper(Some(helper));
        display::set_test_enabled(true);
        let activity = Arc::new(Mutex::new(session::Session::default()));
        let (lease, generation) = begin_desktop_session_with_layout(
            &activity,
            None,
            "phone",
            None,
            false,
            Some(display::Layout {
                width: 800,
                height: 600,
                scale: 100,
            }),
        )
        .unwrap();
        let state = activity.lock().unwrap();
        assert_eq!(generation, 1);
        assert!(state.controller() == Some("phone"));
        assert!(state.owned_by("phone", &lease));
        assert!(state.display_resource.is_some());
        assert_eq!(state.display_output.as_ref().unwrap().layout.width, 800);
        assert!(state.display_operation.is_none());
        drop(state);
        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn failed_initial_mouse_release_releases_reservation_and_keeps_recovery() {
        struct ReleaseOverride(PathBuf);
        impl Drop for ReleaseOverride {
            fn drop(&mut self) {
                mouse::set_test_release_runner(None);
                let _ = fs::remove_dir_all(&self.0);
            }
        }
        let root = std::env::temp_dir().join(format!(
            "omaremote-initial-release-{}-{}",
            std::process::id(),
            pairing_code().unwrap()
        ));
        fs::create_dir(&root).unwrap();
        fs::set_permissions(&root, fs::Permissions::from_mode(0o700)).unwrap();
        let _override = ReleaseOverride(root.clone());
        let runner = root.join("reject-release");
        fs::write(&runner, "#!/bin/sh\nexit 1\n").unwrap();
        fs::set_permissions(&runner, fs::Permissions::from_mode(0o700)).unwrap();
        mouse::set_test_release_runner(Some(runner));
        for lock_on_disconnect in [true, false] {
            let activity = Arc::new(Mutex::new(session::Session::default()));
            activity.lock().unwrap().set_mouse_buttons(1);
            let error = begin_desktop_session_with_layout(
                &activity,
                None,
                "phone",
                None,
                lock_on_disconnect,
                None,
            )
            .unwrap_err();
            assert!(error
                .to_string()
                .contains("ydotool mouse transition failed"));
            let mut state = activity.lock().unwrap();
            assert!(
                state.display_operation.is_none(),
                "failed tail leaked the initial reservation"
            );
            assert!(state.needs_lock());
            assert_eq!(state.generation(), 2);
            assert_eq!(
                state.mouse_buttons(),
                1,
                "failed release must retain recovery intent"
            );
            assert_eq!(state.lock_on_disconnect(), lock_on_disconnect);
            assert!(state.reserve_initial_operation("next", "next").is_err());
            state.acknowledge_lock();
            drop(state);
            assert!(
                begin_desktop_session_with_layout(
                    &activity,
                    None,
                    "phone",
                    None,
                    lock_on_disconnect,
                    None
                )
                .is_ok(),
                "acknowledged recovery must permit a new admission"
            );
        }
    }

    #[test]
    fn initial_no_layout_commits_new_generation_without_display_worker() {
        let activity = Arc::new(Mutex::new(session::Session::default()));
        let (lease, generation) =
            begin_desktop_session_with_layout(&activity, None, "phone", None, false, None).unwrap();
        let state = activity.lock().unwrap();
        assert_eq!(generation, 1);
        assert_eq!(state.controller(), Some("phone"));
        assert!(state.owned_by("phone", &lease));
        assert!(state.display_operation.is_none());
        assert!(state.display_resource.is_none());
        assert!(state.display_output.is_none());
    }

    #[test]
    fn persistent_controls_recheck_authorization_and_session_on_each_request() {
        struct Wire {
            input: std::io::Cursor<Vec<u8>>,
            output: Vec<u8>,
        }
        impl Read for Wire {
            fn read(&mut self, bytes: &mut [u8]) -> std::io::Result<usize> {
                self.input.read(bytes)
            }
        }
        impl Write for Wire {
            fn write(&mut self, bytes: &[u8]) -> std::io::Result<usize> {
                self.output.extend_from_slice(bytes);
                Ok(bytes.len())
            }
            fn flush(&mut self) -> std::io::Result<()> {
                Ok(())
            }
        }
        let lease = "a".repeat(48);
        let state = Arc::new(Mutex::new(session::Session::default()));
        let pairing = Arc::new(Mutex::new(PairingState {
            code: "unused".into(),
            expires: Instant::now(),
            used: true,
            attempts_left: 0,
        }));
        state
            .lock()
            .unwrap()
            .start(Instant::now(), "fixture-token", &lease)
            .unwrap();
        let request = |token: &str, lease: &str| {
            format!("POST /session/heartbeat HTTP/1.1\r\nAuthorization: Bearer {token}\r\nX-Omaremote-Session: {lease}\r\nContent-Length: 2\r\nConnection: keep-alive\r\n\r\n{{}}")
        };
        for (bad_token, bad_lease, status) in [
            ("invalid", lease.as_str(), "401"),
            (
                "fixture-token",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                "409",
            ),
        ] {
            let bytes = format!(
                "{}{}{}",
                request("fixture-token", &lease),
                request("fixture-token", &lease),
                request(bad_token, bad_lease)
            );
            let mut wire = Wire {
                input: std::io::Cursor::new(bytes.into_bytes()),
                output: Vec::new(),
            };
            handle(&mut wire, "fixture-token", &state, &pairing, None, None).unwrap();
            let response = String::from_utf8(wire.output).unwrap();
            assert_eq!(response.matches("HTTP/1.1 204").count(), 2);
            assert_eq!(response.matches("Connection: keep-alive").count(), 2);
            assert!(response.contains(&format!("HTTP/1.1 {status}")));
            assert!(
                response.ends_with("{\"error\":\"unauthorized\"}")
                    || response.ends_with("{\"error\":\"session_closed\"}")
            );
        }
    }

    #[test]
    fn registration_issues_revocable_credentials_through_protocol() {
        struct Wire {
            input: std::io::Cursor<Vec<u8>>,
            output: Vec<u8>,
        }
        impl Read for Wire {
            fn read(&mut self, bytes: &mut [u8]) -> std::io::Result<usize> {
                self.input.read(bytes)
            }
        }
        impl Write for Wire {
            fn write(&mut self, bytes: &[u8]) -> std::io::Result<usize> {
                self.output.extend_from_slice(bytes);
                Ok(bytes.len())
            }
            fn flush(&mut self) -> std::io::Result<()> {
                Ok(())
            }
        }
        let dir = std::env::temp_dir().join(format!(
            "omaremote-protocol-devices-{}-{}",
            std::process::id(),
            pairing_code().unwrap()
        ));
        fs::create_dir(&dir).unwrap();
        let registry = Arc::new(Mutex::new(devices::Registry::new(dir.join("devices.json"))));
        let pairing = Arc::new(Mutex::new(PairingState {
            code: "123456".into(),
            expires: Instant::now() + Duration::from_secs(60),
            used: false,
            attempts_left: 5,
        }));
        let activity = Arc::new(Mutex::new(session::Session::default()));
        let send = |body: &str, path: &str, bearer: &str| {
            let request = format!("POST {path} HTTP/1.1\r\nAuthorization: Bearer {bearer}\r\nX-Omaremote-Session: {}\r\nContent-Length: {}\r\n\r\n{body}", "a".repeat(48), body.len());
            let mut wire = Wire {
                input: std::io::Cursor::new(request.into_bytes()),
                output: Vec::new(),
            };
            handle(
                &mut wire,
                "legacy-root",
                &activity,
                &pairing,
                Some(&registry),
                None,
            )
            .unwrap();
            String::from_utf8(wire.output).unwrap()
        };
        let response = send(
            r#"{"code":"123456","device_name":"Phone"}"#,
            "/register",
            "",
        );
        assert!(response.starts_with("HTTP/1.1 200"));
        let payload: serde_json::Value =
            serde_json::from_str(response.split_once("\r\n\r\n").unwrap().1).unwrap();
        let token = payload["token"].as_str().unwrap();
        let id = payload["device_id"].as_str().unwrap();
        assert!(registry.lock().unwrap().authorized(token));
        assert!(!registry.lock().unwrap().authorized("legacy-root"));
        assert!(send("{}", "/input", token).starts_with("HTTP/1.1 409"));
        activity
            .lock()
            .unwrap()
            .start(Instant::now(), token, &"a".repeat(48))
            .unwrap();
        // Malformed authorized input fails parsing without invoking desktop tools.
        assert!(send("{}", "/input", token).starts_with("HTTP/1.1 500"));
        registry.lock().unwrap().revoke(id).unwrap();
        assert!(send("{}", "/input", token).starts_with("HTTP/1.1 401"));
        assert!(send("{}", "/input", "legacy-root").starts_with("HTTP/1.1 401"));
        fs::remove_file(dir.join("devices.json")).unwrap();
        fs::remove_file(dir.join("devices.lock")).unwrap();
        fs::remove_dir(dir).unwrap();
    }

    #[test]
    fn frame_coordinates_use_capture_scale_once() {
        // Example display: 2880x1800 physical / 1.6 = 1800x1125 logical;
        // grim -s .75 produces 1350x843 pixels (rounded down vertically).
        assert_eq!(frame_to_desktop(675, 421, (0.0, 0.0)), (900.0, 561.0));
        assert_eq!(frame_to_desktop(1349, 842, (0.0, 0.0)), (1799.0, 1123.0));
        assert_eq!(frame_to_desktop(0, 0, (-1920.0, -100.0)), (-1920.0, -100.0));
    }

    #[test]
    fn desktop_origin_includes_negative_output_positions() {
        let monitors = serde_json::json!([
            {"x":0,"y":0,"disabled":false},
            {"x":-1920,"y":-100,"disabled":false},
            {"x":-9999,"y":-9999,"disabled":true}
        ]);
        assert_eq!(desktop_origin(&monitors).unwrap(), (-1920.0, -100.0));
        assert!(desktop_origin(&serde_json::json!([])).is_err());
        assert!(desktop_origin(&serde_json::json!([{"x":0}])).is_err());
    }

    #[test]
    fn pointer_rejects_gaps_and_accounts_for_rotation() {
        let monitors = serde_json::json!([
            {"x":0,"y":0,"width":2880,"height":1800,"scale":1.6,"transform":0},
            {"x":2000,"y":0,"width":1920,"height":1080,"scale":1.0,"transform":1}
        ]);
        assert!(point_on_output(&monitors, 1799.0, 1124.0));
        assert!(!point_on_output(&monitors, 1800.0, 500.0));
        assert!(!point_on_output(&monitors, 1900.0, 500.0));
        assert!(point_on_output(&monitors, 3079.0, 1919.0));
        assert!(!point_on_output(&monitors, 3080.0, 1919.0));
        assert!(!point_on_output(&serde_json::json!([]), 0.0, 0.0));
    }

    #[test]
    fn pairing_expires_and_exhausts_attempts() {
        let state = Arc::new(Mutex::new(PairingState {
            code: "123456".into(),
            expires: Instant::now() + Duration::from_secs(60),
            used: false,
            attempts_left: PAIRING_ATTEMPTS,
        }));
        for _ in 0..PAIRING_ATTEMPTS {
            assert_eq!(
                register_device("not-json", "test", &state),
                Err("pairing_rejected")
            );
        }
        assert_eq!(
            register_device(r#"{"code":"123456"}"#, "test", &state),
            Err("pairing_rejected")
        );
        let mut locked = state.lock().unwrap();
        locked.attempts_left = PAIRING_ATTEMPTS;
        locked.expires = Instant::now() - Duration::from_secs(1);
        drop(locked);
        assert_eq!(
            register_device(r#"{"code":"123456"}"#, "test", &state),
            Err("pairing_rejected")
        );
    }

    #[test]
    fn credential_permissions_persistence_and_symlink_rejection() {
        let dir = std::env::temp_dir().join(format!(
            "omaremote-test-{}-{}",
            std::process::id(),
            pairing_code().unwrap()
        ));
        fs::create_dir(&dir).unwrap();
        let path = dir.join("token");
        let first = load_token_at(&path).unwrap();
        assert_eq!(first.len(), 48);
        assert_eq!(
            fs::metadata(&path).unwrap().permissions().mode() & 0o777,
            0o600
        );
        fs::set_permissions(&path, fs::Permissions::from_mode(0o644)).unwrap();
        assert!(load_token_at(&path).is_err());
        fs::set_permissions(&path, fs::Permissions::from_mode(0o600)).unwrap();
        assert_eq!(load_token_at(&path).unwrap(), first);
        assert_eq!(
            fs::metadata(&path).unwrap().permissions().mode() & 0o777,
            0o600
        );
        let link = dir.join("link");
        std::os::unix::fs::symlink(&path, &link).unwrap();
        assert!(load_token_at(&link).is_err());
        assert_eq!(load_token_at(&path).unwrap(), first);
        fs::remove_file(link).unwrap();
        fs::remove_file(path).unwrap();
        fs::remove_dir(dir).unwrap();
    }

    fn exchange(request: &[u8]) -> String {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let worker = thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            let activity = Arc::new(Mutex::new(session::Session::default()));
            let pairing = Arc::new(Mutex::new(PairingState {
                code: "123456".into(),
                expires: Instant::now() + Duration::from_secs(60),
                used: false,
                attempts_left: PAIRING_ATTEMPTS,
            }));
            handle(&mut socket, "test-only", &activity, &pairing, None, None).unwrap();
        });
        let mut client = TcpStream::connect(address).unwrap();
        client
            .set_read_timeout(Some(Duration::from_secs(5)))
            .unwrap();
        for fragment in request.chunks(2) {
            client.write_all(fragment).unwrap();
        }
        let mut response = String::new();
        client.read_to_string(&mut response).unwrap();
        worker.join().unwrap();
        response
    }

    #[test]
    fn stale_close_never_confirms_cleanup_during_initial_reservation() {
        struct Wire {
            input: std::io::Cursor<Vec<u8>>,
            output: Vec<u8>,
        }
        impl Read for Wire {
            fn read(&mut self, bytes: &mut [u8]) -> std::io::Result<usize> {
                self.input.read(bytes)
            }
        }
        impl Write for Wire {
            fn write(&mut self, bytes: &[u8]) -> std::io::Result<usize> {
                self.output.extend_from_slice(bytes);
                Ok(bytes.len())
            }
            fn flush(&mut self) -> std::io::Result<()> {
                Ok(())
            }
        }
        let root =
            std::env::temp_dir().join(format!("omaremote-reserved-close-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        struct Cleanup(PathBuf);
        impl Drop for Cleanup {
            fn drop(&mut self) {
                let _ = fs::remove_dir_all(&self.0);
            }
        }
        let _cleanup = Cleanup(root.clone());
        let registry = Arc::new(Mutex::new(devices::Registry::new(
            root.join("devices.json"),
        )));
        let (_, token) = registry.lock().unwrap().issue("reserved-close").unwrap();
        let activity = Arc::new(Mutex::new(session::Session::default()));
        let generation = activity
            .lock()
            .unwrap()
            .reserve_initial_operation(&token, "new-lease")
            .unwrap();
        let pairing = Arc::new(Mutex::new(PairingState {
            code: "unused".into(),
            expires: Instant::now(),
            used: true,
            attempts_left: 0,
        }));
        for pending in [true, false] {
            if !pending {
                assert!(activity.lock().unwrap().release_display_operation(
                    generation,
                    &token,
                    "new-lease"
                ));
            }
            let request=format!("POST /session/close HTTP/1.1\r\nAuthorization: Bearer {token}\r\nX-Omaremote-Session: {}\r\nContent-Length: 2\r\n\r\n{{}}","b".repeat(48));
            let mut wire = Wire {
                input: std::io::Cursor::new(request.into_bytes()),
                output: Vec::new(),
            };
            handle(
                &mut wire,
                "unused",
                &activity,
                &pairing,
                Some(&registry),
                None,
            )
            .unwrap();
            let response = String::from_utf8(wire.output).unwrap();
            assert!(response.starts_with("HTTP/1.1 409 Conflict"));
            assert!(response.contains(if pending {
                "session_recovering"
            } else {
                "session_cleanup_complete"
            }));
            if pending {
                let state = activity.lock().unwrap();
                assert!(!state.needs_lock());
                assert!(state.initial_operation_valid(generation, &token, "new-lease"));
            }
        }
    }

    #[test]
    fn fragmented_registration_reaches_authorization() {
        let response =
            exchange(b"POST /register HTTP/1.1\r\nContent-Length: 17\r\n\r\n{\"code\":\"123456\"}");
        assert!(response.starts_with("HTTP/1.1 200 OK"));
        assert!(response.ends_with(r#"{"token":"test-only"}"#));
    }

    #[test]
    fn host_info_endpoint_requires_auth_and_returns_versioned_metadata() {
        let unauthorized = exchange(b"GET /host/info HTTP/1.1\r\n\r\n");
        assert!(unauthorized.starts_with("HTTP/1.1 401 Unauthorized"));
        let authorized =
            exchange(b"GET /host/info HTTP/1.1\r\nAuthorization: Bearer test-only\r\n\r\n");
        assert!(authorized.starts_with("HTTP/1.1 200 OK"));
        let body = authorized.split_once("\r\n\r\n").unwrap().1;
        let value: serde_json::Value = serde_json::from_str(body).unwrap();
        assert_eq!(value["version"], 1);
        assert!(value["os_name"].as_str().is_some_and(|v| !v.is_empty()));
        let wrong_method = exchange(
            b"POST /host/info HTTP/1.1\r\nAuthorization: Bearer test-only\r\nContent-Length: 2\r\n\r\n{}",
        );
        assert!(wrong_method.starts_with("HTTP/1.1 405 Method Not Allowed"));
    }

    #[test]
    fn invalid_quality_profile_is_rejected_before_any_session_is_created() {
        struct Wire {
            input: std::io::Cursor<Vec<u8>>,
            output: Vec<u8>,
        }
        impl Read for Wire {
            fn read(&mut self, bytes: &mut [u8]) -> std::io::Result<usize> {
                self.input.read(bytes)
            }
        }
        impl Write for Wire {
            fn write(&mut self, bytes: &[u8]) -> std::io::Result<usize> {
                self.output.extend_from_slice(bytes);
                Ok(bytes.len())
            }
            fn flush(&mut self) -> std::io::Result<()> {
                Ok(())
            }
        }
        let dir =
            std::env::temp_dir().join(format!("omaremote-quality-test-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let registry = Arc::new(Mutex::new(devices::Registry::new(dir.join("devices.json"))));
        let (_, token) = registry.lock().unwrap().issue("quality-test").unwrap();
        let pairing = Arc::new(Mutex::new(PairingState {
            code: "unused".into(),
            expires: Instant::now(),
            used: true,
            attempts_left: 0,
        }));
        for body in [
            r#"{"video_quality_profile":"lossless"}"#,
            r#"{"video_quality_profile":true}"#,
        ] {
            let request = format!(
                "POST /media/start HTTP/1.1\r\nAuthorization: Bearer {token}\r\nContent-Length: {}\r\n\r\n{body}",
                body.len()
            );
            let mut wire = Wire {
                input: std::io::Cursor::new(request.into_bytes()),
                output: Vec::new(),
            };
            let activity = Arc::new(Mutex::new(session::Session::default()));
            handle(
                &mut wire,
                "unused",
                &activity,
                &pairing,
                Some(&registry),
                None,
            )
            .unwrap();
            let response = String::from_utf8(wire.output).unwrap();
            assert!(response.starts_with("HTTP/1.1 400 Bad Request"));
            assert!(activity.lock().unwrap().display_resource.is_none());
        }
        fs::remove_file(dir.join("devices.json")).unwrap();
        fs::remove_file(dir.join("devices.lock")).unwrap();
        fs::remove_dir(dir).unwrap();
    }

    #[test]
    fn get_cannot_trigger_mutation() {
        for path in ["/input", "/session/close", "/register"] {
            let response = exchange(
                format!("GET {path} HTTP/1.1\r\nAuthorization: Bearer test-only\r\n\r\n")
                    .as_bytes(),
            );
            assert!(response.starts_with("HTTP/1.1 405 Method Not Allowed"));
        }
    }

    #[test]
    fn managed_pointer_uses_rounded_capture_and_logical_geometry() {
        let layout = display::Layout {
            width: 800,
            height: 1200,
            scale: 100,
        };
        assert_eq!(managed_frame_point(150, 150, layout).unwrap(), (200, 200));
        let scaled = display::Layout {
            width: 1110,
            height: 810,
            scale: 150,
        };
        assert_eq!(media::managed_dimensions(scaled).unwrap(), (556, 406));
        assert_eq!(managed_frame_point(555, 405, scaled).unwrap(), (739, 539));
        assert_eq!(
            managed_frame_point(556, 0, scaled).unwrap_err().kind(),
            std::io::ErrorKind::InvalidInput
        );
        assert!(managed_frame_point(0, 406, scaled).is_err());
        let fold = display::Layout {
            width: 2132,
            height: 1920,
            scale: 100,
        };
        assert_eq!(media::managed_dimensions(fold).unwrap(), (1600, 1440));
        assert_eq!(managed_frame_point(1599, 1439, fold).unwrap(), (2131, 1919));
        assert!(managed_frame_point(1600, 1439, fold).is_err());
    }

    #[test]
    fn parses_input_values() {
        assert_eq!(json_number(r#"{"x":12,"y":34}"#, "x").unwrap(), 12);
        assert_eq!(json_signed_number(r#"{"dx":-8}"#, "dx").unwrap(), -8);
        assert_eq!(
            json_string(r#"{"text":"hello\nworld"}"#, "text").unwrap(),
            "hello\nworld"
        );
    }

    #[test]
    fn media_start_policy_defaults_true_and_requires_a_boolean() {
        let default = media_start_request("{}").unwrap();
        assert!(default.1);
        assert!(!default.3);
        assert!(
            media_start_request(r#"{"cursor_tracking":true}"#)
                .unwrap()
                .3
        );
        assert!(media_start_request(r#"{"cursor_tracking":"true"}"#).is_err());
        assert_eq!(default.2, media::VideoQualityProfile::Balanced);
        assert!(
            !media_start_request(r#"{"lock_on_disconnect":false}"#)
                .unwrap()
                .1
        );
        assert_eq!(
            media_start_request(r#"{"video_quality_profile":"save_data"}"#)
                .unwrap()
                .2,
            media::VideoQualityProfile::SaveData
        );
        for body in [
            r#"{"lock_on_disconnect":null}"#,
            r#"{"lock_on_disconnect":"false"}"#,
            r#"{"lock_on_disconnect":0}"#,
            r#"{"lock_on_disconnect":false,"unexpected":true}"#,
            r#"{"video_quality_profile":"lossless"}"#,
            r#"{"video_quality_profile":true}"#,
        ] {
            assert!(media_start_request(body).is_err());
        }
    }

    #[test]
    fn host_info_is_bounded_and_health_advertises_profiles() {
        let value: serde_json::Value = serde_json::from_str(&host_info_json()).unwrap();
        assert_eq!(value["version"], 1);
        assert!(value["os_name"]
            .as_str()
            .is_some_and(|v| !v.is_empty() && v.len() <= 256));
        assert_eq!(value["session"], "hyprland");
        let health: serde_json::Value = serde_json::from_str(&health_json()).unwrap();
        assert_eq!(health["capabilities"]["host_info"], true);
        assert_eq!(
            health["capabilities"]["video_quality_profiles"]
                .as_array()
                .unwrap()
                .len(),
            3
        );
    }

    #[test]
    fn close_policy_is_optional_but_strict_when_present() {
        assert_eq!(close_lock_policy("{}").unwrap(), None);
        assert_eq!(close_lock_policy(r#"{"lock":false}"#).unwrap(), Some(false));
        assert_eq!(close_lock_policy(r#"{"lock":true}"#).unwrap(), Some(true));
        for body in [
            r#"{"lock":null}"#,
            r#"{"lock":"false"}"#,
            r#"{"lock":false,"x":1}"#,
        ] {
            assert!(close_lock_policy(body).is_err());
        }
    }

    #[test]
    fn preserves_quoted_unicode_and_backslashes() {
        let text = "say \"hello\" — 日本語\nC:\\notes\tend";
        let body = serde_json::json!({"text": text}).to_string();
        assert_eq!(json_string(&body, "text").unwrap(), text);
    }

    #[test]
    fn rejects_malformed_fields_before_input_execution() {
        for body in [
            r#"{"x":-1}"#,
            r#"{"x":1.5}"#,
            r#"{"x":"12"}"#,
            r#"{"x":4294967296}"#,
            r#"{"x":1}junk"#,
        ] {
            assert!(json_number(body, "x").is_err());
        }
        assert!(json_signed_number(r#"{"dx":9999999999}"#, "dx").is_err());
        assert!(json_string(r#"{"text":"\u0000"}"#, "text").is_err());
        assert!(handle_input(r#"{"type":"button","button":"invalid"}"#).is_err());
        // A type-shaped substring inside text must never dispatch a command.
        assert!(handle_input(r#"{"text":"\"type\":\"tap\"","x":1,"y":1}"#).is_err());
    }

    #[test]
    fn pairing_is_single_use_and_rejects_wrong_code() {
        let state = Arc::new(Mutex::new(PairingState {
            code: "123456".to_string(),
            expires: Instant::now() + Duration::from_secs(60),
            used: false,
            attempts_left: PAIRING_ATTEMPTS,
        }));
        assert_eq!(
            register_device(r#"{"code":"000000"}"#, "secret", &state),
            Err("pairing_rejected")
        );
        assert_eq!(
            register_device(r#"{"code":"123456"}"#, "secret", &state).unwrap(),
            r#"{"token":"secret"}"#
        );
        assert_eq!(
            register_device(r#"{"code":"123456"}"#, "secret", &state),
            Err("pairing_rejected")
        );
    }
    #[test]
    fn browser_action_rejects_remote_launch_arguments() {
        for body in [
            r#"{"type":"open-browser","url":"about:blank"}"#,
            r#"{"type":"open-browser","command":"arbitrary"}"#,
        ] {
            assert_eq!(
                handle_session_input(body, None).unwrap_err().kind(),
                std::io::ErrorKind::InvalidInput
            );
        }
    }
}
