//! Plugin load order: masters first, then a small set of New Vegas "load after" rules.

use fnv_install::plugins::is_language_plugin;

/// Plugins that load after others, taken from the LOOT New Vegas masterlist (CC0). `*` in the
/// first name stands for any run of characters. A rule whose other plugin is absent does nothing.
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

/// Load groups, first to last: the game's own masters, other `.esm` files, language plugins, the rest.
fn group(name: &str) -> u8 {
    let lower = name.to_ascii_lowercase();
    if super::is_official_plugin(name) { 0 }
    else if lower.ends_with(".esm") { 1 }
    else if is_language_plugin(name) { 2 }
    else { 3 }
}

/// The new order of `names`, as indexes into it. `masters[i]` are the masters `names[i]` lists.
///
/// A plugin never comes before a master it lists. A rule is dropped where it would break that,
/// contradict an earlier rule or move a plugin out of its group. Everything else keeps its place.
pub(super) fn sorted(names: &[String], masters: &[Vec<String>]) -> Vec<usize> {
    let count = names.len();
    let find = |name: &str| names.iter().position(|n| n.eq_ignore_ascii_case(name));
    let mut after: Vec<Vec<usize>> = vec![Vec::new(); count];
    for (i, list) in masters.iter().enumerate().take(count) {
        // The game's own masters stay in front whatever their headers say.
        if group(&names[i]) == 0 { continue; }
        for master in list.iter().filter_map(|m| find(m)) {
            link(&mut after, i, master);
        }
    }
    for (pattern, targets) in NV_RULES {
        for i in (0..count).filter(|&i| glob_match(pattern, &names[i])) {
            for target in targets.iter().filter_map(|t| find(t)) {
                if group(&names[target]) <= group(&names[i]) {
                    link(&mut after, i, target);
                }
            }
        }
    }
    let mut order = Vec::with_capacity(count);
    let mut placed = vec![false; count];
    while order.len() < count {
        // `link` admits no cycle, so some plugin is always ready.
        let Some(next) = (0..count)
            .filter(|&i| !placed[i] && after[i].iter().all(|&d| placed[d]))
            .min_by_key(|&i| (group(&names[i]), i)) else { break };
        placed[next] = true;
        order.push(next);
    }
    order
}

/// Records that `plugin` loads after `earlier`, unless `earlier` already has to load after `plugin`.
fn link(after: &mut [Vec<usize>], plugin: usize, earlier: usize) {
    let mut seen = vec![false; after.len()];
    let mut stack = vec![earlier];
    while let Some(i) = stack.pop() {
        if i == plugin { return; }
        if !std::mem::replace(&mut seen[i], true) {
            stack.extend(&after[i]);
        }
    }
    after[plugin].push(earlier);
}

/// Case-insensitive match of a plugin name against a pattern whose only special character is `*`.
pub(super) fn glob_match(pattern: &str, name: &str) -> bool {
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
