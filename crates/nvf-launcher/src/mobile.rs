//! Android launcher requests. SAF and HTTPS use Android APIs; the launcher owns decisions and files.

use crate::{catalog, display, launch, news, start, theme};
use fnv_install::{ini_get, ini_set, plugins, EngineHome, GameInstall};
use nvf_settings_layout::menu;
use serde::Deserialize;
use serde_json::{json, Value};
use std::collections::{BTreeMap, HashSet};
use std::path::{Path, PathBuf};

use nvf_settings_layout::MOBILE_TAB;
const TABS: [&str; 5] = ["Gameplay", "Display", MOBILE_TAB, "Graphics", nvf_settings_layout::TWEAKS_TAB];
const IMPORT_FIRST: &str = "Import a complete Fallout: New Vegas folder before starting.";

#[derive(Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
enum Request {
    State,
    ValidateImport { path: PathBuf },
    Start { resume: bool },
    Settings { edits: BTreeMap<String, String> },
    SaveSettings { edits: BTreeMap<String, String> },
    Mods,
    Plugin { name: String, change: PluginChange },
    StageMod { path: PathBuf },
    InstallExtracted { path: PathBuf, name: String },
    ImportMod { path: PathBuf, name: Option<String>, replace: Option<bool> },
    UninstallMod { name: String },
    ToggleMod { name: String },
    MoveMod { name: String, up: bool },
    ModFolder { name: String, change: PluginChange },
    InstallStaged { choices: Option<String> },
    DiscardStaged,
    SortPlugins,
    SetSetting { key: String, value: String },
    SaveStart { fields: start::Fields },
    SetNews { enabled: bool },
    FetchNews,
    CheckUpdate { current: String },
    Countdown { version: String, at: i64, now: i64 },
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum PluginChange { Toggle, Up, Down }

/// Called by the Activity's JNI adapter. Replies contain either `data` or a visible `error`.
pub fn request(home: &Path, text: &str, mut get: impl FnMut(&str) -> Result<String, String>) -> String {
    let home = EngineHome::new(home);
    let result = serde_json::from_str::<Request>(text).map_err(|e| e.to_string())
        .and_then(|r| handle(&home, r, &mut get));
    match result {
        Ok(data) => json!({"data": data}),
        Err(error) => json!({"error": error}),
    }.to_string()
}

fn handle(home: &EngineHome, req: Request, get: &mut impl FnMut(&str) -> Result<String, String>) -> Result<Value, String> {
    let path = home.config_file();
    let ini = if matches!(&req, Request::Countdown { .. } | Request::ValidateImport { .. }) {
        String::new()
    } else {
        match std::fs::read_to_string(&path) {
            Ok(text) => text,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => String::new(),
            Err(e) => return Err(e.to_string()),
        }
    };
    let ready = || launch::game_from_ini(&ini).filter(|game| game.missing_files().is_empty());
    let news_enabled = || ini_get(&ini, "Launcher", "News").is_none_or(|v| v != "0");
    match req {
        Request::State => {
            let game = ready();
            let preview = game.as_ref().and_then(|_| newest_save_preview(home));
            let cont = preview.as_ref().and_then(|p| p.get("name").and_then(Value::as_str).map(str::to_owned));
            Ok(json!({
                "theme": theme::android(), "folder": game.map(|g| g.root),
                "continue": cont,
                "savePreview": preview,
                "newsEnabled": news_enabled(),
            }))
        }
        Request::ValidateImport { path } => {
            let game = GameInstall::open(&path).map_err(|e| e.to_string())?;
            if game.root.canonicalize().map_err(|e| e.to_string())? != path.canonicalize().map_err(|e| e.to_string())? {
                return Err("The copy must contain its own Data directory.".into());
            }
            let missing = game.missing_files();
            if !missing.is_empty() {
                return Err(format!("The copied game is incomplete: {}", missing.join(", ")));
            }
            Ok(Value::Null)
        }
        Request::Start { resume } => {
            let game = ready();
            if !launch::folder_known(game.is_some(), false, None) {
                return Err(IMPORT_FIRST.into());
            }
            let start = if resume {
                let (path, _) = newest_save(home).ok_or("No NVForever save is available to continue.")?;
                launch::Start::Load(path)
            } else {
                launch::Start::MainMenu
            };
            // This selects the platform defaults without recording them as explicit row overrides.
            let mut args = start.args();
            let layers = mods::enabled_mod_layers(home, &ini);
            if layers.is_empty() {
                args.push("--no-mod-layers".into());
            } else {
                for layer in layers {
                    args.push("--mod-layer".into());
                    args.push(layer.to_string_lossy().into_owned());
                }
            }
            args.push("--android-player-start".into());
            Ok(json!(args))
        }
        Request::Settings { edits } => Ok(settings(&path, &ini, &edits)),
        Request::SaveSettings { edits } => {
            let catalog = catalog::Catalog::load_mobile(Some(&path), &TABS);
            for (key, v) in &edits {
                let row = catalog.rows.iter().find(|row| row.key == *key && allowed_row(key)).ok_or("That setting is not available on Android.")?;
                if !safe_value(v) || desktop_choice(key, v) || display::read_only(&row.key) {
                    return Err(format!("{} cannot be written from the Android launcher.", row.label));
                }
            }
            if !edits.is_empty() {
                launch::write_ini(home, false, |text| catalog::with_edits(text, &edits))?;
            }
            Ok(Value::Null)
        }
        Request::Mods => {
            if let Some(game) = ready() {
                plugins::sync(home, &game).map_err(|e| e.to_string())?;
            }
            let list = plugin_list(home)?;
            let ttw = list.entries.iter().find(|p| p.name.eq_ignore_ascii_case(start::TTW_PLUGIN)).map(|p| p.active);
            let problems = ready().map(|g| master_problems(home, &g, &list)).unwrap_or_default();
            let entries: Vec<_> = list.entries.iter().map(|p| {
                let (missing, off) = problems.get(&p.name.to_ascii_lowercase()).cloned().unwrap_or_default();
                json!({"name": p.name, "active": p.active, "missingMasters": missing, "offMasters": off})
            }).collect();
            let overlaps = file_overlaps(home);
            Ok(json!({"fields": start::Fields::read(&ini), "ttw": ttw, "ttwDefaults": start::Fields::ttw(), "entries": entries, "installed": installed_mods(home), "modFolders": mod_folders(home), "overlaps": overlaps}))
        }
        Request::Plugin { name, change } => {
            let game = ready().ok_or(IMPORT_FIRST)?;
            let mut list = plugin_list(home)?;
            let i = list.entries.iter().position(|p| p.name == name).ok_or("The plugin list has changed.")?;
            if name.eq_ignore_ascii_case("FalloutNV.esm") {
                return Err("FalloutNV.esm always loads first.".into());
            }
            if is_official_plugin(&name) {
                return Err("The official game plugins cannot be changed here.".into());
            }
            match change {
                PluginChange::Toggle => {
                    let rows = mods::load_mod_rows(home, &ini);
                    if !list.entries[i].active && mods::plugin_only_in_disabled_folder(home, Some(&game), &rows, &name) {
                        return Err(format!("Enable the mod folder holding {name} before turning this plugin on."));
                    }
                    list.entries[i].active = !list.entries[i].active;
                }
                PluginChange::Up if i > 0 && !list.entries[i - 1].name.eq_ignore_ascii_case("FalloutNV.esm") => list.entries.swap(i - 1, i),
                PluginChange::Down if i + 1 < list.entries.len() && !list.entries[i + 1].name.eq_ignore_ascii_case("FalloutNV.esm") => list.entries.swap(i, i + 1),
                _ => return Ok(Value::Null),
            }
            let path = home.plugins_file();
            fnv_install::guard_write(&path, Some(&game)).map_err(|e| e.to_string())?;
            fnv_install::write_whole(&path, list.to_text().as_bytes()).map_err(|e| e.to_string())?;
            Ok(Value::Null)
        }
        Request::StageMod { path } => stage_mod(home, &path),
        Request::InstallExtracted { path, name } => install_extracted(home, &path, &name),
        Request::ImportMod { path, name, replace } => {
            let game = launch::game_from_ini(&ini);
            let (mod_name, plugins) = mods::import_mod(home, game.as_ref(), &ini, &path, name.as_deref(), replace.unwrap_or(false))?;
            Ok(json!({"name": mod_name, "plugins": plugins}))
        }
        Request::UninstallMod { name } => uninstall_mod(home, &name),
        Request::ToggleMod { name } => toggle_mod(home, &name),
        Request::MoveMod { name, up } => move_mod(home, &name, up),
        Request::ModFolder { name, change } => {
            let game = ready();
            let mut rows = mods::load_mod_rows(home, &ini);
            let Some(i) = rows.iter().position(|r| !r.separator && r.name.eq_ignore_ascii_case(&name)) else {
                return Err("The mod folder list has changed.".into());
            };
            let folder_name = rows[i].name.clone();
            let mut toggled_to: Option<bool> = None;
            match change {
                PluginChange::Toggle => {
                    rows[i].on = !rows[i].on;
                    toggled_to = Some(rows[i].on);
                }
                PluginChange::Up => {
                    if let Some(prev) = (0..i).rev().find(|&j| !rows[j].separator) {
                        rows.swap(prev, i);
                    } else {
                        return Ok(Value::Null);
                    }
                }
                PluginChange::Down => {
                    if let Some(next) = ((i + 1)..rows.len()).find(|&j| !rows[j].separator) {
                        rows.swap(i, next);
                    } else {
                        return Ok(Value::Null);
                    }
                }
            }
            mods::write_mod_order(home, game.as_ref(), &rows)?;
            match toggled_to {
                Some(false) => {
                    mods::deactivate_disabled_folder_plugins(home, game.as_ref(), &rows)?;
                }
                Some(true) => {
                    if let Some(g) = game.as_ref() {
                        plugins::sync(home, g).map_err(|e| e.to_string())?;
                    }
                    mods::activate_folder_plugins(home, game.as_ref(), &folder_name)?;
                }
                None => {}
            }
            Ok(Value::Null)
        }
        Request::InstallStaged { choices } => install_staged(home, choices.as_deref()),
        Request::DiscardStaged => { discard_staged(); Ok(Value::Null) }
        Request::SortPlugins => sort_plugins_action(home),
        Request::SetSetting { key, value } => set_setting(home, &key, &value),
        Request::SaveStart { fields } => {
            if !safe_value(&fields.quest) || !safe_value(&fields.film) {
                return Err("Use a single line per start setting.".into());
            }
            launch::write_ini(home, false, |text| fields.write(&text))?;
            Ok(Value::Null)
        }
        Request::SetNews { enabled } => {
            launch::write_ini(home, false, |text| ini_set(&text, "Launcher", "News", if enabled { "1" } else { "0" }))?;
            Ok(Value::Null)
        }
        Request::FetchNews => {
            if !news_enabled() {
                return Ok(json!({"posts": [], "source": "News fetching is off"}));
            }
            let cache = home.cache();
            let (posts, source) = match news::select_posts(get(news::SITE_NEWS), || get(news::RELEASES)) {
                Ok((posts, source)) => {
                    news::save_cache(&cache, &posts);
                    (posts, source)
                }
                Err(_) => (news::load_cache(&cache), news::Source::Cache),
            };
            let next = get(news::SITE_CONFIG).ok().and_then(|js| news::parse_next_release(&js));
            let source = match source {
                news::Source::Site => "From nv-forever.com",
                news::Source::Releases => "Release notes from GitHub",
                news::Source::Cache => "Offline · saved posts",
            };
            let posts: Vec<_> = posts.iter().map(|p| json!({"title": p.title, "body": p.body, "date": p.shown_date(), "author": p.author, "url": p.url})).collect();
            Ok(json!({"posts": posts, "source": source, "next": next.and_then(|n| n.at.map(|at| json!({"version": n.version, "at": at})))}))
        }
        Request::CheckUpdate { current } => check_update(&current, get),
        Request::Countdown { version, at, now } => Ok(json!(if at > now {
            format!("{version} · {}", news::countdown_text(at.saturating_sub(now)))
        } else { String::new() })),
    }
}

const REPO_DOWNLOADS: &str = "https://github.com/LootJunkieAzza/NVForever/releases/download/";
const CHECKSUMS_NAME: &str = "SHA256SUMS.txt";

fn safe_component(s: &str) -> bool {
    !s.is_empty() && s != "." && s != ".." && s.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-'))
}

fn repo_asset_url(url: &str, tag: &str, name: &str) -> bool {
    safe_component(tag)
        && safe_component(name)
        && url.strip_prefix(REPO_DOWNLOADS)
            .and_then(|rest| rest.strip_prefix(tag))
            .and_then(|rest| rest.strip_prefix('/'))
            .is_some_and(|file| file == name)
}

fn checksum_for(sums: &str, name: &str) -> Option<String> {
    sums.lines().find_map(|line| {
        let (hash, rest) = line.trim().split_once(char::is_whitespace)?;
        let file = rest.trim_start();
        let file = file.strip_prefix('*').unwrap_or(file);
        (file == name && hash.len() == 64 && hash.bytes().all(|b| b.is_ascii_hexdigit()))
            .then(|| hash.to_ascii_lowercase())
    })
}

/// Compare Android launcher version strings, treating `-android-r<N>` as a
/// post-release Android revision above the base release (`0.7.0-android-r10` > `v0.7.0`,
/// and `0.7.0-android-r10` > `0.7.0-android-r9`), while preserving SemVer ordering for
/// ordinary pre-releases (`0.9.0-rc.1` < `0.9.0`) and core version numbers (`0.7.1` > `0.7.0-android-r10`).
pub(crate) fn cmp_versions(a: &str, b: &str) -> std::cmp::Ordering {
    fn split_android_rev(v: &str) -> (&str, Option<u64>) {
        let trimmed = v.trim();
        let no_build = trimmed.split('+').next().unwrap_or(trimmed);
        if let Some((base, rev_str)) = no_build.rsplit_once("-android-r") {
            if let Ok(rev) = rev_str.parse::<u64>() {
                return (base, Some(rev));
            }
        }
        (no_build, None)
    }
    let (a_base, a_rev) = split_android_rev(a);
    let (b_base, b_rev) = split_android_rev(b);
    let base_ord = news::cmp_versions(a_base, b_base);
    if base_ord.is_ne() {
        return base_ord;
    }
    match (a_rev, b_rev) {
        (None, None) => std::cmp::Ordering::Equal,
        (Some(_), None) => std::cmp::Ordering::Greater,
        (None, Some(_)) => std::cmp::Ordering::Less,
        (Some(x), Some(y)) => x.cmp(&y),
    }
}

fn is_newer(a: &str, b: &str) -> bool {
    cmp_versions(a, b) == std::cmp::Ordering::Greater
}

fn newest(list: Vec<news::Latest>) -> Option<news::Latest> {
    list.into_iter().max_by(|a, b| cmp_versions(&a.version, &b.version))
}

/// Select the ARM64 Android `.apk` candidate from a release's assets by filename and
/// repository URL, refusing names containing `unsigned`, `x86`, or `armeabi` and
/// off-repository download URLs. Cryptographic signing-certificate verification runs
/// in Android (`MobileLauncher` + `UpdatePolicy.verifyApkMetadata`) before installer handoff.
fn select_android_apk<'a>(assets: &'a [news::Asset], tag: &str) -> Option<&'a news::Asset> {
    let candidates: Vec<&news::Asset> = assets.iter().filter(|a| {
        let lower = a.name.to_ascii_lowercase();
        lower.ends_with(".apk")
            && !lower.contains("unsigned")
            && !lower.contains("x86")
            && !lower.contains("armeabi")
            && repo_asset_url(&a.browser_download_url, tag, &a.name)
    }).collect();
    let is_arm64 = |name: &str| {
        let lower = name.to_ascii_lowercase();
        lower.contains("arm64") || lower.contains("aarch64")
    };
    candidates.iter().copied().find(|a| is_arm64(&a.name))
        .or_else(|| (candidates.len() == 1).then(|| candidates[0]))
}

