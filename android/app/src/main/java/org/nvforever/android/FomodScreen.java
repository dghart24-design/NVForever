package org.nvforever.android;

import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.os.Build;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.ScrollView;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A mod's FOMOD installer, one step at a time. Rust owns the rules: every tap is sent there and the
 * steps are drawn again from its reply, so options that depend on others always show as they stand.
 */
final class FomodScreen extends Dialog {
    /** Pictures are scaled down to about this many pixels wide or high. */
    private static final int PICTURE = 720;

    private final LauncherActivity activity;
    private final MobileLauncher ui;
    private final Runnable install, cancelled;
    private final LinearLayout content, bar;
    private final ScrollView scroll;
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final LruCache<String, Bitmap> pictures = new LruCache<>(32 << 20) {
        @Override protected int sizeOf(String path, Bitmap bitmap) { return bitmap.getByteCount(); }
    };
    private JSONObject view;
    private String error = "";
    private boolean finished;
    /** The step shown, by the installer's own number: earlier steps may appear or go as options change. */
    private int step = -1;

    FomodScreen(LauncherActivity activity, MobileLauncher ui, JSONObject view, Runnable install, Runnable cancelled) {
        super(activity, android.R.style.Theme_Material_NoActionBar);
        this.activity = activity; this.ui = ui; this.view = view; this.install = install; this.cancelled = cancelled;
        LinearLayout root = ui.column(); root.setBackgroundColor(ui.bg);
        if (Build.VERSION.SDK_INT >= 30) root.setOnApplyWindowInsetsListener((v, insets) -> {
            var safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return WindowInsets.CONSUMED;
        });
        scroll = new ScrollView(activity); scroll.setFillViewport(true);
        content = ui.column(); ui.space(content, 16, 12); scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        bar = ui.row(); bar.setBackgroundColor(ui.panel); ui.space(bar, 8, 4); root.addView(bar);
        setContentView(root);
        setCanceledOnTouchOutside(false);
        setOnDismissListener(d -> {
            loader.shutdownNow();
            if (!finished) { finished = true; cancelled.run(); }
        });
        getWindow().setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        draw(null);
    }

    /** Back goes to the step before; on the first one it closes the installer. */
    @Override public void onBackPressed() {
        int at = position();
        if (at > 0) go(at - 1); else dismiss();
    }

    private JSONArray steps() { return view.optJSONArray("steps"); }

    /** Where the shown step is among the visible ones; the nearest one before it when it went away. */
    private int position() {
        int at = 0;
        for (int i = 0; i < steps().length(); i++) if (steps().optJSONObject(i).optInt("step") <= step) at = i;
        return at;
    }

    private void go(int position) {
        step = steps().optJSONObject(position).optInt("step");
        error = "";
        draw(null);
        scroll.scrollTo(0, 0);
    }

    private void pick(int group, Integer option, boolean on, String focus) {
        try {
            view = ui.pickOption(step, group, option, on);
            error = "";
        } catch (IOException | JSONException e) { error = String.valueOf(e.getMessage()); }
        draw(focus);
    }

    private void draw(String focus) {
        int y = scroll.getScrollY();
        content.removeAllViews(); bar.removeAllViews();
        var title = ui.label(view.optString("title"), 22, ui.gold); title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        ui.add(content, title);
        if (!view.optString("note").isEmpty()) ui.add(content, ui.label(view.optString("note"), 13, ui.weak));

        int count = steps().length(), at = position();
        JSONObject shown = count == 0 ? null : steps().optJSONObject(at);
        if (shown == null) {
            ui.add(content, ui.label("This installer has nothing to choose. Tap Install to add its files.", 16, ui.text));
        } else {
            step = shown.optInt("step");
            if (at == 0) picture(content, view, 160);
            ui.add(content, ui.label("Step " + (at + 1) + " of " + count + " · " + shown.optString("name"), 17, ui.text));
            JSONArray groups = shown.optJSONArray("groups");
            for (int g = 0; g < groups.length(); g++) group(groups.optJSONObject(g));
        }
        if (!error.isEmpty()) ui.add(content, ui.label("\u26A0 " + error, 15, ui.gold));

        ui.addBar(bar, ui.tap("Cancel", false, true, this::dismiss), true);
        if (at > 0) ui.addBar(bar, ui.tap("Back", false, true, () -> go(at - 1)), true);
        boolean last = at + 1 >= count;
        ui.addBar(bar, ui.tap(last ? "Install" : "Next", true, true, () -> {
            error = shown == null ? "" : unfinished(shown);
            if (!error.isEmpty()) {
                draw(null);
                scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
            } else if (last) {
                finished = true;
                dismiss();
                install.run();
            } else go(at + 1);
        }), true);

        // Drawing again must not lose the player's place, on the screen or with a controller.
        View focused = focus == null ? null : content.findViewWithTag(focus);
        if (focused != null) focused.requestFocus();
        scroll.post(() -> scroll.scrollTo(0, y));
    }

