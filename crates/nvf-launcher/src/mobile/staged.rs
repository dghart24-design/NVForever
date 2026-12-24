//! The FOMOD installer that is open in the launcher. The Activity unpacks the archive and draws
//! the steps; the wizard (`crate::fomod`) stays here between its requests.

use super::*;
use crate::fomod::{touch, FactsInput, Wizard};
use std::sync::{Mutex, MutexGuard, PoisonError};

/// One open installer per launcher home.
static OPEN: Mutex<BTreeMap<PathBuf, Wizard>> = Mutex::new(BTreeMap::new());
const NOT_OPEN: &str = "The installer is no longer open. Pick the mod again.";

fn open_wizards() -> MutexGuard<'static, BTreeMap<PathBuf, Wizard>> {
    OPEN.lock().unwrap_or_else(PoisonError::into_inner)
}

/// Opens the installer in the unpacked mod at `path`: its steps, or null when it has none.
pub(super) fn open(home: &EngineHome, ini: &str, path: &Path, name: &str) -> Result<Value, String> {
    discard(home);
    let Some(wizard) = touch::open(path, name, facts(home, ini)?)? else { return Ok(Value::Null) };
    let view = touch::view(&wizard);
    open_wizards().insert(home.root.clone(), wizard);
    Ok(view)
}

pub(super) fn pick(home: &EngineHome, step: usize, group: usize, option: Option<usize>, on: bool) -> Result<Value, String> {
    let mut open = open_wizards();
    let wizard = open.get_mut(&home.root).ok_or(NOT_OPEN)?;
    touch::pick(wizard, step, group, option, on)?;
    Ok(touch::view(wizard))
}

/// Installs what is chosen. As [`install_extracted`], it only reports a mod of the same name until
/// `existing` says what to do with it; the installer stays open for that answer.
pub(super) fn install(home: &EngineHome, ini: &str, name: &str, existing: Option<Existing>) -> Result<Value, String> {
    if existing.is_none() {
        let target = install_name(name);
        if let Some(found) = installed_folders(home).into_iter().find(|n| n.eq_ignore_ascii_case(&target)) {
            return Ok(json!({"exists": found}));
        }
    }
    // Beside the mods folder, so the files are not copied from one storage to another twice.
    let chosen = home.root.join(".fomod-chosen");
    let clear = || match std::fs::remove_dir_all(&chosen) {
        Err(e) if e.kind() != std::io::ErrorKind::NotFound => Err(format!("{}: {e}", chosen.display())),
        _ => Ok(()),
    };
    clear()?;
    let result = (|| {
        let skipped = {
            let mut open = open_wizards();
            touch::copy_chosen(open.get_mut(&home.root).ok_or(NOT_OPEN)?, &chosen)?
        };
        let mut files = Vec::new();
        list_files(&chosen, &chosen, &mut files);
        if files.is_empty() {
            return Err("Nothing was installed: the options you picked add no files.".into());
        }
        let mut reply = install_extracted(home, ini, &chosen, name, existing)?;
        reply["skipped"] = json!(skipped);
        Ok(reply)
    })();
    let _ = clear();
    if result.is_ok() {
        discard(home);
    }
    result
}

pub(super) fn discard(home: &EngineHome) {
    open_wizards().remove(&home.root);
}

/// What the installer may ask about: the plugins there are, which are on, and the files of the
/// mods that are on.
fn facts(home: &EngineHome, ini: &str) -> Result<FactsInput, String> {
    if let Some(game) = launch::game_from_ini(ini).filter(|g| g.missing_files().is_empty()) {
        plugins::sync(home, &game).map_err(|e| e.to_string())?;
    }
    let list = plugin_list(home)?;
    let mut files = Vec::new();
    for layer in mods::enabled_mod_layers(home, ini) {
        list_files(&layer, &layer, &mut files);
    }
    Ok(FactsInput {
        active: list.entries.iter().filter(|e| e.active).map(|e| e.name.clone()).collect(),
        present: list.entries.iter().map(|e| e.name.clone()).collect(),
        paths: files.into_iter().collect(),
    })
}