fn check_update(current: &str, get: &mut impl FnMut(&str) -> Result<String, String>) -> Result<Value, String> {
    let text = get(news::RELEASES)?;
    let releases = news::parse_release_list(&text)?;
    let Some(latest) = newest(releases) else {
        return Ok(json!({"available": false, "current": current}));
    };
    if !is_newer(&latest.version, current) {
        return Ok(json!({
            "available": false,
            "current": current,
            "version": latest.version,
            "tag": latest.tag,
        }));
    }
    let asset = select_android_apk(&latest.assets, &latest.tag).and_then(|apk| {
        // Always fail closed (matching desktop `update.rs`): direct in-app APK download
        // requires a published `SHA256SUMS.txt` on the same repository release with a valid
        // 64-hex-char entry for the selected APK. Otherwise omit `asset` so the launcher
        // offers only "Open release page" in the browser instead of an unverified download.
        let sums = latest.assets.iter().find(|a| a.name == CHECKSUMS_NAME)?;
        if !repo_asset_url(&sums.browser_download_url, &latest.tag, CHECKSUMS_NAME) {
            return None;
        }
        let body = get(&sums.browser_download_url).ok()?;
        let sha256 = checksum_for(&body, &apk.name)?;
        Some(json!({
            "name": apk.name,
            "url": apk.browser_download_url,
            "size": apk.size,
            "sha256": sha256,
        }))
    });
    Ok(json!({
        "available": true,
        "current": current,
        "version": latest.version,
        "tag": latest.tag,
        "url": latest.url,
        "notes": latest.notes,
        "asset": asset,
    }))
}

