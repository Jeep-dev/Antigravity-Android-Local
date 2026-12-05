package com.jeep.antigravity;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.bottomsheet.BottomSheetDragHandleView;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

/** Material 3 BottomSheetDialogs, cards, switches, segmented buttons, and inputs. */
final class Sheets extends Part {
    interface TextSave { void save(String text, Runnable done, Runnable fail); }

    boolean tiled;
    private final java.util.Set<Dialog> openDialogs = new java.util.HashSet<>();

    Sheets(MainActivity app) { super(app); }

    void dismissAll() {
        for (Dialog d : new java.util.ArrayList<>(openDialogs)) {
            try {
                if (d.isShowing()) d.dismiss();
            } catch (IllegalArgumentException ignored) {
                // window already detached
            }
        }
        openDialogs.clear();
    }

    Dialog sheet(String titleText, String sub) {
        Context m3 = Ui.m3(app);
        BottomSheetDialog d = new BottomSheetDialog(app, Themes.sheetStyle(app)) {
            @Override public void show() {
                if (app.isFinishing() || app.isDestroyed()) return;
                openDialogs.add(this);
                try {
                    super.show();
                } catch (RuntimeException e) {
                    openDialogs.remove(this);
                }
            }

            @Override public void dismiss() {
                openDialogs.remove(this);
                if (!isShowing()) return;
                try {
                    super.dismiss();
                } catch (IllegalArgumentException ignored) {
                    // window already detached
                }
            }
        };
        Themes.Theme theme = Themes.current(app);
        boolean isDark = Themes.dark(app);
        Themes.applyOverlay(d.getContext(), d.getContext().getTheme(), theme, isDark);
        LinearLayout box = Ui.column(m3);
        box.setPadding(dp(20), dp(4), dp(20), dp(22));

        BottomSheetDragHandleView handle = new BottomSheetDragHandleView(m3);
        handle.setImageTintList(ColorStateList.valueOf(col(R.color.borderStrong)));
        LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(-2, -2);
        gp.gravity = Gravity.CENTER_HORIZONTAL;
        gp.bottomMargin = dp(4);
        box.addView(handle, gp);

        TextView t = Ui.text(app, titleText, 21, R.color.text);
        t.setTypeface(Ui.MEDIUM);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        box.addView(t);
        if (sub != null && !sub.isEmpty()) {
            TextView s = Ui.text(app, sub, 13.5f, R.color.text2);
            s.setLineSpacing(0, 1.3f);
            s.setPadding(0, dp(6), 0, 0);
            box.addView(s);
        }

        ScrollView scroll = new ScrollView(m3) {
            @Override protected void onMeasure(int w, int h) {
                super.onMeasure(w, MeasureSpec.makeMeasureSpec((int) (getResources().getDisplayMetrics().heightPixels * 0.65f), MeasureSpec.AT_MOST));
            }

            @Override public void requestChildFocus(View child, View focused) {
                int y = getScrollY();
                super.requestChildFocus(child, focused);
                scrollTo(getScrollX(), y);
            }
        };
        LinearLayout content = Ui.column(m3);
        content.setPadding(0, dp(14), 0, 0);
        scroll.addView(content);
        box.addView(scroll, Ui.fill());
        box.setTag(content);
        d.setContentView(box);

        d.setOnShowListener(dialogInterface -> {
            FrameLayout bottomSheet = d.findViewById(com.google.android.material.R.id.design_bottom_sheet);
            if (bottomSheet != null) {
                GradientDrawable bg = Ui.round(col(R.color.surfaceLow), 0);
                float r = dp(28);
                bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
                bottomSheet.setBackground(bg);
                BottomSheetBehavior<FrameLayout> behavior = BottomSheetBehavior.from(bottomSheet);
                behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
                behavior.setSkipCollapsed(true);
            }
            Window w = d.getWindow();
            if (w != null) {
                w.setNavigationBarColor(col(R.color.surfaceLow));
                View dec = w.getDecorView();
                int flags = dec.getSystemUiVisibility();
                dec.setSystemUiVisibility(Themes.dark(app)
                        ? flags & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                        : flags | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            }
        });
        d.setOnDismissListener(dialogInterface -> openDialogs.remove(d));
        d.setCanceledOnTouchOutside(true);
        return d;
    }

    LinearLayout content(Dialog d) {
        ViewGroup root = d.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (root != null && root.getChildCount() > 0 && root.getChildAt(0).getTag() instanceof LinearLayout) {
            return (LinearLayout) root.getChildAt(0).getTag();
        }
        ViewGroup fallback = d.findViewById(android.R.id.content);
        return (LinearLayout) fallback.getChildAt(0).getTag();
    }

    LinearLayout card(Dialog d) {
        MaterialCardView outer = Ui.card(app, R.color.surface, 20, 0);
        LinearLayout card = Ui.column(app);
        card.setPadding(dp(4), dp(4), dp(4), dp(4));
        outer.addView(card, Ui.fill());
        content(d).addView(outer, Ui.fill());
        return card;
    }

    void cardMargins(View card, int l, int t, int r, int b) {
        View target = card.getParent() instanceof MaterialCardView ? (View) card.getParent() : card;
        Ui.margins(target, app, l, t, r, b);
    }

    /** A row: icon, label, and its value on the right. */
    void option(LinearLayout card, int iconRes, String label, String value, boolean danger, Runnable click) {
        if (tiled) { tileOption(card, iconRes, label, value, danger, click); return; }
        LinearLayout row = Ui.row(app);
        row.setPadding(dp(14), dp(6), dp(14), dp(6));
        row.setMinimumHeight(dp(52));
        if (click != null) row.setBackground(Ui.press(app, null, dp(16)));
        if (iconRes != 0) {
            FrameLayout iconBox = new FrameLayout(app);
            iconBox.setBackground(Ui.round(col(danger ? R.color.dangerSoft : R.color.secondaryContainer), dp(12)));
            iconBox.addView(Ui.icon(app, iconRes, 18, danger ? R.color.danger : R.color.onSecondaryContainer),
                    new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
            row.addView(iconBox, new LinearLayout.LayoutParams(dp(34), dp(34)));
            Ui.margins(iconBox, app, 0, 0, 12, 0);
        }
        TextView l = Ui.text(app, label, 15.5f, danger ? R.color.danger : R.color.text);
        l.setTypeface(Ui.MEDIUM);
        l.setSingleLine(true);
        l.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(l, new LinearLayout.LayoutParams(0, -2, 1));
        if (value != null && !value.isEmpty()) {
            TextView v = Ui.text(app, value, 13.5f, R.color.text3);
            v.setSingleLine(true);
            v.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            v.setMaxWidth((int) (app.getResources().getDisplayMetrics().widthPixels * 0.44f));
            v.setPadding(dp(12), 0, 0, 0);
            row.addView(v);
        }
        if (click != null) row.setOnClickListener(v -> click.run());
        card.addView(row, Ui.fill());
    }

    private void tileOption(LinearLayout card, int iconRes, String label, String value, boolean danger, Runnable click) {
        LinearLayout row = tileRow(card, iconRes, label, value, danger);
        if (click != null) row.setOnClickListener(v -> click.run());
    }

    private LinearLayout tileRow(LinearLayout card, int iconRes, String label, String value, boolean danger) {
        LinearLayout row = Ui.row(app);
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        row.setMinimumHeight(dp(64));
        if (iconRes != 0) {
            ImageView icon = Ui.icon(app, iconRes, 42, danger ? R.color.danger : R.color.onSecondaryContainer);
            icon.setPadding(dp(11), dp(11), dp(11), dp(11));
            icon.setBackground(Ui.round(col(danger ? R.color.dangerSoft : R.color.secondaryContainer), dp(14)));
            row.addView(icon);
            Ui.margins(icon, app, 0, 0, 14, 0);
        }
        LinearLayout words = Ui.column(app);
        TextView l = Ui.text(app, label, 16f, danger ? R.color.danger : R.color.text);
        l.setTypeface(Ui.MEDIUM);
        l.setSingleLine(true);
        l.setEllipsize(TextUtils.TruncateAt.END);
        words.addView(l);
        if (value != null && !value.isEmpty()) {
            TextView v = Ui.text(app, value, 13.5f, R.color.text2);
            v.setMaxLines(2);
            v.setEllipsize(TextUtils.TruncateAt.END);
            v.setLineSpacing(0, 1.18f);
            v.setPadding(0, dp(4), 0, 0);
            words.addView(v);
        }
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        card.addView(row, Ui.fill());
        return row;
    }

    /** Material 3 Switch row: tapping anywhere on the tile toggles the MaterialSwitch. */
    void toggle(LinearLayout card, String label, String about, boolean on, java.util.function.Consumer<Boolean> set) {
        LinearLayout row = tileRow(card, 0, label, about, false);
        MaterialSwitch sw = Ui.switchM3(app, on);
        row.addView(sw);
        Ui.margins(sw, app, 16, 0, 0, 0);
        Runnable[] pending = {null};
        row.setOnClickListener(v -> {
            sw.toggle();
            row.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK);
            if (pending[0] != null) ui.removeCallbacks(pending[0]);
            pending[0] = () -> {
                pending[0] = null;
                if (!app.isFinishing() && !app.isDestroyed()) set.accept(sw.isChecked());
            };
            ui.postDelayed(pending[0], 220);
        });
    }

    /** Material 3 Segmented Button Group choice row. */
    void choice(LinearLayout card, String label, String[] labels, int chosen, java.util.function.IntConsumer pick) {
        if (labels == null || labels.length == 0) return;
        int initial = Math.max(0, Math.min(labels.length - 1, chosen));
        LinearLayout tile = Ui.column(app);
        tile.setPadding(dp(16), dp(16), dp(16), dp(16));
        TextView title = Ui.text(app, label, 16f, R.color.text);
        title.setTypeface(Ui.MEDIUM);
        tile.addView(title);

        Context m3 = Ui.m3(app);
        MaterialButtonToggleGroup group = new MaterialButtonToggleGroup(m3);
        group.setSingleSelection(true);
        group.setSelectionRequired(true);
        int secCont = col(R.color.secondaryContainer);
        int onSecCont = col(R.color.onSecondaryContainer);
        int onSurf = col(R.color.text2);
        int outline = col(R.color.borderStrong);
        int[][] states = {{android.R.attr.state_checked}, {}};
        ColorStateList bgTint = new ColorStateList(states, new int[]{secCont, Color.TRANSPARENT});
        ColorStateList fgTint = new ColorStateList(states, new int[]{onSecCont, onSurf});

        MaterialButton[] btns = new MaterialButton[labels.length];
        for (int i = 0; i < labels.length; i++) {
            MaterialButton b = new MaterialButton(m3, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
            int id = View.generateViewId();
            b.setId(id);
            b.setText(labels[i]);
            b.setAllCaps(false);
            b.setTextSize(13.5f);
            b.setTypeface(Ui.MEDIUM);
            b.setCheckable(true);
            b.setSingleLine(true);
            b.setEllipsize(TextUtils.TruncateAt.END);
            b.setInsetTop(0);
            b.setInsetBottom(0);
            b.setMinHeight(dp(42));
            b.setMinimumHeight(dp(42));
            b.setPadding(dp(8), 0, dp(8), 0);
            b.setBackgroundTintList(bgTint);
            b.setTextColor(fgTint);
            b.setStrokeColor(ColorStateList.valueOf(outline));
            b.setStrokeWidth(Math.max(1, dp(1)));
            b.setRippleColor(ColorStateList.valueOf(col(R.color.active)));
            b.setIconResource(i == initial ? R.drawable.ic_check : 0);
            b.setIconSize(dp(16));
            b.setIconPadding(dp(6));
            b.setIconTint(ColorStateList.valueOf(onSecCont));
            b.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START);
            btns[i] = b;
            group.addView(b, new LinearLayout.LayoutParams(0, dp(42), 1));
        }
        group.check(btns[initial].getId());
        Runnable[] pending = {null};
        group.addOnButtonCheckedListener((g, checkedId, isChecked) -> {
            if (!isChecked) return;
            if (pending[0] != null) {
                ui.removeCallbacks(pending[0]);
                pending[0] = null;
            }
            for (int i = 0; i < btns.length; i++) {
                btns[i].setIconResource(btns[i].getId() == checkedId ? R.drawable.ic_check : 0);
            }
            for (int i = 0; i < btns.length; i++) {
                if (btns[i].getId() == checkedId) {
                    if (i != initial) {
                        int picked = i;
                        g.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK);
                        pending[0] = () -> {
                            pending[0] = null;
                            if (!app.isFinishing() && !app.isDestroyed()) pick.accept(picked);
                        };
                        ui.postDelayed(pending[0], 120);
                    }
                    break;
                }
            }
        });

        tile.addView(group, Ui.fill());
        Ui.margins(group, app, 0, 12, 0, 0);
        card.addView(tile, Ui.fill());
    }

