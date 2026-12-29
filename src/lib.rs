use openidea_plugin::views::{Body, View, ViewEvent, Views};
use openidea_plugin::{host, register_plugin, Error, Invocation, NotificationLevel, Plugin};
use serde_json::{json, Value};
use std::cell::RefCell;
use std::hash::{Hash, Hasher};

const VIEW_ID: &str = "layout-inspector";
const BRIDGE_JAR_BYTES: &[u8] = include_bytes!("../bridge/bridge.jar");
const RAW_CHUNK_CHARS: usize = 1024 * 1024;

struct RelayState {
    child: Option<host::Child>,
    line_buf: String,
    err_tail: String,
    active_view: String,
}

impl Default for RelayState {
    fn default() -> Self {
        Self {
            child: None,
            line_buf: String::new(),
            err_tail: String::new(),
            active_view: VIEW_ID.to_owned(),
        }
    }
}

thread_local! {
    static RELAY: RefCell<RelayState> = RefCell::new(RelayState::default());
}

fn bridge_jar_path() -> Result<String, Error> {
    let dir = host::fs::plugin_dir()?;
    let mut hasher = std::collections::hash_map::DefaultHasher::new();
    BRIDGE_JAR_BYTES.hash(&mut hasher);
    let name = format!("bridge-{:016x}.jar", hasher.finish());
    let sep = if dir.ends_with('/') || dir.ends_with('\\') {
        ""
    } else if dir.contains('/') {
        "/"
    } else {
        "\\"
    };
    let full = format!("{}{}{}", dir, sep, name);
    if host::fs::stat(&full).is_err() {
        host::fs::write_bytes(&full, BRIDGE_JAR_BYTES)?;
    }
    Ok(full)
}

fn friendly_error(e: Error) -> String {
    match e {
        Error::Failed(s) | Error::Invalid(s) => s,
        other => format!("{other:?}"),
    }
}

fn with_state<T>(f: impl FnOnce(&mut RelayState) -> T) -> T {
    RELAY.with(|r| f(&mut r.borrow_mut()))
}

fn emit_to_page(view: &str, value: &Value) {
    let text = value.to_string();
    let _ = host::post_view_message(view, &text);
}

fn forward_raw_line(view: &str, line: &str) {
    let chars: Vec<char> = line.chars().collect();
    if chars.len() <= RAW_CHUNK_CHARS {
        emit_to_page(view, &json!({ "type": "bridge-raw", "text": line }));
        return;
    }
    let chunks: Vec<String> = chars.chunks(RAW_CHUNK_CHARS).map(|c| c.iter().collect()).collect();
    let total = chunks.len();
    for (idx, part) in chunks.into_iter().enumerate() {
        emit_to_page(view, &json!({
            "type": "bridge-raw-part",
            "index": idx,
            "total": total,
            "text": part,
        }));
    }
}

fn drain_child(view: &str) -> Result<bool, Error> {
    let child_opt = with_state(|s| s.child.take());
    let Some(child) = child_opt else {
        return Ok(false);
    };
    let mut new_lines: Vec<String> = Vec::new();
    let mut exited: Option<i32> = None;
    let mut poll_err: Option<Error> = None;

    for _ in 0..24 {
        let chunk = match child.poll(1024 * 1024) {
            Ok(c) => c,
            Err(e) => { poll_err = Some(e); break; }
        };
        let stdout = chunk.stdout;
        let stderr = chunk.stderr;
        let status = chunk.status;
        if !stderr.is_empty() {
            with_state(|s| {
                s.err_tail.push_str(&stderr);
                if s.err_tail.len() > 8192 {
                    let keep = s.err_tail.len() - 8192;
                    s.err_tail = s.err_tail[keep..].to_owned();
                }
            });
        }
        if !stdout.is_empty() {
            with_state(|s| {
                s.line_buf.push_str(&stdout);
                while let Some(pos) = s.line_buf.find('\n') {
                    let mut line: String = s.line_buf.drain(..=pos).collect();
                    if line.ends_with('\n') { line.pop(); }
                    if line.ends_with('\r') { line.pop(); }
                    if !line.trim().is_empty() { new_lines.push(line); }
                }
                if s.line_buf.len() > 32 * 1024 * 1024 {
                    s.line_buf.clear();
                }
            });
        }
        if let Some(code) = status {
            exited = Some(code);
            break;
        }
        if stdout.is_empty() && stderr.is_empty() {
            break;
        }
    }

    if let Some(e) = poll_err {
        with_state(|s| s.child = Some(child));
        return Err(e);
    }

    for line in new_lines {
        forward_raw_line(view, &line);
    }

    if let Some(code) = exited {
        let err_tail = with_state(|s| s.err_tail.clone());
        emit_to_page(view, &json!({
            "type": "wasm-event",
            "event": "bridge-exited",
            "status": code,
            "stderr": err_tail,
        }));
        // Drop handle; process already exited.
        drop(child);
        with_state(|s| s.child = None);
        return Ok(false);
    }

    with_state(|s| s.child = Some(child));
    Ok(true)
}