fn newest_save(home: &EngineHome) -> Option<(PathBuf, String)> {
    fnv_save::list(&home.saves()).into_iter().next().map(|(path, header)| (path, header.player_name))
}

fn format_playtime(play_seconds: f64) -> String {
    if !play_seconds.is_finite() || play_seconds <= 0.0 {
        return "< 1m".into();
    }
    let total_minutes = (play_seconds / 60.0).floor() as u64;
    if total_minutes == 0 {
        return "< 1m".into();
    }
    let hours = total_minutes / 60;
    let minutes = total_minutes % 60;
    if hours > 0 {
        format!("{hours}h {minutes}m")
    } else {
        format!("{minutes}m")
    }
}

fn base64_encode(bytes: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for chunk in bytes.chunks(3) {
        let b0 = u32::from(chunk[0]);
        let b1 = chunk.get(1).copied().map_or(0, u32::from);
        let b2 = chunk.get(2).copied().map_or(0, u32::from);
        let triple = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[((triple >> 18) & 0x3f) as usize] as char);
        out.push(TABLE[((triple >> 12) & 0x3f) as usize] as char);
        out.push(if chunk.len() > 1 { TABLE[((triple >> 6) & 0x3f) as usize] as char } else { '=' });
        out.push(if chunk.len() > 2 { TABLE[(triple & 0x3f) as usize] as char } else { '=' });
    }
    out
}

/// Metadata and base64-encoded PNG thumbnail for the newest save, used by the
/// Android launcher's Continue preview card.
fn newest_save_preview(home: &EngineHome) -> Option<Value> {
    let (path, hd) = fnv_save::list(&home.saves()).into_iter().next()?;
    let name = if hd.player_name.trim().is_empty() {
        path.file_stem().unwrap_or_default().to_string_lossy().into_owned()
    } else {
        hd.player_name.clone()
    };
    let location = hd.location.trim();
    let shown_location = if location.is_empty() || location == "Unnamed" { "" } else { location };
    let playtime = format_playtime(hd.play_seconds);
    let mut parts = vec![format!("Level {}", hd.level)];
    if !shown_location.is_empty() {
        parts.push(shown_location.to_string());
    }
    parts.push(playtime.clone());
    let detail = parts.join(" · ");
    let shot = fnv_save::read_header(&path)
        .ok()
        .map(|s| s.shot)
        .filter(|s| !s.is_empty())
        .map(|bytes| base64_encode(&bytes));
    Some(json!({
        "name": name,
        "level": hd.level,
        "location": shown_location,
        "playSeconds": hd.play_seconds,
        "playtime": playtime,
        "detail": detail,
        "shotBase64": shot,
    }))
}

/// Per plugin (lower-case name), the masters it lists that are not installed (`.0`) and the ones that
/// are installed but switched off (`.1`). Read from each plugin's own header, so installing the
/// missing master and refreshing the list (a sort does) clears the entry. Official plugins are not checked.
fn master_problems(
    home: &EngineHome,
    game: &fnv_install::GameInstall,
    list: &plugins::PluginList,
) -> std::collections::HashMap<String, (Vec<String>, Vec<String>)> {
    let mods = home.mods();
    let mut out = std::collections::HashMap::new();
    for entry in &list.entries {
        if is_official_plugin(&entry.name) {
            continue;
        }
        let Some(path) = find_plugin(&mods, &entry.name).or_else(|| game.data_file(&entry.name)) else { continue };
        let (mut missing, mut off) = (Vec::new(), Vec::new());
        for master in plugins::master_names(&path) {
            match list.entries.iter().find(|e| e.name.eq_ignore_ascii_case(&master)) {
                None => missing.push(master),
                Some(m) if !m.active && !is_official_plugin(&m.name) => off.push(master),
                Some(_) => {}
            }
        }
        if !missing.is_empty() || !off.is_empty() {
            out.insert(entry.name.to_ascii_lowercase(), (missing, off));
        }
    }
    out
}

fn plugin_list(home: &EngineHome) -> Result<plugins::PluginList, String> {
    match std::fs::read_to_string(home.plugins_file()) {
        Ok(text) => Ok(plugins::PluginList::parse(&text)),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(plugins::PluginList::default()),
        Err(e) => Err(e.to_string()),
    }
}

fn safe_value(value: &str) -> bool {
    !value.contains(['\n', '\r', '\0'])
}

fn allowed_row(key: &str) -> bool {
    // Android has no player-report controls. Desktop controls and in-game
    // actions do not represent editable Android INI settings. Split screen
    // (`split-layout`) shares a desktop screen between two windows: desktop only. The GPU
    // row (#6636) chooses among a desktop's graphics cards.
    !matches!(key, "monitor" | "gpu" | "resolution" | "borderless" | "split-layout" | "dlss-model" | "frame-generation-frames"
        | "send-reports" | "reports-delete" | "touch-layout-editor-v1" | "touch-practice-v1"
        | "touch-tray-editor-v1" | "mobile-thermal-status")
}

fn desktop_choice(key: &str, value: &str) -> bool {
    let v = value.to_ascii_lowercase();
    matches!(key, "upscaler" | "frame-generation") && (v.contains("dlss") || v.contains("metalfx"))
}

fn display_choices(key: &str, home: &Path) -> Option<Vec<display::Choice>> {
    match key {
        "language" => Some(display::language_choices(&[home.join("lang")])),
        k => display::common_choices(k),
    }
}

