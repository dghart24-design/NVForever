//! The installer for a front end that draws it itself (Android): the steps as JSON, one pick at a
//! time, and the chosen files in a folder. The rules are the wizard's; nothing is decided here.

use super::*;
use serde_json::{json, Value};

/// The wizard of the unpacked mod in `tree`, or `None` when it has no XML installer.
pub fn open(tree: &Path, fallback: &str, facts: FactsInput) -> Result<Option<Wizard>, String> {
    let Some(xml) = find_config(tree) else { return Ok(None) };
    let root = xml.parent().and_then(|p| p.parent()).unwrap_or(tree).to_path_buf();
    parse_wizard(&read_xml(&xml)?, &root, None, fallback, Facts::from_input(facts)).map(Some)
}

/// The steps that show now, with every option's state and what a group still needs (`error`).
pub fn view(w: &Wizard) -> Value {
    let visible = w.visible_steps();
    let kinds = w.kinds();
    let steps: Vec<Value> = w.steps.iter().enumerate().filter(|(s, step)| visible[*s] && !step.groups.is_empty()).map(|(s, step)| {
        let groups: Vec<Value> = step.groups.iter().enumerate().map(|(g, group)| {
            let (on, kinds) = (&w.chosen[s][g], &kinds[s][g]);
            let options: Vec<Value> = group.plugins.iter().enumerate().map(|(p, plug)| json!({
                "name": plug.name, "description": plug.description, "image": plug.image,
                "kind": kind_label(kinds[p]),
                "on": on[p] && kinds[p] != Kind::NotUsable,
                "locked": matches!(kinds[p], Kind::NotUsable | Kind::Required) || group.kind == GroupKind::All,
            })).collect();
            json!({
                "group": g, "name": group.name, "rule": group_label(group.kind),
                "single": matches!(group.kind, GroupKind::ExactlyOne | GroupKind::AtMostOne),
                "none": group.kind == GroupKind::AtMostOne && !kinds.contains(&Kind::Required),
                "error": group_error(group, on, kinds), "options": options,
            })
        }).collect();
        json!({"step": s, "name": step.name, "groups": groups})
    }).collect();
    json!({"title": w.title, "note": w.note, "image": w.image, "steps": steps})
}

/// Turn one option on or off; no `option` clears the group. In a pick-one group the others go off.
pub fn pick(w: &mut Wizard, step: usize, group: usize, option: Option<usize>, on: bool) -> Result<(), String> {
    const GONE: &str = "That option is not in this installer.";
    let kind = w.steps.get(step).and_then(|s| s.groups.get(group)).ok_or(GONE)?.kind;
    let row = &mut w.chosen[step][group];
    if option.is_some_and(|p| p >= row.len()) {
        return Err(GONE.into());
    }
    if option.is_none() || matches!(kind, GroupKind::ExactlyOne | GroupKind::AtMostOne) {
        row.fill(false);
    }
    if let Some(p) = option {
        row[p] = on;
    }
    w.normalize();
    Ok(())
}

/// Copy what the choices install into `dest`. The reply names the files the installer lists but
/// the archive does not hold: those are left out, since one bad line would otherwise make the
/// whole mod impossible to install on a device with no other mod manager.
pub fn copy_chosen(w: &mut Wizard, dest: &Path) -> Result<Vec<String>, String> {
    let plan = w.take_plan()?;
    let mut missing = Vec::new();
    let mut items = Vec::new();
    for item in plan.items {
        if ci_path(&plan.root, &rel_path(&item.source)?).exists() {
            items.push(item);
        } else {
            missing.push(item.source);
        }
    }
    std::fs::create_dir_all(dest).map_err(|e| format!("{}: {e}", dest.display()))?;
    copy_items(&plan.root, dest, &items)?;
    Ok(missing)
}