    /** What the step still needs, or "" when it is complete. */
    private static String unfinished(JSONObject step) {
        JSONArray groups = step.optJSONArray("groups");
        for (int g = 0; g < groups.length(); g++)
            if (!groups.optJSONObject(g).isNull("error")) return groups.optJSONObject(g).optString("error");
        return "";
    }

    private void group(JSONObject group) {
        int id = group.optInt("group");
        boolean single = group.optBoolean("single");
        LinearLayout box = ui.column(); ui.space(box, 12, 10);
        var fill = new android.graphics.drawable.GradientDrawable(); fill.setColor(ui.card); fill.setCornerRadius(ui.dp(10));
        box.setBackground(fill); ui.add(content, box);
        ui.add(box, ui.label(group.optString("name"), 17, ui.gold));
        ui.add(box, ui.label(group.optString("rule"), 13, ui.weak));
        JSONArray options = group.optJSONArray("options");
        boolean any = false;
        for (int p = 0; p < options.length(); p++) any |= options.optJSONObject(p).optBoolean("on");
        if (group.optBoolean("none")) {
            option(box, true, "None", !any, false, id + "/none", tag -> pick(id, null, false, tag));
        }
        for (int p = 0; p < options.length(); p++) {
            JSONObject option = options.optJSONObject(p);
            int index = p;
            boolean on = option.optBoolean("on");
            String kind = option.optString("kind");
            String name = option.optString("name") + ("optional".equals(kind) ? "" : " (" + kind + ")");
            option(box, single, name, on, option.optBoolean("locked"), id + "/" + p, tag -> pick(id, index, single || !on, tag));
            if (!option.optString("description").isEmpty()) {
                var text = ui.label(option.optString("description"), 14, ui.weak);
                ui.space(text, 32, 0); ui.add(box, text);
            }
            picture(box, option, 180);
        }
    }

    private void option(LinearLayout box, boolean single, String name, boolean on, boolean locked, String tag, java.util.function.Consumer<String> click) {
        CompoundButton button = single ? new RadioButton(activity) : new CheckBox(activity);
        button.setText(name); button.setTextSize(16); button.setTextColor(locked ? ui.weak : ui.text);
        button.setButtonTintList(android.content.res.ColorStateList.valueOf(locked ? ui.weak : ui.gold));
        button.setMinHeight(ui.dp(48)); button.setGravity(Gravity.CENTER_VERTICAL);
        button.setChecked(on); button.setEnabled(!locked); button.setTag(tag);
        button.setOnClickListener(v -> click.accept(tag));
        ui.add(box, button);
    }

    /** Shows the picture that {@code owner} names, read and scaled down off the UI thread. */
    private void picture(LinearLayout parent, JSONObject owner, int height) {
        if (owner.isNull("image")) return;
        String path = owner.optString("image");
        ImageView image = new ImageView(activity);
        image.setScaleType(ImageView.ScaleType.FIT_START);
        image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, ui.dp(height));
        size.bottomMargin = ui.dp(8);
        parent.addView(image, size);
        Bitmap ready = pictures.get(path);
        if (ready != null) { image.setImageBitmap(ready); return; }
        loader.execute(() -> {
            Bitmap known = pictures.get(path), bitmap = known != null ? known : read(path);
            if (bitmap != null) pictures.put(path, bitmap);
            image.post(() -> { if (bitmap == null) image.setVisibility(View.GONE); else image.setImageBitmap(bitmap); });
        });
    }

    private static Bitmap read(String path) {
        try {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, options);
            options.inSampleSize = 1;
            while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > PICTURE) options.inSampleSize *= 2;
            options.inJustDecodeBounds = false;
            return BitmapFactory.decodeFile(path, options);
        } catch (OutOfMemoryError e) { return null; }
    }
}