fn settings(path: &Path, ini: &str, edits: &BTreeMap<String, String>) -> Value {
    let catalog = catalog::Catalog::load_mobile(Some(path), &TABS);
    let home = path.parent().unwrap_or(path);
    let stored = catalog::stored_rows(ini);
    let current = |key: &str| edits.get(key).or_else(|| stored.get(key)).map(String::as_str);
    let holds = |rule: &menu::Rule| {
        let parent = catalog.rows.iter().find(|row| row.key == rule.parent);
        let kind = parent.and_then(|row| row.kind.as_ref());
        let device;
        let value = if rule.parent == nvf_settings_layout::DEVICE_ROW {
            device = ini_get(ini, "Controls", "Input Device").unwrap_or_default();
            &device
        } else if let Some(v) = current(&rule.parent).or_else(|| parent.and_then(|r| r.default.as_deref())) {
            v
        } else {
            return true;
        };
        let name = display_choices(&rule.parent, home).and_then(|l| l.into_iter().find(|c| c.stored == value));
        catalog::rule_holds(rule, kind, value.trim(), name.as_ref().map_or(value, |c| &c.label).trim())
    };
    let rows: Vec<_> = catalog.rows.iter().filter(|r| allowed_row(&r.key)
        && (!r.unlisted || stored.contains_key(&r.key))
        && r.shown_with.as_ref().is_none_or(holds)
        && display::colour_of_part(&r.key).is_none_or(|key| current(key).is_some_and(|v| v.eq_ignore_ascii_case(display::CUSTOM))))
        .map(|r| {
            let value = current(&r.key).or(r.default.as_deref()).unwrap_or_default();
            let kind = control(r, value, home);
            let reason = r.needs.iter().find(|rule| !holds(rule)).map(|rule| rule.why.as_str());
            json!({"key": r.key, "label": r.label, "tab": r.tab, "heading": r.heading, "note": r.note,
                "value": catalog::list_value(&r.key, value), "control": kind, "reason": reason,
                "readOnly": display::read_only(&r.key)})
        }).collect();
    let mut tabs = catalog.tabs;
    if !tabs.iter().any(|(name, _)| name == MOBILE_TAB) {
        let index = tabs.iter().position(|(name, _)| name == "Graphics").unwrap_or(tabs.len());
        tabs.insert(index, (MOBILE_TAB.into(), MOBILE_TAB.into()));
    }
    json!({"rows": rows, "tabs": tabs})
}

fn control(row: &catalog::Row, value: &str, home: &Path) -> Value {
    let key = &row.key;
    match &row.kind {
        Some(k @ menu::Kind::Slider { .. }) if key != "frame-cap" && (value.is_empty() || value.parse::<f32>().is_ok()) => return json!(k),
        Some(k @ menu::Kind::Switch) => return json!(k),
        Some(menu::Kind::List { choices }) if !choices.is_empty() && !matches!(key.as_str(), "display-sync" | "language" | "frame-cap" | "frame-generation" | "physics-rate" | "fps-counter-low") => {
            let choices: Vec<_> = choices.iter().filter(|c| !desktop_choice(key, &c.name)).collect();
            return json!({"type": "list", "choices": choices});
        }
        _ => {}
    }
    if let Some(choices) = display_choices(key, home) {
        let choices: Vec<_> = choices.into_iter().filter(|c| !desktop_choice(key, &c.stored))
            .map(|c| json!({"name": c.stored, "label": c.label})).collect();
        return json!({"type": "list", "choices": choices});
    }
    if let Some(names) = catalog::list_choices().get(key.as_str()) {
        let choices: Vec<_> = names.iter().map(|name| json!({"name": name, "label": name})).collect();
        return json!({"type": "list", "choices": choices});
    }
    let words = match key.as_str() {
        // Android expands menu scale and barter/repair/workbench readability up to 200%.
        "menu-scale" => Some((0..16).map(|i| format!("{}%", 50 + 10 * i)).collect()),
        "barter-menu-size-v1" | "repair-menu-size-v1" | "workbench-menu-size-v1" => {
            Some((0..31).map(|i| format!("{}%", 50 + 5 * i)).collect())
        }
        _ => display::steps(key)
            .or_else(|| catalog::step_words().get(key.as_str()).map(|words| words.iter().map(|s| s.to_string()).collect())),
    };
    if let Some(words) = words {
        let step = 1.0 / (words.len() - 1) as f32;
        let steps: Vec<_> = words.iter().enumerate().map(|(i, label)| json!({"value": i as f32 * step, "label": label})).collect();
        return json!({"type": "slider", "min": 0, "step": step, "steps": steps});
    }
    match catalog::Kind::of_value(value) {
        catalog::Kind::Switch => json!({"type": "switch"}),
        catalog::Kind::Slider => json!({"type": "slider", "min": 0, "step": 0.01}),
        catalog::Kind::Text => json!({"type": "text"}),
    }
}

mod mods;
#[cfg(test)]
mod tests;


// FOMod staging is currently desktop-only (eframe/zip/tar). Mobile returns a clear message.
fn stage_mod(_home: &EngineHome, _path: &Path) -> Result<Value, String> {
    Err("Mod archive staging is not yet available in the mobile build. Full FOMod support requires a mobile-friendly extractor.".into())
}

fn install_staged(_home: &EngineHome, _choices: Option<&str>) -> Result<Value, String> {
    Err("No mod is staged.".into())
}

fn discard_staged() {}