    void check(LinearLayout card) {
        LinearLayout last = (LinearLayout) card.getChildAt(card.getChildCount() - 1);
        View tick = Ui.icon(app, R.drawable.ic_check, 19, R.color.accent);
        last.addView(tick);
        Ui.margins(tick, app, 12, 0, 0, 0);
    }

    TextView empty(LinearLayout card, String text) {
        TextView none = Ui.text(app, text, 14, R.color.text3);
        none.setGravity(Gravity.CENTER);
        none.setPadding(0, dp(18), 0, dp(18));
        card.addView(none, Ui.fill());
        return none;
    }

    void actions(Dialog sheet, TextView left, TextView right) {
        LinearLayout row = Ui.row(app);
        row.addView(left, new LinearLayout.LayoutParams(0, dp(44), 1));
        row.addView(right, new LinearLayout.LayoutParams(0, dp(44), 1));
        Ui.margins(right, app, 10, 0, 0, 0);
        content(sheet).addView(row, Ui.fill());
        Ui.margins(row, app, 0, 16, 0, 0);
    }

    MaterialButton button(String label, boolean accent, View.OnClickListener click) {
        MaterialButton b = accent ? Ui.filledButton(app, label, 0, click) : Ui.outlinedButton(app, label, 0, click);
        b.setLayoutParams(Ui.wrap());
        return b;
    }

