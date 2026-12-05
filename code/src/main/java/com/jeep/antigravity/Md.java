package com.jeep.antigravity;

import android.content.Context;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ClickableSpan;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.card.MaterialCardView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.noties.markwon.AbstractMarkwonPlugin;
import io.noties.markwon.Markwon;
import io.noties.markwon.core.MarkwonTheme;
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin;
import io.noties.markwon.ext.tables.TablePlugin;
import io.noties.markwon.movement.MovementMethodPlugin;
import io.noties.markwon.ext.tables.TableTheme;

/** Markdown in native views: prose through Markwon, fenced code as cards with a copy button. */
final class Md {
    private static final Pattern FENCE = Pattern.compile("^\\s*(`{3,}|~{3,})\\s*([^`\\s]*).*$");
    /** A table's second line: |---|:--:| */
    private static final Pattern TABLE_RULE = Pattern.compile("^\\s*\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)*\\|?\\s*$");
    /** A line that is only a picture: ![alt](where "title") */
    private static final Pattern IMAGE = Pattern.compile("^\\s*!\\[([^\\]]*)\\]\\(\\s*<?([^)>\\s]+)>?(?:\\s+[\"'][^\"']*[\"'])?\\s*\\)\\s*$");
    /** An inline picture inside a line: ![alt](where "title") */
    private static final Pattern INLINE_IMAGE = Pattern.compile("!\\[([^\\]]*)\\]\\(\\s*<?([^)>\\s]+)>?(?:\\s+[\"'][^\"']*[\"'])?\\s*\\)");
    /** A local image link inside prose: [label](file:///.../foo.png) */
    private static final Pattern FILE_IMAGE_LINK = Pattern.compile("(?<!\\!)\\[([^\\]]*)\\]\\(\\s*<?(file://[^)>\\s#?]+\\.(?i:png|jpe?g|webp|gif|bmp|heic|heif)(?:[#?][^)>\\s]*)?)>?(?:\\s+[\"'][^\"']*[\"'])?\\s*\\)");

    private final Context c;
    private Markwon markwon;
    /** Bumped when the conversation font changes: text set before is set again. */
    private int fontGen;
    private final Consumer<String> copy;
    private final Consumer<String> openLink;
    /** A picture's path in the userland (absolute, ~/…, or from the conversation's folder) as a file. */
    private final java.util.function.Function<String, java.io.File> files;
    private final java.util.WeakHashMap<TextView, View.OnLayoutChangeListener> pendingLayouts = new java.util.WeakHashMap<>();

    Md(Context c, Consumer<String> copy, Consumer<String> openLink, java.util.function.Function<String, java.io.File> files) {
        this.c = c;
        this.copy = copy;
        this.openLink = openLink;
        this.files = files;
        markwon = build();
    }

    /** The conversation font changed: headings and text take it on their next update. */
    void fontChanged() {
        markwon = build();
        fontGen++;
    }