fn sort_plugins_action(home: &EngineHome) -> Result<Value, String> {
    let game = launch::game_from_ini(&std::fs::read_to_string(home.config_file()).unwrap_or_default())
        .ok_or(IMPORT_FIRST)?;
    let mut list = plugin_list(home)?;
    let mods = home.mods();
    // Master-based topological sort: a plugin loads after every master it lists.
    // Official plugins stay in their original relative order at the front.
    let mut order: Vec<String> = list.entries.iter().map(|e| e.name.clone()).collect();
    let mut masters_of: std::collections::HashMap<String, Vec<String>> = std::collections::HashMap::new();
    for name in &order {
        let path = find_plugin(&mods, name).or_else(|| game.data_file(name));
        let masters = path.as_ref().map(|p| plugins::master_names(p)).unwrap_or_default();
        masters_of.insert(name.to_ascii_lowercase(), masters);
    }
    let is_official = |n: &str| {
        matches!(n.to_ascii_lowercase().as_str(),
            "falloutnv.esm" | "deadmoney.esm" | "honesthearts.esm" |
            "oldworldblues.esm" | "lonesomeroad.esm" | "gunrunnersarsenal.esm")
    };
    // Stable: keep original order except to satisfy master-before-dependent.
    let mut changed = true;
    let mut passes = 0;
    while changed && passes < order.len() + 1 {
        changed = false;
        passes += 1;
        for i in 0..order.len() {
            let name = order[i].clone();
            if is_official(&name) { continue; }
            let masters = masters_of.get(&name.to_ascii_lowercase()).cloned().unwrap_or_default();
            for master in &masters {
                if let Some(mi) = order.iter().position(|n| n.eq_ignore_ascii_case(master)) {
                    if mi > i {
                        // Move this plugin to just after its master.
                        let item = order.remove(i);
                        let new_mi = order.iter().position(|n| n.eq_ignore_ascii_case(master)).unwrap();
                        order.insert(new_mi + 1, item);
                        changed = true;
                        break;
                    }
                }
            }
            if changed { break; }
        }
    }
    // Small embedded New Vegas rules: plugin must load after the listed ones.
    // Applied after the master sort; ignored if the target is missing.
    const NV_RULES: &[(&str, &[&str])] = &[
        ("HonestHearts.esm", &["DeadMoney.esm"]),
        ("OldWorldBlues.esm", &["DeadMoney.esm", "HonestHearts.esm"]),
        ("LonesomeRoad.esm", &["DeadMoney.esm", "HonestHearts.esm", "OldWorldBlues.esm"]),
        ("GunRunnersArsenal.esm", &["DeadMoney.esm", "HonestHearts.esm", "OldWorldBlues.esm", "LonesomeRoad.esm"]),
        ("CaravanPack.esm", &["DeadMoney.esm", "GunRunnersArsenal.esm", "HonestHearts.esm", "LonesomeRoad.esm", "OldWorldBlues.esm"]),
        ("ClassicPack.esm", &["DeadMoney.esm", "GunRunnersArsenal.esm", "HonestHearts.esm", "LonesomeRoad.esm", "OldWorldBlues.esm"]),
        ("MercenaryPack.esm", &["ClassicPack.esm"]),
        ("TribalPack.esm", &["ClassicPack.esm", "MercenaryPack.esm"]),
        ("PUPFNV.esm", &["NOPE.esm", "Unofficial Patch NVSE Plus.esp", "YUP - Base Game + All DLC.esm", "YUPDate.esm"]),
        ("Unofficial Patch NVSE Plus.esp", &["NOPE.esm", "YUP - Base Game + All DLC.esm"]),
        ("YUP - Honest Hearts.esm", &["YUP - Dead Money.esm"]),
        ("YUP - Old World Blues.esm", &["YUP - Dead Money.esm", "YUP - Honest Hearts.esm"]),
        ("YUP - Lonesome Road.esm", &["YUP - Dead Money.esm", "YUP - Honest Hearts.esm", "YUP - Old World Blues.esm"]),
        ("YUP - Gun Runners Arsenal.esm", &["YUP - Lonesome Road.esm"]),
        ("Placement Fixes.esm", &["Landscape Disposition Fix.esm", "Landscape Texture Improvements.esm", "Landscape Texture Improvements TTW.esm", "Landscape Texture Improvements - YUP Patch.esm"]),
        ("Strip Lights Region Fix.esm", &["TaleOfTwoWastelands.esm", "NOPE.esm", "YUP - Base Game + All DLC.esm", "YUPTTW.esm"]),
        ("Strip Lights Region Fix - *.esp", &["Strip Lights Region Fix.esp"]),
        ("FNV_Optimization.esm", &["AWorldOfPain(Preview).esm", "Masters of the Madre.esm", "OliverSwanickFollower.esp", "TGDLCIO.esm", "vault22FloralOverhaul.esm"]),
        ("Bashed Patch*.esp", &["FNVMerged.esp", "MergedPatch.esp"]),
        ("Smashed Patch.esp", &["TES5Merged.esp"]),
        ("HighPriorityLOD.esp", &["FNVLODGen.esp", "VNV LOD Plugins.esp"]),
        ("HighPriorityLOD_FreesideOpen.esp", &["HighPriorityLOD.esp"]),
        ("HighPriorityLOD_PerformanceTitans.esp", &["HighPriorityLOD.esp"]),
        ("HighPriorityLOD_RemasteredQuaries.esp", &["HighPriorityLOD.esp"]),
        ("HighPriorityLOD_RevisedMojave.esp", &["HighPriorityLOD.esp"]),
        ("HighPriorityLOD_TTW.esp", &["HighPriorityLOD.esp"]),
        ("HighPriorityLOD_RevisedMojave.esp", &["VNV LOD Plugins.esp"]),
        ("TreeLOD_Vanilla.esp", &["FNVLODGen.esp", "HighPriorityLOD.esp", "HighPriorityLOD_TTW.esp", "VNV LOD Plugins.esp"]),
        ("TreeLOD_MFO.esp", &["FNVLODGen.esp", "HighPriorityLOD.esp", "HighPriorityLOD_TTW.esp", "VNV LOD Plugins.esp"]),
        ("VNV LOD Plugins.esp", &["FNVLODGen.esp"]),
        ("EVE FNV - ALL DLC.esp", &["Improved Sound FX.esp"]),
        ("Book of Steel.esp", &["Boacombat2glove", "boa ncrpahelmet.esp"]),
        ("PAVE_NV.esp", &["boa ncrpahelmet.esp", "Book of Steel.esp", "fixy crap ttw.esp", "fixy crap ue.esp"]),
        ("PAVE_NV_TTW.esp", &["boa ncrpahelmet.esp", "Book of Steel.esp", "fixy crap ttw.esp", "fixy crap ue.esp"]),
        ("FNV Realistic Wasteland Lighting - Darker Nights.esp", &["FNV Realistic Wasteland Lighting - Full.esp", "FNV Realistic Wasteland Lighting - No DLC.esp"]),
        ("Weathers Revised.esp", &["Perfect Skies.esp"]),
        ("ILO - Dead Money.esp", &["ILO - Fallout New Vegas.esp"]),
        ("ILO - Honest Hearts.esp", &["ILO - Fallout New Vegas.esp"]),
        ("ILO - Old World Blues.esp", &["ILO - Fallout New Vegas.esp"]),
        ("ILO - Lonesome Road.esp", &["ILO - Fallout New Vegas.esp"]),
        ("ILO - A World of Pain.esp", &["ILO - Fallout New Vegas.esp", "Interior Lighting Overhaul - Ultimate Edition.esp"]),
        ("ILO - D.E.I.M.O.S.esp", &["ILO - Fallout New Vegas.esp", "Interior Lighting Overhaul - Ultimate Edition.esp"]),
        ("ILO - GS Shack.esp", &["ILO - Fallout New Vegas.esp", "Interior Lighting Overhaul - Ultimate Edition.esp"]),
        ("ILO - New Vegas Bounties.esp", &["ILO - Fallout New Vegas.esp", "Interior Lighting Overhaul - Ultimate Edition.esp"]),
        ("ILO - New Vegas Bounties II.esp", &["ILO - Fallout New Vegas.esp", "Interior Lighting Overhaul - Ultimate Edition.esp"]),
        ("ILO - NVInteriors Project.esp", &["ILO - Fallout New Vegas.esp", "Interior Lighting Overhaul - Ultimate Edition.esp"]),
        ("ILO - NVInteriors Project - AWOP.esp", &["ILO - Fallout New Vegas.esp", "Interior Lighting Overhaul - Ultimate Edition.esp"]),
        ("ILO - Project Reality Patch.esp", &["ILO - Fallout New Vegas.esp", "Interior Lighting Overhaul - Ultimate Edition.esp"]),
        ("ILO - Tale of Two Wastelands.esp", &["ILO - Fallout New Vegas.esp", "Interior Lighting Overhaul - Ultimate Edition.esp"]),
        ("Lucky 38 Lights Redone.esp", &["Strip Lights Region Fix.esp"]),
        ("True Weathers TTW.esp", &["DNWeathers.esp"]),
        ("T4-plugin.esp", &["TribalFixes.esp"]),
        ("Landscape Disposition Fix.esm", &["Landscape Texture Improvements.esm", "Landscape Texture Improvements TTW.esm", "Landscape Texture Improvements - YUP Patch.esm"]),
        ("Landscape Texture Improvements - AWOLP Patch.esm", &["A World of Pain Revised.esm"]),
        ("Landscape Texture Improvements - NVLORR Patch.esm", &["New Vegas Landscape Overhaul.esm"]),
        ("AGE - Anchorage Gear Extension.esp", &["DelayDLCRedux.esp", "FafnirUniqueTTWOverhaul.esp"]),
        ("AguaFria.esm", &["ExtraGoodies.esp", "Goodies.esp"]),
        ("Dead Hand.esm", &["Goodies.esp", "ExtraGoodies.esp", "Leveled DLC Delay.esm"]),
        ("FlashlightNVSE.esp", &["Pip-Boy Light - Amber.esp", "Pip-Boy Light - Blue.esp", "Pip-Boy Light - Green.esp", "Pip-Boy Light - Vanilla.esp", "Pip-Boy Light - White.esp"]),
        ("Vanilla Enhancements.esm", &["d20Consistency.esm"]),
        ("Wastelands Improvements Collection.esm", &["d20Consistency.esm"]),
        ("NewVegasBountiesIII.esp", &["NewVegasBounties.esp", "NewVegasBountiesII.esp"]),
        ("NewVegasKiller.esm", &["NewVegasBounties.esm"]),
        ("TheInheritance.esp", &["NewVegasBounties.esp", "NewVegasBountiesII.esp"]),
        ("A Crime Against Nature.esp", &["Cannibal Reborn.esp"]),
        ("MMM-CCARC-TTW.esp", &["1nivVSLArmors.esp", "Classic Combat Armor Replacer Redux TTW.esp", "Enclave and BoS Classic Combat Armor .esp"]),
        ("Big Town Extensions.esm", &["AWorldOfPainFO3.esm"]),
        ("NewCalifornia.esm", &["CaravanPack.esm", "ClassicPack.esm", "DeadMoney.esm", "GunRunnersArsenal.esm", "HonestHearts.esm", "LonesomeRoad.esm", "MercenaryPack.esm", "NOPE.esm", "OldWorldBlues.esm", "TribalPack.esm", "YUP - Base Game.esm", "YUP - Base Game + All DLC.esm"]),
        ("The Megaton Walkway - TTW.esm", &["Expanded Megaton House - TTW.esp"]),
        ("Simple Open Strip.esm", &["Lightweight Strip Overhaul.esm"]),
        ("ATMOS - Atmospheric Lighting Tweaks Patch.esp", &["Atmospheric Lighting Tweaks TTW.esp"]),
        ("TaleOfTwoWastelands.esm", &["CaravanPack.esm", "ClassicPack.esm", "MercenaryPack.esm", "TribalPack.esm"]),
        ("Fallout3.esm", &["GunRunnersArsenal.esm"]),
        ("BrokenSteel.esm", &["Anchorage.esm", "ThePitt.esm"]),
        ("PointLookout.esm", &["Anchorage.esm", "BrokenSteel.esm", "ThePitt.esm"]),
        ("ThePitt.esm", &["Anchorage.esm"]),
        ("Zeta.esm", &["Anchorage.esm", "BrokenSteel.esm", "PointLookout.esm", "ThePitt.esm"]),
        ("FCOMaster.esm", &["ProjectBrazil.esm"]),
        ("TTWInteriorsProject_Combo.esm", &["AWorldOfPainFO3.esm", "MothershipZetaRehaul.esm"]),
        ("jsawyer.esp", &["YUP - NPC Fixes (Base Game + All DLC).esp", "TTW_AnchorageCustomization.esp", "TTW_NoKarmaDCFollowers.esp", "TTW_OutcastTrading.esp", "TTW_Reputation.esp", "TTW_SpeechChecks.esp", "TTW Anchorage Customization - Speech Checks.esp", "TTW_StartupMenu.esp", "TTW_StashPackOptions.esp", "TTW_WildWasteland.esp", "TTWOptions.esp"]),
        ("JSawyer - CE.esp", &["EVE FNV - ALL DLC.esp", "IMPACT.esp", "IMPACT - ALLDLC.esp", "IMPACT-POPMerged.esp", "IMPACT - TTW.esp", "Project Nevada - Cyberware Additions.esp", "Project Nevada - All DLC.esp"]),
        ("JSawyer - EVE.esp", &["EVE FNV - ALL DLC.esp"]),
        ("JSawyer - IMPACT.esp", &["IMPACT.esp", "IMPACT - ALLDLC.esp", "IMPACT-POPMerged.esp", "IMPACT - TTW.esp"]),
        ("JSawyer - Project Nevada.esp", &["Project Nevada - Cyberware Additions.esp", "Project Nevada - All DLC.esp"]),
        ("Equipment Restoration Project.esp", &["EVE FNV - ALL DLC.esp", "IMPACT.esp", "IMPACT - ALLDLC.esp", "IMPACT-POPMerged.esp", "IMPACT - TTW.esp", "jsawyer.esp", "JSawyer - CE.esp", "Project Nevada - Cyberware Additions.esp", "Project Nevada - All DLC.esp", "357retex.esp", "christinecos.esp", "GRA WRP Compatibility Patch.esp", "GRA WRP Compatibility Patch no Brush Gun.esp", "GRA-WRP-Patch-Two_Unofficial.esp", "singleshot_retex.esp"]),
        ("Equipment Restoration Project - EVE.esp", &["EVE FNV - ALL DLC.esp"]),
        ("Equipment Restoration Project - IMPACT.esp", &["IMPACT.esp", "IMPACT - ALLDLC.esp", "IMPACT-POPMerged.esp", "IMPACT - TTW.esp"]),
        ("Equipment Restoration Project - JSawyer.esp", &["jsawyer.esp", "JSawyer - CE.esp"]),
        ("Equipment Restoration Project - Project Nevada.esp", &["Project Nevada - Cyberware Additions.esp", "Project Nevada - All DLC.esp"]),
        ("Equipment Restoration Project - WRP.esp", &["357retex.esp", "christinecos.esp", "GRA WRP Compatibility Patch.esp", "GRA WRP Compatibility Patch no Brush Gun.esp", "GRA-WRP-Patch-Two_Unofficial.esp", "singleshot_retex.esp"]),
        ("betsybrahmin.esp", &["kochandbohr.esp", "rotfacetoriches.esp"]),
        ("betsybrahminFSO.esp", &["kochandbohr.esp", "rotfacetoriches.esp"]),
        ("FCO - Roberts Patch.esp", &["Roberts_NewVegas.esp"]),
        ("Weapons.of.the.New.Millenia.Store.LITE.esp", &["GRARG.esp"]),
        ("ADAM Complete.esp", &["RaestlozFactionArmorEnhancement.esp", "TrooperOverhaul-Dragbody.esp"]),
        ("GRA - The Right to Bear Arms.esp", &["1nivVSLArmors.esp", "Delay DLC - DM + HH + OWB + LR + GRA.esp", "TrooperOverhaul-Dragbody.esp", "DragonskinNCRPersonnelWearingOutfits.esp"]),
        ("New Vegas Redesigned 3.esm", &["Project Beauty.esm"]),
        ("BraveNewWorld.esm", &["New Vegas Redesigned 3.esm"]),
        ("47 ENB Weather - TTW Patch.esp", &["47 ENB Weather.esp"]),
    ];
    for (pattern, after) in NV_RULES {
        // A `*` in the pattern stands for any run of characters (Bashed Patch, 0.esp ...).
        let matching: Vec<String> = order.iter().filter(|n| glob_match(pattern, n)).cloned().collect();
        for plugin in matching {
            for master in *after {
                if let Some(mi) = order.iter().position(|n| n.eq_ignore_ascii_case(master)) {
                    if let Some(pi) = order.iter().position(|n| n.eq_ignore_ascii_case(&plugin)) {
                        if pi < mi {
                            let item = order.remove(pi);
                            let new_mi = order.iter().position(|n| n.eq_ignore_ascii_case(master)).unwrap();
                            order.insert(new_mi + 1, item);
                        }
                    }
                }
            }
        }
    }
    // Rebuild entries in the new order, preserving active flags.
    let mut new_entries = Vec::new();
    for name in &order {
        if let Some(e) = list.entries.iter().find(|e| e.name.eq_ignore_ascii_case(name)) {
            new_entries.push(e.clone());
        }
    }
    list.entries = new_entries;
    let path = home.plugins_file();
    fnv_install::guard_write(&path, Some(&game)).map_err(|e| e.to_string())?;
    fnv_install::write_whole(&path, list.to_text().as_bytes()).map_err(|e| e.to_string())?;
    Ok(json!({"sorted": list.entries.len()}))
}