fn kill_bridge_with_grace(grace_ms: u64) {
    let child = with_state(|s| {
        let c = s.child.take();
        s.line_buf.clear();
        s.err_tail.clear();
        c
    });
    let Some(child) = child else { return; };
    let _ = child.write("{\"id\":\"__wasm_shutdown__\",\"op\":\"shutdown\",\"args\":{}}\n");
    let mut waited = 0;
    while waited < grace_ms {
        match child.poll(262144) {
            Ok(chunk) if chunk.status.is_some() => return,
            Ok(_) => {}
            Err(_) => break,
        }
        std::thread::sleep(std::time::Duration::from_millis(50));
        waited += 50;
    }
    let _ = child.kill();
}

fn kill_bridge() {
    kill_bridge_with_grace(2200);
}

fn setting_string(key: &str) -> Option<String> {
    let raw = host::setting(key)?;
    if let Ok(Value::String(s)) = serde_json::from_str::<Value>(&raw) {
        return Some(s);
    }
    Some(raw)
}

fn java_args(jar_path: &str, runtime_cache: &str) -> Vec<String> {
    let mut args = vec![
        "-Dfile.encoding=UTF-8".to_owned(),
        "-cp".to_owned(),
        jar_path.to_owned(),
        "openidea.layoutinspector.bridge.BridgeLauncher".to_owned(),
        format!("--bridge-jar={jar_path}"),
        format!("--runtime-cache={runtime_cache}"),
    ];
    if let Some(studio) = setting_string("studioHome") {
        let s = studio.trim();
        if !s.is_empty() {
            args.push(format!("--studio={s}"));
        }
    }
    if let Some(adb) = setting_string("adbPath") {
        let s = adb.trim();
        if !s.is_empty() {
            args.push(format!("--adb={s}"));
        }
    }
    args
}

fn ensure_bridge(view: &str) -> Result<(), String> {
    let _ = drain_child(view);
    if with_state(|s| s.child.is_some()) {
        return Ok(());
    }

    let jar = bridge_jar_path().map_err(|e| format!("Failed to extract bridge.jar into plugin data directory: {}", friendly_error(e)))?;
    let sep_pos = jar.rfind(['/', '\\']).unwrap_or(jar.len());
    let runtime_cache = format!("{}/runtime-cache", &jar[..sep_pos]);
    let cmd = host::Command {
        program: "java".to_owned(),
        args: java_args(&jar, &runtime_cache),
        env: Vec::new(),
    };
    let child = host::start(&cmd, None).map_err(|e| {
        let msg = friendly_error(e);
        format!(
            "Failed to start Java bridge (process:java): {msg}. \
             Approve java via command 'Layout Inspector: Approve Java Executable' or choose a java executable \
             (e.g. Android Studio's jbr/bin/java.exe) in Settings > Plugins > Layout Inspector permissions."
        )
    })?;
    with_state(|s| {
        s.child = Some(child);
        s.line_buf.clear();
        s.err_tail.clear();
    });
    Ok(())
}

fn send_to_bridge(view: &str, payload: &str) -> Result<(), String> {
    ensure_bridge(view)?;
    let _ = drain_child(view);
    let line = format!("{}\n", payload.trim_end_matches(['\n', '\r']));
    let write_result = with_state(|s| match &s.child {
        Some(c) => c.write(&line).map_err(friendly_error),
        None => Err("Java bridge is not running".to_owned()),
    });
    match write_result {
        Ok(()) => {
            for _ in 0..4 {
                match drain_child(view) {
                    Ok(true) => {}
                    _ => break,
                }
                std::thread::sleep(std::time::Duration::from_millis(15));
            }
            Ok(())
        }
        Err(msg) => {
            kill_bridge();
            ensure_bridge(view)?;
            with_state(|s| match &s.child {
                Some(c) => c.write(&line).map_err(friendly_error),
                None => Err("Java bridge is not running".to_owned()),
            }).map_err(|e| format!("{msg}; retry failed: {e}"))?;
            Ok(())
        }
    }
}