    EditText field(Dialog sheet, String label, String value, String hint) {
        TextInputEditText f = new TextInputEditText(Ui.m3(app));
        f.setText(value);
        f.setSingleLine(true);
        f.setTypeface(Ui.MONO);
        f.setPadding(dp(14), dp(12), dp(14), dp(12));
        TextInputLayout til = Ui.inputLayout(app, label, f);
        if (hint != null && !hint.isEmpty()) {
            til.setPlaceholderText(hint);
            til.setPlaceholderTextColor(ColorStateList.valueOf(col(R.color.text3)));
        }
        content(sheet).addView(til, Ui.fill());
        Ui.margins(til, app, 0, 6, 0, 2);
        return f;
    }

    void textSheet(String title, String value, String hint, boolean multiLine,
                   java.util.function.BiConsumer<String, Runnable> save, Runnable back) {
        textSheet(title, value, hint, multiLine, (t, done, fail) -> {
            boolean[] completed = {false};
            Runnable reenable = () -> { if (!completed[0]) fail.run(); };
            ui.postDelayed(reenable, 1500);
            save.accept(t, () -> {
                completed[0] = true;
                ui.removeCallbacks(reenable);
                done.run();
            });
        }, back);
    }

    Dialog textSheet(String title, String value, String hint, boolean multiLine,
                     TextSave save, Runnable back) {
        Dialog sheet = sheet(title, null);
        TextInputEditText field = new TextInputEditText(Ui.m3(app));
        field.setText(value);
        field.setTextSize(15);
        field.setGravity(Gravity.TOP | Gravity.START);
        field.setPadding(dp(14), dp(12), dp(14), dp(12));
        if (multiLine) {
            field.setMinLines(6);
            field.setMaxLines(14);
            field.setTextSize(14);
        } else {
            field.setSingleLine(true);
            field.setTypeface(Ui.MONO);
        }
        TextInputLayout til = Ui.inputLayout(app, hint == null || hint.isEmpty() ? title : hint, field);
        content(sheet).addView(til, Ui.fill());
        MaterialButton cancel = button("取消", false, v -> { sheet.dismiss(); if (back != null) back.run(); });
        MaterialButton ok = button("保存", true, null);
        ok.setOnClickListener(v -> {
            if (!ok.isEnabled()) return;
            ok.setEnabled(false);
            save.save(field.getText() == null ? "" : field.getText().toString(), () -> {
                if (app.isFinishing() || app.isDestroyed() || !sheet.isShowing()) return;
                sheet.dismiss();
                if (back != null) back.run();
            }, () -> {
                if (app.isFinishing() || app.isDestroyed() || !sheet.isShowing()) return;
                ok.setEnabled(true);
            });
        });
        actions(sheet, cancel, ok);
        if (sheet.getWindow() != null) sheet.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        sheet.show();
        field.requestFocus();
        return sheet;
    }