/// Case-insensitive match of a plugin name against a pattern whose only special character is `*`.
fn glob_match(pattern: &str, name: &str) -> bool {
    let p: Vec<char> = pattern.to_lowercase().chars().collect();
    let n: Vec<char> = name.to_lowercase().chars().collect();
    let (mut pi, mut ni, mut star, mut mark) = (0, 0, None, 0);
    while ni < n.len() {
        if pi < p.len() && p[pi] == '*' {
            star = Some(pi);
            mark = ni;
            pi += 1;
        } else if pi < p.len() && p[pi] == n[ni] {
            pi += 1;
            ni += 1;
        } else if let Some(sp) = star {
            pi = sp + 1;
            mark += 1;
            ni = mark;
        } else {
            return false;
        }
    }
    while pi < p.len() && p[pi] == '*' {
        pi += 1;
    }
    pi == p.len()
}

fn find_plugin(root: &Path, name: &str) -> Option<PathBuf> {
    let mut stack = vec![root.to_path_buf()];
    while let Some(dir) = stack.pop() {
        let Ok(rd) = std::fs::read_dir(&dir) else { continue };
        for e in rd.flatten() {
            let p = e.path();
            if p.is_dir() { stack.push(p); continue; }
            if p.file_name().and_then(|n| n.to_str()).is_some_and(|n| n.eq_ignore_ascii_case(name)) {
                return Some(p);
            }
        }
    }
    None
}