    private Markwon build() {
        TableTheme table = TableTheme.buildWithDefaults(c)
                .tableBorderColor(Ui.color(c, R.color.border))
                .tableBorderWidth(Ui.dp(c, 1))
                .tableCellPadding(Ui.dp(c, 8))
                .tableHeaderRowBackgroundColor(Ui.color(c, R.color.surface2))
                .tableEvenRowBackgroundColor(Ui.color(c, R.color.bg))
                .tableOddRowBackgroundColor(Ui.color(c, R.color.bg))
                .build();
        return Markwon.builder(c)
                .usePlugin(StrikethroughPlugin.create())
                .usePlugin(TablePlugin.create(table))
                .usePlugin(new Links())
                .usePlugin(MovementMethodPlugin.none()) // links: links(); no tap on one after a long press
                .usePlugin(new AbstractMarkwonPlugin() {
                    @Override public void configureTheme(MarkwonTheme.Builder b) {
                        int inlineBg = Themes.alpha(Ui.color(c, R.color.accent), Themes.dark(c) ? 0.16f : 0.09f);
                        b.codeTextColor(Ui.color(c, R.color.inlineCode))
                                .codeBackgroundColor(inlineBg)
                                .codeTypeface(Ui.MONO)
                                .codeTextSize((int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13, c.getResources().getDisplayMetrics()))
                                .codeBlockTextColor(Ui.color(c, R.color.text))
                                .codeBlockBackgroundColor(Ui.color(c, R.color.codeBg))
                                .linkColor(Ui.color(c, R.color.accentPress))
                                .blockQuoteColor(Ui.color(c, R.color.borderStrong))
                                .blockMargin(Ui.dp(c, 18))
                                .bulletWidth(Ui.dp(c, 5))
                                .listItemColor(Ui.color(c, R.color.text2))
                                .headingBreakHeight(0)
                                .headingTypeface(Fonts.body(c))
                                .headingTextSizeMultipliers(new float[]{1.4f, 1.25f, 1.12f, 1f, 1f, 1f})
                                .thematicBreakColor(Ui.color(c, R.color.border));
                    }
                })
                .build();
    }

