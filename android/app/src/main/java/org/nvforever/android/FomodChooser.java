package org.nvforever.android;

import android.app.AlertDialog;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;
import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.List;

/** FOMod option picker with group rules. */
public class FomodChooser {
    public static class Plugin {
        public String name;
        public String description;
        public List<String> files = new ArrayList<>();
        public List<String> folders = new ArrayList<>();
        public boolean selected;
    }
    /** Entries ("src|dest") of the installer's requiredInstallFiles, always installed. */
    public static List<String> requiredFiles(File xml) throws Exception {
        List<String> out = new ArrayList<>();
        try (FileInputStream in = new FileInputStream(xml)) {
            XmlPullParser p = XmlPullParserFactory.newInstance().newPullParser();
            p.setInput(in, null);
            boolean inRequired = false;
            for (int e = p.getEventType(); e != XmlPullParser.END_DOCUMENT; e = p.next()) {
                if (e == XmlPullParser.START_TAG) {
                    String t = p.getName();
                    if ("requiredInstallFiles".equals(t)) inRequired = true;
                    else if (inRequired && ("file".equals(t) || "folder".equals(t))) {
                        String src = p.getAttributeValue(null, "source");
                        if (src != null) out.add(entry(src, p.getAttributeValue(null, "destination"), "file".equals(t)));
                    }
                } else if (e == XmlPullParser.END_TAG && "requiredInstallFiles".equals(p.getName())) inRequired = false;
            }
        }
        return out;
    }
    /** "src|dest". A missing destination keeps the source path; an empty one means the Data root. */
    static String entry(String src, String dest, boolean isFile) {
        if (dest == null) return src;
        return src + "|" + dest;
    }
    public static class Group {
        public String name;
        public String type;
        public List<Plugin> plugins = new ArrayList<>();
        public boolean isExclusive() {
            if (type == null) return false;
            String t = type.toLowerCase();
            return t.contains("exactlyone") || t.contains("atmostone");
        }
    }
    public static class Step {
        public String name;
        public List<Group> groups = new ArrayList<>();
    }

    public static List<Step> parse(File xml) throws Exception {
        List<Step> steps = new ArrayList<>();
        XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
        XmlPullParser p = factory.newPullParser();
        FileInputStream stream = new FileInputStream(xml);
        try {
        p.setInput(stream, null); // honour BOM (UTF-8 or UTF-16)
        Step currentStep = null;
        Group currentGroup = null;
        Plugin currentPlugin = null;
        int event = p.getEventType();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                String tag = p.getName();
                if ("installStep".equals(tag)) {
                    currentStep = new Step();
                    currentStep.name = p.getAttributeValue(null, "name");
                    if (currentStep.name == null) currentStep.name = "Step";
                    steps.add(currentStep);
                } else if ("group".equals(tag) && currentStep != null) {
                    currentGroup = new Group();
                    currentGroup.name = p.getAttributeValue(null, "name");
                    currentGroup.type = p.getAttributeValue(null, "type");
                    if (currentGroup.name == null) currentGroup.name = "Options";
                    currentStep.groups.add(currentGroup);
                } else if ("plugin".equals(tag) && currentGroup != null) {
                    currentPlugin = new Plugin();
                    currentPlugin.name = p.getAttributeValue(null, "name");
                    if (currentPlugin.name == null) currentPlugin.name = "Option";
                    currentGroup.plugins.add(currentPlugin);
                } else if ("file".equals(tag) && currentPlugin != null) {
                    String src = p.getAttributeValue(null, "source");
                    if (src != null) currentPlugin.files.add(entry(src, p.getAttributeValue(null, "destination"), true));
                } else if ("folder".equals(tag) && currentPlugin != null) {
                    String src = p.getAttributeValue(null, "source");
                    if (src != null) currentPlugin.folders.add(entry(src, p.getAttributeValue(null, "destination"), false));
                } else if ("type".equals(tag) && currentPlugin != null) {
                    String n = p.getAttributeValue(null, "name");
                    if ("Required".equals(n) || "Recommended".equals(n)) currentPlugin.selected = true;
                }
            }
            event = p.next();
        }
        } finally { stream.close(); }
        return steps;
    }

    public static void show(LauncherActivity activity, List<Step> steps, java.util.function.Consumer<List<Plugin>> onConfirm) {
        if (steps.isEmpty()) {
            new AlertDialog.Builder(activity)
                .setTitle("FOMod")
                .setMessage("No selectable options were found in this installer. All files will be installed.")
                .setPositiveButton("Install all", (d, w) -> onConfirm.accept(new ArrayList<>()))
                .setNegativeButton("Cancel", null)
                .show();
            return;
        }
        ScrollView scroll = new ScrollView(activity);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(32, 24, 32, 24);
        scroll.addView(box);
        List<Plugin> all = new ArrayList<>();
        for (Step s : steps) {
            TextView st = new TextView(activity);
            st.setText(s.name);
            st.setTextSize(18);
            st.setPadding(0, 16, 0, 8);
            box.addView(st);
            for (Group g : s.groups) {
                TextView gt = new TextView(activity);
                gt.setText(g.name + (g.type != null ? " (" + g.type + ")" : ""));
                gt.setTextSize(15);
                gt.setPadding(8, 8, 0, 4);
                box.addView(gt);
                if (g.isExclusive()) {
                    RadioGroup rg = new RadioGroup(activity);
                    rg.setOrientation(RadioGroup.VERTICAL);
                    for (Plugin pl : g.plugins) {
                        all.add(pl);
                        RadioButton rb = new RadioButton(activity);
                        rb.setText(pl.name);
                        rg.addView(rb);
                        if (pl.selected) rb.setChecked(true);
                        final Plugin fp = pl;
                        rb.setOnCheckedChangeListener((v, checked) -> {
                            if (checked) {
                                for (Plugin other : g.plugins) other.selected = (other == fp);
                            }
                        });
                    }
                    box.addView(rg);
                } else {
                    for (Plugin pl : g.plugins) {
                        all.add(pl);
                        CheckBox cb = new CheckBox(activity);
                        cb.setText(pl.name);
                        final Plugin fp = pl;
                        if (g.type != null && g.type.equalsIgnoreCase("SelectAll")) { fp.selected = true; cb.setEnabled(false); }
                        cb.setChecked(fp.selected);
                        cb.setOnCheckedChangeListener((v, checked) -> fp.selected = checked);
                        box.addView(cb);
                    }
                }
            }
        }
        new AlertDialog.Builder(activity)
            .setTitle("FOMod Options")
            .setView(scroll)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Install selected", (d, w) -> {
                List<Plugin> chosen = new ArrayList<>();
                for (Plugin p : all) if (p.selected) chosen.add(p);
                onConfirm.accept(chosen);
            })
            .show();
    }
}