fn send_failure_response(view: &str, payload: &str, error: &str) {
    let mut id: Value = Value::Null;
    if let Ok(v) = serde_json::from_str::<Value>(payload) {
        if let Some(i) = v.get("id") { id = i.clone(); }
    }
    let resp = json!({ "type": "response", "id": id, "ok": false, "error": error }).to_string();
    forward_raw_line(view, &resp);
}

fn res_entry_name(s: &str) -> &str {
    match s.rfind('/') {
        Some(pos) => &s[pos + 1..],
        None => s,
    }
}

fn locate_in_text(text: &str, id_name: Option<&str>) -> (u32, u32) {
    if let Some(id) = id_name {
        let needles = [format!("@+id/{}", id), format!("@id/{}", id)];
        for (line_idx, line) in text.lines().enumerate() {
            for needle in &needles {
                if let Some(col) = line.find(needle) {
                    return (line_idx as u32, col as u32);
                }
            }
        }
    }
    (0, 0)
}

fn find_source_location(ctx: &Invocation, resource_id: &str, layout_res: &str) -> Result<(String, u32, u32), String> {
    let project = ctx.project().ok_or("Open a project to search layout XML files (and enable project.read for Layout Inspector in Settings › Plugins › Permissions)")?;
    let id_name = if resource_id.is_empty() {
        None
    } else {
        let clean = res_entry_name(resource_id).to_owned();
        if clean.is_empty() { None } else { Some(clean) }
    };

    let mut candidates: Vec<String> = Vec::new();
    if !layout_res.is_empty() {
        let layout_file = res_entry_name(layout_res).to_owned();
        if !layout_file.is_empty() {
            let glob = format!("**/res/layout*/{}.xml", layout_file);
            candidates = project.find_files(&glob, 25).map_err(friendly_error)?;
        }
    }
    if candidates.is_empty() {
        candidates = project.find_files("**/res/layout*/*.xml", 600).map_err(friendly_error)?;
    }

    for path in &candidates {
        if let Ok(text) = project.read_file(path) {
            if let Some(ref id) = id_name {
                if text.contains(&format!("@+id/{}", id)) || text.contains(&format!("@id/{}", id)) {
                    let (line, col) = locate_in_text(&text, Some(id));
                    return Ok((path.clone(), line, col));
                }
            } else if !layout_res.is_empty() {
                return Ok((path.clone(), 0, 0));
            }
        }
    }
    Err("No matching layout XML resource found in the current project".to_owned())
}

#[derive(Default)]
struct AndroidLayoutInspector;

impl Plugin for AndroidLayoutInspector {
    fn deactivate(&mut self) {
        kill_bridge_with_grace(2000);
    }

    fn run_command(&mut self, id: &str, _ctx: &Invocation, _arg: Option<&str>) -> Result<Option<String>, Error> {
        match id {
            "open" => {
                let _ = host::reveal_view(VIEW_ID);
                Ok(None)
            }
            "capture" => {
                let _ = host::reveal_view(VIEW_ID);
                emit_to_page(VIEW_ID, &json!({ "type": "command", "command": "capture" }));
                Ok(None)
            }
            "toggle-live" => {
                let _ = host::reveal_view(VIEW_ID);
                emit_to_page(VIEW_ID, &json!({ "type": "command", "command": "toggle-live" }));
                Ok(None)
            }
            "approve-java" => {
                let current = host::program_state("java", None);
                if matches!(current, Ok(openidea_plugin::ProgramState::Ready)) {
                    kill_bridge();
                    emit_to_page(VIEW_ID, &json!({ "type": "command", "command": "reconnect" }));
                    return Ok(Some("Java is already approved for Layout Inspector; restarting the bridge.".to_owned()));
                }
                if matches!(current, Ok(openidea_plugin::ProgramState::Changed | openidea_plugin::ProgramState::NotGranted)) {
                    let _ = host::open_permissions();
                    return Ok(Some("Review the Java executable on the Permissions page to approve it for Layout Inspector.".to_owned()));
                }
                match host::approve_program("java") {
                    Ok(openidea_plugin::ProgramState::Ready) => {
                        kill_bridge();
                        host::notify(NotificationLevel::Info, "Layout Inspector", "Java executable approved. Restarting Layout Inspector bridge.");
                        emit_to_page(VIEW_ID, &json!({ "type": "command", "command": "reconnect" }));
                        Ok(Some("Java executable approved for Layout Inspector.".to_owned()))
                    }
                    Ok(other) => Ok(Some(format!("Java executable approval state: {other:?}"))),
                    Err(e) => Err(Error::Failed(format!(
                        "Java approval was not completed: {}. You can choose an executable in Settings > Plugins > Layout Inspector permissions.",
                        friendly_error(e)
                    ))),
                }
            }
            _ => Err(Error::NotFound(format!("unknown command: {id}"))),
        }
    }