fn install_extracted(home: &EngineHome, src: &Path, name: &str) -> Result<Value, String> {
    if !src.is_dir() {
        return Err("Extracted path is not a directory.".into());
    }
    let clean = name.chars().filter(|c| c.is_alphanumeric() || *c == ' ' || *c == '-' || *c == '_').collect::<String>();
    let clean = if clean.is_empty() { "Imported Mod".to_string() } else { clean };
    let dest = home.mods().join(&clean);
    let mut dest = dest;
    let mut n = 2;
    while dest.exists() {
        dest = home.mods().join(format!("{clean} ({n})"));
        n += 1;
        if n > 20 { return Err(format!("A mod named '{clean}' already exists and could not find a free name.")); }
    }
    std::fs::create_dir_all(home.mods()).map_err(|e| e.to_string())?;
    let root = find_data_root(src);
    // Mods live only under NVForever's own mods folder; the plugin list and the engine's mod
    // layers read them from there. Nothing is written into the game's Data folder.
    copy_dir_recursive(&root, &dest).map_err(|e| e.to_string())?;
    let mut files = Vec::new();
    list_files(&dest, &dest, &mut files);
    if files.is_empty() {
        let _ = std::fs::remove_dir_all(&dest);
        return Err("The archive had no files to install.".into());
    }
    let manifest = json!({
        "name": clean,
        "time": std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0),
        "fileCount": files.len(),
        "files": files.iter().take(5000).collect::<Vec<_>>(),
    });
    let _ = std::fs::write(dest.join(MOD_MANIFEST), manifest.to_string());
    {
        let ini = std::fs::read_to_string(home.config_file()).unwrap_or_default();
        let game = launch::game_from_ini(&ini);
        let mut rows = mods::load_mod_rows(home, &ini);
        if !rows.iter().any(|r| !r.separator && r.name.eq_ignore_ascii_case(&clean)) {
            rows.push(fnv_install::mod_order::ModLine::module(clean.clone(), true));
            let _ = mods::write_mod_order(home, game.as_ref(), &rows);
        }
        let _ = mods::activate_folder_plugins(home, game.as_ref(), &clean);
    }
    // Gives the new mod's plugins their lines and turns them on (not those whose masters are missing).
    let mut warnings: Vec<Value> = Vec::new();
    if let Some(game) = std::fs::read_to_string(home.config_file()).ok().and_then(|ini| launch::game_from_ini(&ini)) {
        if let Ok(sync) = plugins::sync(home, &game) {
            if !sync.added.is_empty() {
                let mut list = plugin_list(home).unwrap_or_default();
                let problems = master_problems(home, &game, &list);
                for name in &sync.added {
                    let missing = problems.get(&name.to_ascii_lowercase()).map(|p| p.0.clone()).unwrap_or_default();
                    if !missing.is_empty() {
                        warnings.push(json!({"plugin": name, "missing": missing}));
                        continue; // installed, but left off until its master is there
                    }
                    if let Some(e) = list.entries.iter_mut().find(|e| e.name.eq_ignore_ascii_case(name)) {
                        if !is_official_plugin(&e.name) { e.active = true; }
                    }
                }
                let _ = std::fs::write(home.plugins_file(), list.to_text());
            }
        }
    }
    if let Some(game) = launch::game_from_ini(&std::fs::read_to_string(home.config_file()).unwrap_or_default()) {
        let _ = plugins::sync(home, &game);
    }
    Ok(json!({"installed": clean, "path": dest.to_string_lossy(), "files": files.len(), "warnings": warnings}))
}

const MOD_MANIFEST: &str = ".nvf-mod.json";

fn list_files(root: &Path, dir: &Path, out: &mut Vec<String>) {
    let Ok(entries) = std::fs::read_dir(dir) else { return };
    for e in entries.flatten() {
        let p = e.path();
        if e.file_type().map(|t| t.is_dir()).unwrap_or(false) {
            list_files(root, &p, out);
        } else if p.file_name().is_some_and(|n| n != MOD_MANIFEST) {
            if let Ok(rel) = p.strip_prefix(root) {
                out.push(rel.to_string_lossy().replace('\\', "/"));
            }
        }
    }
}

/// Names of the mod folders under the mods directory, sorted.
/// Files that appear in more than one installed mod. Key is the relative path, value is the mod names.
fn file_overlaps(home: &EngineHome) -> Value {
    use std::collections::HashMap;
    let mut by_file: HashMap<String, Vec<String>> = HashMap::new();
    let mods = home.mods();
    if !mods.is_dir() { return json!([]); }
    let ini = std::fs::read_to_string(home.config_file()).unwrap_or_default();
    let layers = mods::enabled_mod_layers(home, &ini); // lowest priority first
    let priority: HashMap<String, usize> = layers.iter().enumerate().map(|(i, p)| {
        (p.file_name().and_then(|n| n.to_str()).unwrap_or("").to_ascii_lowercase(), i)
    }).collect();
    for entry in std::fs::read_dir(&mods).into_iter().flatten().flatten() {
        let path = entry.path();
        if !path.is_dir() { continue; }
        let mod_name = entry.file_name().to_string_lossy().to_string();
        if mod_name.starts_with('.') || plugins::not_a_mod_folder(&mod_name) { continue; }
        let root = plugins::mod_content_root(&path);
        let mut files = Vec::new();
        list_files(&root, &root, &mut files);
        for rel in files {
            by_file.entry(rel.to_ascii_lowercase()).or_default().push(mod_name.clone());
        }
    }
    let mut overlaps = Vec::new();
    for (file, mut mods_here) in by_file {
        if mods_here.len() > 1 {
            mods_here.sort_by(|a, b| {
                let pa = priority.get(&a.to_ascii_lowercase()).copied().unwrap_or(0);
                let pb = priority.get(&b.to_ascii_lowercase()).copied().unwrap_or(0);
                pb.cmp(&pa) // higher index (later layer) first
            });
            let winner = mods_here.first().cloned().unwrap_or_default();
            overlaps.push(json!({"file": file, "mods": mods_here, "winner": winner}));
        }
    }
    overlaps.sort_by(|a, b| a["file"].as_str().unwrap_or("").cmp(b["file"].as_str().unwrap_or("")));
    json!(overlaps)
}