    void textSheetMessage(String title, String text) {
        Dialog sheet = sheet(title, null);
        TextView t = Ui.text(app, text, 13, R.color.text2);
        t.setTypeface(Ui.MONO);
        t.setTextIsSelectable(true);
        content(sheet).addView(t, Ui.fill());
        sheet.show();
    }

    LinearLayout menuCard() {
        LinearLayout card = Ui.column(app);
        card.setPadding(dp(4), dp(6), dp(4), dp(6));
        card.setBackground(Ui.round(col(R.color.surface2), dp(20)));
        card.setElevation(dp(8));
        card.setClipToOutline(true);
        card.setMinimumWidth(dp(160));
        return card;
    }

    void menuItem(LinearLayout card, android.widget.PopupWindow pop, int icon, String label, String command, Runnable click) {
        LinearLayout row = Ui.row(app);
        row.setPadding(dp(14), 0, dp(16), 0);
        row.setMinimumHeight(dp(48));
        row.setBackground(Ui.press(app, null, dp(14)));
        row.addView(Ui.icon(app, icon, 20, R.color.text2));
        TextView l = Ui.text(app, label, 15.5f, R.color.text);
        l.setTypeface(Ui.MEDIUM);
        l.setPadding(dp(12), 0, command != null ? dp(12) : 0, 0);
        l.setSingleLine(true);
        row.addView(l, new LinearLayout.LayoutParams(0, -2, 1));
        if (command != null) {
            TextView c = Ui.text(app, command, 12f, R.color.text3);
            c.setTypeface(Ui.MONO);
            row.addView(c);
        }
        row.setOnClickListener(v -> {
            pop.dismiss();
            click.run();
        });
        card.addView(row, Ui.fill());
    }
}