    fn handle_events(&mut self, _events: &[openidea_plugin::Event], _ctx: &Invocation) {
        let view = with_state(|s| s.active_view.clone());
        let _ = drain_child(&view);
    }
}

impl Views for AndroidLayoutInspector {
    fn render(&mut self, view: &str, _viewport: Option<openidea_plugin::views::Viewport>, _ctx: &Invocation) -> Result<View, Error> {
        with_state(|s| s.active_view = view.to_owned());
        let _ = drain_child(view);
        Ok(View::new(Body::Message("Loading Layout Inspector...".to_owned())))
    }

    fn handle(&mut self, view: &str, event: ViewEvent, ctx: &Invocation) -> Result<(), Error> {
        with_state(|s| s.active_view = view.to_owned());
        let ViewEvent::Message(text) = event else {
            let _ = drain_child(view);
            return Ok(());
        };

        let Ok(msg) = serde_json::from_str::<Value>(&text) else {
            let _ = drain_child(view);
            return Ok(());
        };
        let op = msg.get("op").and_then(Value::as_str).unwrap_or("");
        let req_id = msg.get("reqId").and_then(Value::as_str).map(str::to_owned);
        let reply = |ok: bool, result: Value, err: Option<String>| {
            if let Some(rid) = &req_id {
                emit_to_page(view, &json!({
                    "type": "wasm-reply",
                    "reqId": rid,
                    "ok": ok,
                    "result": result,
                    "error": err,
                }));
            }
        };

        match op {
            "ensure" => {
                match ensure_bridge(view) {
                    Ok(()) => {
                        drain_child(view).ok();
                        reply(true, json!({ "running": true }), None);
                    }
                    Err(e) => reply(false, Value::Null, Some(e)),
                }
            }
            "send" => {
                let payload = msg.get("payload").and_then(Value::as_str).unwrap_or("");
                if payload.is_empty() || payload.len() > 900_000 {
                    reply(false, Value::Null, Some("Invalid or oversized bridge payload".to_owned()));
                    return Ok(());
                }
                match send_to_bridge(view, payload) {
                    Ok(()) => reply(true, Value::Null, None),
                    Err(e) => {
                        send_failure_response(view, payload, &e);
                        reply(false, Value::Null, Some(e));
                    }
                }
            }
            "poll" => {
                if let Err(e) = drain_child(view) {
                    emit_to_page(view, &json!({ "type": "wasm-event", "event": "poll-error", "error": friendly_error(e) }));
                }
            }
            "kill" => {
                kill_bridge();
                emit_to_page(view, &json!({ "type": "wasm-event", "event": "bridge-stopped" }));
                reply(true, Value::Null, None);
            }
            "open-permissions" => match host::open_permissions() {
                Ok(()) => reply(true, Value::Null, None),
                Err(e) => reply(false, Value::Null, Some(friendly_error(e))),
            },
            "open-settings" => match host::open_settings(None) {
                Ok(()) => reply(true, Value::Null, None),
                Err(e) => reply(false, Value::Null, Some(friendly_error(e))),
            },
            "open-source" => {
                let res_id = msg.get("resourceId").and_then(Value::as_str).unwrap_or("");
                let layout_res = msg.get("layoutResource").and_then(Value::as_str).unwrap_or("");
                match find_source_location(ctx, res_id, layout_res) {
                    Ok((path, line, col)) => match host::open_location(&path, line, col) {
                        Ok(()) => reply(true, json!({ "path": path, "line": line }), None),
                        Err(e) => reply(false, Value::Null, Some(friendly_error(e))),
                    },
                    Err(e) => reply(false, Value::Null, Some(e)),
                }
            }
            _ => {
                reply(false, Value::Null, Some(format!("Unknown plugin op: {op}")));
            }
        }

        let _ = drain_child(view);
        Ok(())
    }
}

register_plugin!(AndroidLayoutInspector, views);

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn locate_finds_id_line_and_column() {
        let xml = "<?xml version=\"1.0\"?>\n<LinearLayout>\n  <Button android:id=\"@+id/submit_button\" />\n</LinearLayout>";
        let (l, c) = locate_in_text(xml, Some("submit_button"));
        assert_eq!(l, 2);
        assert!(xml.lines().nth(2).unwrap()[c as usize..].starts_with("@+id/submit_button"));
    }

    #[test]
    fn resource_name_extraction_handles_prefixes() {
        assert_eq!(res_entry_name("@android:id/content"), "content");
        assert_eq!(res_entry_name("@layout/activity_main"), "activity_main");
        assert_eq!(res_entry_name("@id/title"), "title");
    }
}