fn move_mod(home: &EngineHome, name: &str, up: bool) -> Result<Value, String> {
    if name.is_empty() || name.contains(['/', '\\', '\0']) {
        return Err("That is not a mod folder name.".into());
    }
    let ini = std::fs::read_to_string(home.config_file()).unwrap_or_default();
    let game = launch::game_from_ini(&ini);
    let mut rows = mods::load_mod_rows(home, &ini);
    let Some(i) = rows.iter().position(|r| !r.separator && r.name.eq_ignore_ascii_case(name)) else {
        return Err("That mod is not installed.".into());
    };
    // `rows` is lowest priority first, so higher priority is a later row. Separators are skipped.
    let target = if up {
        ((i + 1)..rows.len()).find(|&j| !rows[j].separator)
    } else {
        (0..i).rev().find(|&j| !rows[j].separator)
    };
    let Some(j) = target else { return Ok(json!({"name": name, "moved": false})) };
    rows.swap(i, j);
    mods::write_mod_order(home, game.as_ref(), &rows)?;
    Ok(json!({"name": name, "moved": true}))
}

fn mod_folders(home: &EngineHome) -> Vec<Value> {
    let ini = std::fs::read_to_string(home.config_file()).unwrap_or_default();
    // `load_mod_rows` is already lowest priority first, the order the engine gets its layers in.
    mods::load_mod_rows(home, &ini)
        .iter()
        .filter(|r| !r.separator)
        .map(|r| {
            let folder = home.mods().join(&r.name);
            let count = plugins::plugins_in_tree(&folder).len();
            let kind = crate::mod_archive::folder_kind(&mods::folder_file_keys(&folder));
            json!({"name": r.name, "enabled": r.on, "pluginCount": count, "kind": kind})
        })
        .collect()
}

fn installed_mods(home: &EngineHome) -> Vec<Value> {
    let ini = std::fs::read_to_string(home.config_file()).unwrap_or_default();
    let rows = mods::load_mod_rows(home, &ini);
    let mut out: Vec<Value> = rows.iter().filter(|r| !r.separator).map(|r| {
        json!({"name": r.name, "on": r.on})
    }).collect();
    if let Ok(rd) = std::fs::read_dir(home.mods()) {
        for e in rd.flatten() {
            if !e.file_type().map(|t| t.is_dir()).unwrap_or(false) { continue; }
            let Some(name) = e.file_name().into_string().ok() else { continue };
            if name.starts_with('.') || plugins::not_a_mod_folder(&name) { continue; }
            if !out.iter().any(|v| v.get("name").and_then(|n| n.as_str()).map(|s| s.eq_ignore_ascii_case(&name)).unwrap_or(false)) {
                out.push(json!({"name": name, "on": true}));
            }
        }
    }
    out
}

fn toggle_mod(home: &EngineHome, name: &str) -> Result<Value, String> {
    if name.is_empty() || name == "." || name == ".." || name.contains(['/', '\\', '\0']) {
        return Err("That is not a mod folder name.".into());
    }
    let ini = std::fs::read_to_string(home.config_file()).unwrap_or_default();
    let game = launch::game_from_ini(&ini);
    let mut rows = mods::load_mod_rows(home, &ini);
    let Some(row) = rows.iter_mut().find(|r| !r.separator && r.name.eq_ignore_ascii_case(name)) else {
        return Err("That mod is not installed.".into());
    };
    row.on = !row.on;
    let now_on = row.on;
    mods::write_mod_order(home, game.as_ref(), &rows)?;
    if now_on {
        let _ = mods::activate_folder_plugins(home, game.as_ref(), name);
    } else {
        let _ = mods::deactivate_disabled_folder_plugins(home, game.as_ref(), &rows);
    }
    if let Some(g) = game {
        let _ = plugins::sync(home, &g);
    }
    Ok(json!({"name": name, "on": now_on}))
}

fn uninstall_mod(home: &EngineHome, name: &str) -> Result<Value, String> {
    if name.is_empty() || name == "." || name == ".." || name.contains(['/', '\\', '\0']) {
        return Err("That is not a mod folder name.".into());
    }
    let dir = home.mods().join(name);
    let meta = std::fs::symlink_metadata(&dir).map_err(|_| "That mod is not installed.".to_string())?;
    if !meta.is_dir() {
        return Err("That mod is not installed.".into());
    }
    std::fs::remove_dir_all(&dir).map_err(|e| e.to_string())?;
    if let Some(game) = launch::game_from_ini(&std::fs::read_to_string(home.config_file()).unwrap_or_default()) {
        let _ = plugins::sync(home, &game);
    }
    Ok(json!({"removed": name}))
}

/// The base game and its DLC plugins: always loaded, never moved or toggled from the launcher.
fn is_official_plugin(name: &str) -> bool {
    ["FalloutNV.esm", "DeadMoney.esm", "HonestHearts.esm", "OldWorldBlues.esm", "LonesomeRoad.esm", "GunRunnersArsenal.esm"]
        .iter().any(|p| p.eq_ignore_ascii_case(name))
}

fn copy_dir_recursive(src: &Path, dest: &Path) -> std::io::Result<()> {
    std::fs::create_dir_all(dest)?;
    for entry in std::fs::read_dir(src)? {
        let entry = entry?;
        let ty = entry.file_type()?;
        let to = dest.join(entry.file_name());
        if ty.is_dir() {
            copy_dir_recursive(&entry.path(), &to)?;
        } else {
            std::fs::copy(entry.path(), &to)?;
        }
    }
    Ok(())
}

/// Resolution values the engine accepts for `mobile-resolution` (engine/nvforever/src/mobile_performance.rs).
const RESOLUTION_VALUES: [&str; 4] = ["Native (100%)", "67% (FSR)", "59% (FSR)", "50% (FSR)"];

fn set_setting(home: &EngineHome, key: &str, value: &str) -> Result<Value, String> {
    if key != "mobile-resolution" || !RESOLUTION_VALUES.contains(&value) {
        return Err("That setting cannot be written from here.".into());
    }
    launch::write_ini(home, false, |text| apply_settings(&text, &[(key, value)]))?;
    Ok(json!({"ok": true, "key": key, "value": value}))
}

/// `text` with each `key=value` set in `[Settings]` in one pass: section and key names match
/// ignoring case, every other line, section and value is kept, and a file that used Windows
/// line ends keeps them (`ini_set` alone writes `\n`).
fn apply_settings(text: &str, edits: &[(&str, &str)]) -> String {
    let crlf = text.contains("\r\n");
    let mut out = text.to_string();
    for (key, value) in edits {
        out = ini_set(&out, "Settings", key, value);
    }
    if crlf {
        out = out.replace("\r\n", "\n").replace('\n', "\r\n");
    }
    out
}

fn find_data_root(src: &Path) -> PathBuf {
    // Prefer a Data folder
    if let Ok(entries) = std::fs::read_dir(src) {
        for e in entries.flatten() {
            if e.file_type().map(|t| t.is_dir()).unwrap_or(false) && e.file_name().eq_ignore_ascii_case("Data") {
                return e.path();
            }
        }
    }
    // Or a folder that already contains textures/meshes/plugins
    if has_game_content(src) { return src.to_path_buf(); }
    // Look one level down
    if let Ok(entries) = std::fs::read_dir(src) {
        for e in entries.flatten() {
            if e.file_type().map(|t| t.is_dir()).unwrap_or(false) && has_game_content(&e.path()) {
                return e.path();
            }
        }
    }
    src.to_path_buf()
}
fn has_game_content(dir: &Path) -> bool {
    const DATA_NAMES: [&str; 21] = [
        "meshes", "textures", "sound", "music", "video", "shaders", "scripts", "menus", "interface", "lodsettings",
        "nvse", "fose", "obse", "config", "strings", "facegen", "grass", "trees", "seq", "ini", "calientetools",
    ];
    let Ok(entries) = std::fs::read_dir(dir) else { return false };
    entries.flatten().any(|e| {
        let name = e.file_name().to_string_lossy().to_lowercase();
        let is_dir = e.file_type().map(|t| t.is_dir()).unwrap_or(false);
        (is_dir && DATA_NAMES.contains(&name.as_str()))
            || name.ends_with(".esp") || name.ends_with(".esm") || name.ends_with(".esl") || name.ends_with(".bsa")
    })
}
