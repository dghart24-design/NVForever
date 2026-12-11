package org.nvforever.android;

import android.app.AlertDialog;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;
import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.List;

/** Minimal FOMod option picker. Parses ModuleConfig.xml and lets the user select plugins. */
public class FomodChooser {
    public static class Plugin {
        public String name;
        public String description;
        public List<String> files = new ArrayList<>();
        public List<String> folders = new ArrayList<>();
        public boolean selected;
    }
    public static class Group {
        public String name;
        public String type; // SelectExactlyOne, SelectAny, etc.
        public List<Plugin> plugins = new ArrayList<>();
    }
    public static class Step {
        public String name;
        public List<Group> groups = new ArrayList<>();
    }

    public static List<Step> parse(File xml) throws Exception {
        List<Step> steps = new ArrayList<>();
        XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
        XmlPullParser p = factory.newPullParser();
        p.setInput(new FileInputStream(xml), "UTF-8");
        Step currentStep = null;
        Group currentGroup = null;
        Plugin currentPlugin = null;
        String tag = null;
        int event = p.getEventType();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                tag = p.getName();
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
                    if (src != null) currentPlugin.files.add(src);
                } else if ("folder".equals(tag) && currentPlugin != null) {
                    String src = p.getAttributeValue(null, "source");
                    if (src != null) currentPlugin.folders.add(src);
                }
            }
            event = p.next();
        }
        return steps;
    }

    public static void show(LauncherActivity activity, List<Step> steps, java.util.function.Consumer<List<Plugin>> onConfirm) {
        if (steps.isEmpty()) {
            onConfirm.accept(new ArrayList<>());
            return;
        }
        // Flatten to a single scrollable list of checkboxes for the first version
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
                for (Plugin pl : g.plugins) {
                    all.add(pl);
                    CheckBox cb = new CheckBox(activity);
                    cb.setText(pl.name);
                    cb.setChecked(false);
                    final Group fg = g;
                    cb.setOnCheckedChangeListener((v, checked) -> {
                        if (checked && fg.type != null && (fg.type.contains("ExactlyOne") || fg.type.contains("AtMostOne"))) {
                            for (Plugin other : fg.plugins) if (other != pl) other.selected = false;
                        }
                        pl.selected = checked;
                    });
                    box.addView(cb);
                }
            }
        }
        new AlertDialog.Builder(activity)
            .setTitle("FOMod options")
            .setView(scroll)
            .setPositiveButton("Install selected", (d, w) -> {
                List<Plugin> chosen = new ArrayList<>();
                for (Plugin pl : all) if (pl.selected) chosen.add(pl);
                onConfirm.accept(chosen);
            })
            .setNegativeButton("Cancel", null)
            .show();
    }
}