    /**
     * Text, code and table segments of a reply; an unclosed fence (still streaming) is code.
     * Tables are views of their own: Markwon's measure their rows after drawing, so a table being
     * streamed changed height on every update and shook the list.
     */
    static List<String[]> split(String text) {
        List<String[]> out = new ArrayList<>();
        StringBuilder prose = new StringBuilder();
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            Matcher picture = lines[i].contains("![") ? IMAGE.matcher(lines[i]) : null;
            if (picture != null && picture.matches()) {
                if (prose.toString().trim().length() > 0) out.add(new String[]{"text", prose.toString()});
                prose.setLength(0);
                out.add(new String[]{"image", picture.group(2), picture.group(1)});
                continue;
            }
            if (lines[i].contains("|") && i + 1 < lines.length && lines[i + 1].contains("-") && lines[i + 1].contains("|")
                    && TABLE_RULE.matcher(lines[i + 1]).matches()) {
                StringBuilder table = new StringBuilder(lines[i]).append('\n').append(lines[i + 1]);
                int j = i + 2;
                for (; j < lines.length && lines[j].contains("|") && !lines[j].trim().isEmpty(); j++) table.append('\n').append(lines[j]);
                if (prose.toString().trim().length() > 0) out.add(new String[]{"text", prose.toString()});
                prose.setLength(0);
                out.add(new String[]{"table", table.toString()});
                i = j - 1;
                continue;
            }
            String ln = lines[i];
            int k = 0;
            while (k < ln.length() && ln.charAt(k) == ' ') k++;
            char firstCh = k < ln.length() ? ln.charAt(k) : 0;
            Matcher m = (firstCh == '`' || firstCh == '~') ? FENCE.matcher(ln) : null;
            if (m == null || !m.matches() || (m.group(1).startsWith("`") && ln.substring(m.end(1)).contains("`"))) {
                prose.append(lines[i]).append('\n');
                if (lines[i].contains("![") || lines[i].contains("file://")) {
                    List<String[]> found = new ArrayList<>();
                    if (lines[i].contains("![")) {
                        Matcher im = INLINE_IMAGE.matcher(lines[i]);
                        while (im.find()) found.add(new String[]{"image", im.group(2), im.group(1)});
                    }
                    if (lines[i].contains("file://")) {
                        Matcher fm = FILE_IMAGE_LINK.matcher(lines[i]);
                        while (fm.find()) found.add(new String[]{"image", fm.group(2), fm.group(1), "link"});
                    }
                    if (!found.isEmpty()) {
                        if (prose.toString().trim().length() > 0) out.add(new String[]{"text", prose.toString()});
                        prose.setLength(0);
                        out.addAll(found);
                    }
                }
                continue;
            }
            String fence = m.group(1);
            String lang = m.group(2);
            StringBuilder code = new StringBuilder();
            int j = i + 1;
            for (; j < lines.length; j++) {
                if (lines[j].trim().startsWith(fence) && lines[j].trim().replace(fence.substring(0, 1), "").isEmpty()) break;
                if (code.length() > 0) code.append('\n');
                code.append(lines[j]);
            }
            if (prose.toString().trim().length() > 0) out.add(new String[]{"text", prose.toString()});
            prose.setLength(0);
            out.add(new String[]{"code", code.toString(), lang});
            i = j;
        }
        if (prose.toString().trim().length() > 0) out.add(new String[]{"text", prose.toString()});
        return out;
    }

    /**
     * Fills the container with views for the reply text, reusing the views already there (a reply
     * being streamed keeps its views, their widths and the reader's place).
     */
    void render(LinearLayout box, String text) {
        List<String[]> parts = split(text);
        for (int i = 0; i < parts.size(); i++) {
            String[] p = parts.get(i);
            View old = i < box.getChildCount() ? box.getChildAt(i) : null;
            if (old != null && p[0].equals(old.getTag())) {
                if ("code".equals(p[0])) updateCode(old, p[1], p[2]);
                else if ("table".equals(p[0])) fillTable(old, p[1]);
                else if ("image".equals(p[0])) {
                    if (!p[1].equals(old.getTag(R.id.markdown))) {
                        box.removeViewAt(i);
                        View v = picture(p[1], p[2], p.length > 3);
                        if (i > 0) Ui.margins(v, c, 0, 14, 0, 0);
                        box.addView(v, i);
                    }
                }
                else setProse((TextView) old, p[1]);
                continue;
            }
            while (box.getChildCount() > i) box.removeViewAt(i);
            View v = "code".equals(p[0]) ? code(p[1], p[2]) : "table".equals(p[0]) ? table(p[1])
                    : "image".equals(p[0]) ? picture(p[1], p[2], p.length > 3) : prose(p[1]);
            if (i > 0) Ui.margins(v, c, 0, 14, 0, 0);
            box.addView(v);
        }
        while (box.getChildCount() > parts.size()) box.removeViewAt(parts.size());
    }

    /** Markdown as the text it shows, without its marks. */
    String plain(String markdown) {
        return renderMarkdown(markdown.trim()).toString();
    }

    /**
     * Private-use sentinel inserted inside emphasis delimiters when punctuation borders CJK/word
     * text (e.g. 这是**《标题》**：), where CommonMark's flanking rules otherwise leave literal `**`.
     * Stripped from the rendered Spanned right after parsing so text, selection and /find stay exact.
     */
    private static final char CJK_PAD = '\uE000';

    private Spanned renderMarkdown(String md) {
        String patched = fixCjkEmphasis(md);
        Spanned parsed = markwon.toMarkdown(patched);
        if (patched.equals(md)) return parsed;
        SpannableStringBuilder sb = parsed instanceof SpannableStringBuilder
                ? (SpannableStringBuilder) parsed : new SpannableStringBuilder(parsed);
        for (int i = sb.length() - 1; i >= 0; i--) {
            if (sb.charAt(i) == CJK_PAD) sb.delete(i, i + 1);
        }
        return sb;
    }

    static String fixCjkEmphasis(String md) {
        if (md == null || md.length() < 4 || md.indexOf(CJK_PAD) >= 0
                || (md.indexOf("**") < 0 && md.indexOf("~~") < 0)) return md;
        int n = md.length();
        StringBuilder out = null;
        int copied = 0;
        int i = 0;
        while (i < n) {
            char ch = md.charAt(i);
            if (ch == '\\' && i + 1 < n) { i += 2; continue; }
            if (ch == '`') {
                int end = skipCodeSpan(md, i);
                i = end > i ? end : i + 1;
                continue;
            }
            if (ch == ']' && i + 1 < n && md.charAt(i + 1) == '(') {
                int end = skipLinkDest(md, i + 1);
                i = end > i + 1 ? end : i + 1;
                continue;
            }
            if (ch == '*' || ch == '~') {
                int run = i;
                while (run < n && md.charAt(run) == ch) run++;
                int len = run - i;
                if ((ch == '*' && (len == 2 || len == 3)) || (ch == '~' && len == 2)) {
                    int innerStart = run;
                    if (innerStart < n && !Character.isWhitespace(md.codePointAt(innerStart))) {
                        int close = findClosingDelim(md, innerStart, ch, len);
                        if (close > innerStart) {
                            int firstCp = md.codePointAt(innerStart);
                            int lastCp = md.codePointBefore(close);
                            boolean padLeft = isPunctOrSymbol(firstCp);
                            boolean padRight = isPunctOrSymbol(lastCp);
                            if (padLeft || padRight) {
                                if (out == null) out = new StringBuilder(n + 16);
                                out.append(md, copied, innerStart);
                                if (padLeft) out.append(CJK_PAD);
                                out.append(md, innerStart, close);
                                if (padRight) out.append(CJK_PAD);
                                out.append(md, close, close + len);
                                copied = i = close + len;
                                continue;
                            }
                            i = close + len;
                            continue;
                        }
                    }
                }
                i = run;
                continue;
            }
            i++;
        }
        if (out == null) return md;
        out.append(md, copied, n);
        return out.toString();
    }

    private static int skipLinkDest(String s, int openParen) {
        int n = s.length(), i = openParen + 1, depth = 1;
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < n) { i += 2; continue; }
            if (c == '\n') return openParen;
            if (c == '(') depth++;
            else if (c == ')') {
                if (--depth == 0) return i + 1;
            }
            i++;
        }
        return openParen;
    }

    private static int skipCodeSpan(String s, int start) {
        int n = s.length(), ticks = 0;
        while (start + ticks < n && s.charAt(start + ticks) == '`') ticks++;
        int i = start + ticks;
        while (i < n) {
            if (s.charAt(i) == '`') {
                int j = i;
                while (j < n && s.charAt(j) == '`') j++;
                if (j - i == ticks) return j;
                i = j;
            } else i++;
        }
        return start;
    }

    private static int findClosingDelim(String s, int from, char ch, int len) {
        int n = s.length(), i = from;
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < n) { i += 2; continue; }
            if (c == '`') {
                int end = skipCodeSpan(s, i);
                i = end > i ? end : i + 1;
                continue;
            }
            if (c == ']' && i + 1 < n && s.charAt(i + 1) == '(') {
                int end = skipLinkDest(s, i + 1);
                i = end > i + 1 ? end : i + 1;
                continue;
            }
            if (c == '\n' && i + 1 < n && s.charAt(i + 1) == '\n') return -1;
            if (c == ch) {
                int run = i;
                while (run < n && s.charAt(run) == ch) run++;
                if (run - i == len && i > from && !Character.isWhitespace(s.codePointBefore(i))) return i;
                i = run;
                continue;
            }
            i++;
        }
        return -1;
    }

    private static boolean isPunctOrSymbol(int cp) {
        int t = Character.getType(cp);
        return t == Character.CONNECTOR_PUNCTUATION
                || t == Character.DASH_PUNCTUATION
                || t == Character.START_PUNCTUATION
                || t == Character.END_PUNCTUATION
                || t == Character.INITIAL_QUOTE_PUNCTUATION
                || t == Character.FINAL_QUOTE_PUNCTUATION
                || t == Character.OTHER_PUNCTUATION
                || t == Character.MATH_SYMBOL
                || t == Character.CURRENCY_SYMBOL
                || t == Character.MODIFIER_SYMBOL
                || t == Character.OTHER_SYMBOL;
    }

    TextView prose(String markdown) {
        TextView t = new TextView(c);
        t.setTag("text");
        t.setLayoutParams(Ui.fill());
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        t.setTextColor(Ui.color(c, R.color.text));
        t.setLineSpacing(0, 1.05f);
        t.setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE);
        links(t);
        setProse(t, markdown);
        return t;
    }

    private void setProse(TextView t, String markdown) {
        String md = markdown.trim();
        if (md.equals(t.getTag(R.id.markdown)) && Integer.valueOf(fontGen).equals(t.getTag(R.id.font))) return;
        t.setTag(R.id.markdown, md);
        t.setTag(R.id.font, fontGen);
        t.setTypeface(Fonts.body(c));
        markwon.setParsedMarkdown(t, renderMarkdown(md));
        if (t.getWidth() == 0 && md.contains("|") && !pendingLayouts.containsKey(t)) {
            // Tables size their columns from the text's width: render again once that is known.
            View.OnLayoutChangeListener l = new View.OnLayoutChangeListener() {
                @Override public void onLayoutChange(View v, int l, int top, int r, int b, int ol, int ot, int or, int ob) {
                    if (r - l == 0) return;
                    t.removeOnLayoutChangeListener(this);
                    pendingLayouts.remove(t);
                    t.post(() -> {
                        String cur = (String) t.getTag(R.id.markdown);
                        if (cur != null) markwon.setParsedMarkdown(t, renderMarkdown(cur));
                    });
                }
            };
            pendingLayouts.put(t, l);
            t.addOnLayoutChangeListener(l);
        }
    }

    private View table(String markdown) {
        MaterialCardView card = Ui.card(c, R.color.surfaceLow, 16, 0);
        card.setTag("table");
        card.setLayoutParams(Ui.fill());
        HorizontalScrollView scroll = new HorizontalScrollView(c);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setFillViewport(true);
        android.widget.TableLayout t = new android.widget.TableLayout(c);
        t.setStretchAllColumns(true);
        t.setBackgroundColor(Ui.color(c, R.color.border));
        int line = Math.max(1, Ui.dp(c, 0.5f));
        t.setPadding(0, 0, 0, 0);
        scroll.addView(t, new android.widget.FrameLayout.LayoutParams(-1, -2));
        card.addView(scroll, new FrameLayout.LayoutParams(-1, -2));
        fillTable(card, markdown);
        return card;
    }

    /** Rows of cells, each measured as it is laid out: the same height on every update. */
    private void fillTable(View card, String markdown) {
        if (markdown.equals(card.getTag(R.id.markdown)) && Integer.valueOf(fontGen).equals(card.getTag(R.id.font))) return;
        card.setTag(R.id.markdown, markdown);
        card.setTag(R.id.font, fontGen);
        ViewGroup scroll = (ViewGroup) ((ViewGroup) card).getChildAt(0);
        android.widget.TableLayout t = (android.widget.TableLayout) scroll.getChildAt(0);
        String[] lines = markdown.split("\n");
        List<String> aligns = cells(lines[1]);
        int line = Math.max(1, Ui.dp(c, 0.5f));
        int maxCell = (int) (c.getResources().getDisplayMetrics().widthPixels * 0.7f);
        int r = 0;
        for (int i = 0; i < lines.length; i++) {
            if (i == 1) continue;
            List<String> cells = cells(lines[i]);
            android.widget.TableRow row = r < t.getChildCount() ? (android.widget.TableRow) t.getChildAt(r) : null;
            if (row == null) {
                row = new android.widget.TableRow(c);
                t.addView(row);
            }
            int n = Math.max(cells.size(), aligns.size());
            int rowBg = Ui.color(c, i == 0 ? R.color.secondaryContainer : (r % 2 == 1 ? R.color.surfaceLowest : R.color.surfaceLow));
            int rowFg = Ui.color(c, i == 0 ? R.color.onSecondaryContainer : R.color.text);
            for (int k = 0; k < n; k++) {
                TextView cell = k < row.getChildCount() ? (TextView) row.getChildAt(k) : null;
                if (cell == null) {
                    cell = new TextView(c);
                    cell.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
                    cell.setLineSpacing(0, 1.15f);
                    cell.setMaxWidth(maxCell);
                    cell.setPadding(Ui.dp(c, 12), Ui.dp(c, 9), Ui.dp(c, 12), Ui.dp(c, 9));
                    links(cell);
                    android.widget.TableRow.LayoutParams lp = new android.widget.TableRow.LayoutParams(-2, -1);
                    lp.setMargins(0, 0, k < n - 1 ? line : 0, line);
                    row.addView(cell, lp);
                } else {
                    android.widget.TableRow.LayoutParams lp = (android.widget.TableRow.LayoutParams) cell.getLayoutParams();
                    int rm = k < n - 1 ? line : 0;
                    if (lp.rightMargin != rm) {
                        lp.rightMargin = rm;
                        cell.setLayoutParams(lp);
                    }
                }
                cell.setTextColor(rowFg);
                cell.setBackgroundColor(rowBg);
                String a = k < aligns.size() ? aligns.get(k) : "";
                cell.setGravity(a.startsWith(":") && a.endsWith(":") ? android.view.Gravity.CENTER_HORIZONTAL
                        : a.endsWith(":") ? android.view.Gravity.END : android.view.Gravity.START);
                String md = k < cells.size() ? cells.get(k) : "";
                cell.setTypeface(i == 0 ? boldBody() : Fonts.body(c));
                if (!md.equals(cell.getTag(R.id.markdown)) || cell.getTag(R.id.font) == null || (int) cell.getTag(R.id.font) != fontGen) {
                    cell.setTag(R.id.font, fontGen);
                    cell.setTag(R.id.markdown, md);
                    cell.setText(cellText(md));
                }
            }
            while (row.getChildCount() > n) row.removeViewAt(n);
            r++;
        }
        while (t.getChildCount() > r) t.removeViewAt(r);
    }

    private android.graphics.Typeface cachedBold;
    private int cachedBoldGen = -1;

    private android.graphics.Typeface boldBody() {
        if (cachedBold == null || cachedBoldGen != fontGen) {
            cachedBold = android.graphics.Typeface.create(Fonts.body(c), android.graphics.Typeface.BOLD);
            cachedBoldGen = fontGen;
        }
        return cachedBold;
    }

    /** What a table cell shows: its Markdown rendered, without the line ends after it. */
    private CharSequence cellText(String markdown) {
        CharSequence styled = renderMarkdown(markdown);
        int end = styled.length();
        while (end > 0 && Character.isWhitespace(styled.charAt(end - 1))) end--;
        return styled.subSequence(0, end);
    }

    /**
     * The texts /find looks in for a reply, one for each of its views that takes marks and in the order
     * of the views (render): prose as it shows, not as it was written (a link's address, the language
     * after a fence and a table's rules are not on the screen), the code, and each cell of a table.
     */
    List<String> findable(String text) {
        List<String> out = new ArrayList<>();
        for (String[] p : split(text)) {
            if ("code".equals(p[0])) out.add(p[1]);
            else if ("table".equals(p[0])) {
                String[] lines = p[1].split("\n");
                int aligned = cells(lines[1]).size();
                for (int i = 0; i < lines.length; i++) {
                    if (i == 1) continue;
                    List<String> cells = cells(lines[i]);
                    for (int k = 0; k < Math.max(cells.size(), aligned); k++) out.add(cellText(k < cells.size() ? cells.get(k) : "").toString());
                }
            } else if (!"image".equals(p[0])) out.add(plain(p[1]));
        }
        return out;
    }

    /** A table line's cells: | a | b | → [a, b]; \| stays in its cell. */
    private static List<String> cells(String line) {
        String s = line.trim();
        if (s.startsWith("|")) s = s.substring(1);
        if (s.endsWith("|") && !s.endsWith("\\|")) s = s.substring(0, s.length() - 1);
        List<String> out = new ArrayList<>();
        for (String cell : s.split("(?<!\\\\)\\|", -1)) out.add(cell.trim().replace("\\|", "|"));
        return out;
    }

    /**
     * A picture in the reply: a file Claude made or a web address; a tap shows it whole. One on the
     * web is fetched only when tapped: what a reply shows must not send what Claude read anywhere.
     */
    private View picture(String where, String alt, boolean optional) {
        LinearLayout box = Ui.column(c);
        box.setTag("image");
        box.setTag(R.id.markdown, where);
        box.setLayoutParams(Ui.fill());
        if (where.startsWith("http://") || where.startsWith("https://")) {
            LinearLayout ask = Ui.row(c);
            ask.setPadding(Ui.dp(c, 14), Ui.dp(c, 10), Ui.dp(c, 16), Ui.dp(c, 10));
            ask.setBackground(Ui.press(c, Ui.round(Ui.color(c, R.color.secondaryContainer), Ui.dp(c, 16)), Ui.dp(c, 16)));
            ask.addView(Ui.icon(c, R.drawable.ic_image, 17, R.color.onSecondaryContainer));
            String host = android.net.Uri.parse(where).getHost();
            TextView name = Ui.text(c, alt.trim().isEmpty() ? (host != null ? host : where) : alt.trim(), 14, R.color.onSecondaryContainer);
            name.setTypeface(Ui.MEDIUM);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            name.setPadding(Ui.dp(c, 8), 0, 0, 0);
            ask.addView(name);
            ask.setOnClickListener(v -> {
                box.removeAllViews();
                show(box, where, where, null, alt, false);
            });
            box.addView(ask, Ui.wrap());
            return box;
        }
        boolean data = where.startsWith("data:");
        java.io.File file = null;
        if (!data) {
            String path = where.startsWith("file://") ? where.substring(7) : where;
            int hash = path.indexOf('#');
            if (hash >= 0) path = path.substring(0, hash);
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            file = files.apply(path);
            if (optional && (file == null || !file.isFile())) {
                box.setVisibility(View.GONE);
                return box;
            }
        }
        show(box, where, data ? where : null, file, alt, optional);
        return box;
    }

    private void show(LinearLayout box, String where, String src, java.io.File file, String alt, boolean optional) {
        ImageView img = new ImageView(c);
        img.setAdjustViewBounds(true);
        img.setScaleType(ImageView.ScaleType.FIT_START);
        img.setMaxHeight((int) (c.getResources().getDisplayMetrics().heightPixels * 0.6f));
        img.setBackground(Ui.round(Ui.color(c, R.color.surface), Ui.dp(c, 16)));
        img.setClipToOutline(true);
        img.setContentDescription(alt);
        img.setOnClickListener(v -> Images.show(c, src, file));
        box.addView(img, Ui.wrap());
        Images.load(img, src, file, c.getResources().getDisplayMetrics().widthPixels, () -> {
            box.removeAllViews();
            if (optional) {
                box.setVisibility(View.GONE);
                return;
            }
            TextView t = Ui.text(c, "图片打不开：" + where, 13, R.color.text3);
            t.setTypeface(Ui.MONO);
            box.addView(t);
        });
    }

    private void updateCode(View card, String code, String lang) {
        TextView name = card.findViewWithTag("lang");
        TextView body = card.findViewWithTag("body");
        name.setText(lang.isEmpty() ? "代码" : lang);
        if (!code.contentEquals(body.getText())) body.setText(Highlight.code(c, code, lang));
        card.setTag(R.id.markdown, code);
    }

    private View code(String code, String lang) {
        MaterialCardView card = Ui.card(c, R.color.codeBg, 18, 0);
        card.setTag("code");
        card.setTag(R.id.markdown, code);
        card.setLayoutParams(Ui.fill());
        LinearLayout inner = Ui.column(c);

        LinearLayout head = Ui.row(c);
        head.setBackgroundColor(Ui.color(c, R.color.surface2));
        head.setPadding(Ui.dp(c, 14), Ui.dp(c, 6), Ui.dp(c, 10), Ui.dp(c, 6));
        head.setMinimumHeight(Ui.dp(c, 40));
        TextView name = Ui.text(c, lang.isEmpty() ? "代码" : lang, 12f, R.color.onSecondaryContainer);
        name.setTag("lang");
        name.setTypeface(Ui.MEDIUM);
        name.setPadding(Ui.dp(c, 10), Ui.dp(c, 4), Ui.dp(c, 10), Ui.dp(c, 4));
        name.setBackground(Ui.round(Ui.color(c, R.color.secondaryContainer), Ui.dp(c, 10)));
        head.addView(name, Ui.wrap());
        head.addView(new View(c), new LinearLayout.LayoutParams(0, 1, 1));

        LinearLayout copyBtn = Ui.row(c);
        copyBtn.setPadding(Ui.dp(c, 10), Ui.dp(c, 5), Ui.dp(c, 10), Ui.dp(c, 5));
        copyBtn.setBackground(Ui.press(c, Ui.round(Ui.color(c, R.color.surfaceHighest), Ui.dp(c, 12)), Ui.dp(c, 12)));
        ImageView copyIcon = Ui.icon(c, R.drawable.ic_copy, 14, R.color.text2);
        copyBtn.addView(copyIcon);
        TextView label = Ui.text(c, "复制", 12.5f, R.color.text2);
        label.setTypeface(Ui.MEDIUM);
        label.setPadding(Ui.dp(c, 5), 0, 0, 0);
        copyBtn.addView(label);
        copyBtn.setOnClickListener(v -> {
            copy.accept((String) card.getTag(R.id.markdown));
            label.setText("已复制");
            copyIcon.setImageResource(R.drawable.ic_check);
            copyBtn.postDelayed(() -> {
                label.setText("复制");
                copyIcon.setImageResource(R.drawable.ic_copy);
            }, 1500);
        });
        head.addView(copyBtn);
        inner.addView(head, Ui.fill());

        HorizontalScrollView scroll = new HorizontalScrollView(c);
        scroll.setHorizontalScrollBarEnabled(false);
        TextView body = Ui.text(c, Highlight.code(c, code, lang), 13, R.color.text);
        body.setTag("body");
        body.setTag(R.id.findable, true);
        body.setTypeface(Ui.MONO);
        body.setLineSpacing(0, 1.2f);
        body.setPadding(Ui.dp(c, 14), Ui.dp(c, 12), Ui.dp(c, 14), Ui.dp(c, 12));
        body.setHorizontallyScrolling(true);
        scroll.addView(body, new FrameLayout.LayoutParams(-2, -2));
        inner.addView(scroll, Ui.fill());
        card.addView(inner, Ui.fill());
        return card;
    }

    /** Links that open with a tap. The text is not selectable: a long press is the thread's (its menu). */
    void links(TextView t) {
        t.setTag(R.id.findable, true);
        t.setOnTouchListener((v, e) -> {
            if (e.getAction() != MotionEvent.ACTION_UP || !(t.getText() instanceof Spanned)) return false;
            if (e.getEventTime() - e.getDownTime() > 350) return false;
            Layout layout = t.getLayout();
            if (layout == null) return false;
            int x = (int) e.getX() - t.getTotalPaddingLeft() + t.getScrollX();
            int y = (int) e.getY() - t.getTotalPaddingTop() + t.getScrollY();
            int line = layout.getLineForVertical(y);
            if (x < layout.getLineLeft(line) || x > layout.getLineRight(line)) return false;
            int off = layout.getOffsetForHorizontal(line, x);
            ClickableSpan[] links = ((Spanned) t.getText()).getSpans(off, off, ClickableSpan.class);
            if (links.length == 0) return false;
            t.cancelLongPress(); // the up is taken here: the menu must not open after the tap
            t.setPressed(false);
            if (links[0] instanceof android.text.style.URLSpan) openLink.accept(((android.text.style.URLSpan) links[0]).getURL());
            else links[0].onClick(t);
            return true;
        });
    }
}
