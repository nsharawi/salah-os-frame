package com.paltech.salahos;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.DisplayMetrics;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import java.util.ArrayList;
import java.util.List;

/**
 * The Salah OS keyboard (Dean, Dec 2026; preview in project files keyboard/): the device's own keyboard, so every
 * field on the frame gets keys sized for it (56 px keys, 28 px labels, the frame type rule) and only the keys the
 * field needs. Layouts: English letters with a number row always on top (passwords need no page switch), Arabic
 * (the standard Arabic layout, Latin digits on top), symbols, a code pad (0-9 and A-F, for a TV's pairing code) and
 * digits. The page picks the layout and names the action key through SalahFrame.kbMode(mode, label) when a field
 * takes focus; without that, the field's own input type decides (a number field gets digits). Light or dark follows
 * the page (kbMode's third argument) or else the system. Drawn on one canvas: no layouts, no resources.
 */
public class SalahKeyboard extends InputMethodService {

    /* ---- what the page asked for (SalahFrame.kbMode), read when the keyboard opens and applied at once if it is open ---- */
    private static volatile String wantMode = "", wantLabel = "";
    private static volatile int wantDark = -1;
    private static volatile SalahKeyboard live;

    static void want(String mode, String label, int dark) {
        wantMode = mode == null ? "" : mode;
        wantLabel = label == null ? "" : label;
        wantDark = dark;
        final SalahKeyboard k = live;
        if (k != null) new Handler(Looper.getMainLooper()).post(new Runnable() { @Override public void run() { k.refresh(); } });
    }

    static final String LETTERS = "letters", ARABIC = "ar", SYMBOLS = "sym", CODE = "hex", DIGITS = "digits";

    private String layout = LETTERS;
    private String lang = "en";          /* the letters layout last used: English or Arabic (the globe key) */
    private int shift;                   /* 0 off, 1 next letter, 2 caps lock */
    private long lastShift;
    private EditorInfo info;
    private Board board;

    @Override public void onCreate() {
        super.onCreate();
        live = this;
        SharedPreferences p = getSharedPreferences("frame", Context.MODE_PRIVATE);
        lang = "ar".equals(p.getString("kb_lang", p.getString("ui_lang", "en"))) ? "ar" : "en";
    }

    @Override public void onDestroy() { if (live == this) live = null; super.onDestroy(); }

    @Override public View onCreateInputView() {
        board = new Board(this);
        return board;
    }

    /* Full screen editing would cover the page: never. */
    @Override public boolean onEvaluateFullscreenMode() { return false; }

    @Override public void onStartInputView(EditorInfo ei, boolean restarting) {
        super.onStartInputView(ei, restarting);
        info = ei;
        shift = 0;
        refresh();
    }

    /* The page names the layout on every field it focuses (an empty mode for a plain one), so a request is not
       cleared here: WebView can finish the old field's input after the page has already asked for the new one. */

    /** Picks the layout for the field in hand and redraws. */
    void refresh() {
        String m = wantMode;
        int cls = info == null ? InputType.TYPE_CLASS_TEXT : info.inputType & InputType.TYPE_MASK_CLASS;
        int var = info == null ? 0 : info.inputType & InputType.TYPE_MASK_VARIATION;
        if (CODE.equals(m)) layout = CODE;
        else if (DIGITS.equals(m)) layout = DIGITS;
        else if (cls == InputType.TYPE_CLASS_NUMBER || cls == InputType.TYPE_CLASS_PHONE || cls == InputType.TYPE_CLASS_DATETIME) layout = DIGITS;
        else if ("password".equals(m) || (cls == InputType.TYPE_CLASS_TEXT && (var == InputType.TYPE_TEXT_VARIATION_PASSWORD
                || var == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD || var == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD))) layout = LETTERS;   /* passwords start in Latin */
        else if ("en".equals(m)) layout = LETTERS;
        else if ("ar".equals(m)) layout = ARABIC;
        else if (!SYMBOLS.equals(layout) || info == null) layout = "ar".equals(lang) ? ARABIC : LETTERS;
        if (board != null) board.build();
    }

    boolean dark() {
        if (wantDark >= 0) return wantDark == 1;
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    /** The action key's name: the page's own word (Connect, Search, Pair), else the field's action. */
    String actionLabel() {
        boolean ar = ARABIC.equals(layout) || "ar".equals(lang) && !LETTERS.equals(layout) && !SYMBOLS.equals(layout);
        if (wantLabel != null && !wantLabel.isEmpty()) return wantLabel;
        int a = info == null ? 0 : info.imeOptions & EditorInfo.IME_MASK_ACTION;
        switch (a) {
            case EditorInfo.IME_ACTION_SEARCH: return ar ? "بحث" : "Search";
            case EditorInfo.IME_ACTION_NEXT: return ar ? "التالي" : "Next";
            case EditorInfo.IME_ACTION_GO: return ar ? "انتقال" : "Go";
            case EditorInfo.IME_ACTION_SEND: return ar ? "إرسال" : "Send";
            default: return ar ? "تم" : "Done";
        }
    }

    /* ---- typing ---- */
    void type(String s) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        if (LETTERS.equals(layout) && shift > 0) s = s.toUpperCase();
        ic.commitText(s, 1);
        if (shift == 1) { shift = 0; board.build(); }
    }

    void key(int code) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
        ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
    }

    void action() {
        int a = info == null ? 0 : info.imeOptions & EditorInfo.IME_MASK_ACTION;
        InputConnection ic = getCurrentInputConnection();
        if (ic != null && a == EditorInfo.IME_ACTION_NEXT) { ic.performEditorAction(a); return; }
        /* The page listens for Enter (WebView turns an editor action into one too, but not every version does). */
        key(KeyEvent.KEYCODE_ENTER);
    }

    void press(String id) {
        switch (id) {
            case "⌫": key(KeyEvent.KEYCODE_DEL); return;
            case "⇧": {
                long now = System.currentTimeMillis();
                shift = shift == 0 ? (now - lastShift < 400 ? 2 : 1) : (shift == 1 && now - lastShift < 400 ? 2 : 0);
                lastShift = now; board.build(); return;
            }
            case "↵": action(); return;
            case "🌐": {
                lang = "ar".equals(lang) ? "en" : "ar";
                getSharedPreferences("frame", Context.MODE_PRIVATE).edit().putString("kb_lang", lang).apply();
                layout = "ar".equals(lang) ? ARABIC : LETTERS; shift = 0; board.build(); return;
            }
            case "sym": layout = SYMBOLS; board.build(); return;
            case "abc": layout = "ar".equals(lang) ? ARABIC : LETTERS; board.build(); return;
            case "hide": requestHideSelf(0); return;
            case "space": type(" "); return;
            default: type(id);
        }
    }

    /* ---- the board: every key drawn on one canvas ---- */
    static final class Key {
        final String id, label; final int kind; final float w;   /* kind: 0 letter, 1 function, 2 action, 3 number row, 4 space, 5 gap */
        RectF r = new RectF();
        Key(String id, String label, int kind, float w) { this.id = id; this.label = label; this.kind = kind; this.w = w; }
    }

    final class Board extends View {
        final List<List<Key>> rows = new ArrayList<>();
        final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), text = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float s;                    /* frame px: the design is 1280 wide */
        Key down;
        final Handler h = new Handler(Looper.getMainLooper());
        final Runnable repeat = new Runnable() { @Override public void run() { if (down != null && "⌫".equals(down.id)) { press("⌫"); h.postDelayed(this, 60); } } };

        Board(Context c) {
            super(c);
            DisplayMetrics dm = c.getResources().getDisplayMetrics();
            s = Math.max(dm.widthPixels, dm.heightPixels) / 1280f;
            Typeface tf = null;
            try { tf = Typeface.createFromAsset(c.getAssets(), "fonts/Cairo.ttf"); } catch (Throwable ignored) { }
            if (tf != null) text.setTypeface(tf);
            text.setTextAlign(Paint.Align.CENTER);
            line.setStyle(Paint.Style.STROKE); line.setStrokeCap(Paint.Cap.ROUND); line.setStrokeJoin(Paint.Join.ROUND);
            build();
        }

        private List<Key> row(String chars, int kind) {
            List<Key> r = new ArrayList<>();
            for (int i = 0; i < chars.length(); ) { int cp = chars.codePointAt(i); String ch = new String(Character.toChars(cp)); r.add(new Key(ch, ch, kind, 1)); i += Character.charCount(cp); }
            return r;
        }

        void build() {
            rows.clear();
            boolean ar = "ar".equals(lang);
            String act = actionLabel();
            if (CODE.equals(layout)) {
                rows.add(row("1234567890", 0));
                List<Key> r = row("ABCDEF", 0); r.add(new Key("⌫", "⌫", 1, 1.5f)); rows.add(r);
                List<Key> b = new ArrayList<>(); b.add(new Key("hide", "hide", 1, 1.1f)); b.add(new Key("", "", 5, 6.9f)); b.add(new Key("↵", act, 2, 1.8f)); rows.add(b);
            } else if (DIGITS.equals(layout)) {
                rows.add(row("1234567890", 0));
                List<Key> b = new ArrayList<>(); b.add(new Key("hide", "hide", 1, 1.1f)); b.add(new Key("", "", 5, 5.4f)); b.add(new Key("⌫", "⌫", 1, 1.5f)); b.add(new Key("↵", act, 2, 1.8f)); rows.add(b);
            } else if (SYMBOLS.equals(layout)) {
                rows.add(row("1234567890", 3));
                rows.add(row("@#$_&-+()/", 0));
                rows.add(row("*\"':;!?~%=", 0));
                List<Key> r = new ArrayList<>(); r.add(new Key("abc", ar ? "أبج" : "ABC", 1, 1.4f)); r.addAll(row(",.<>[]{}", 0)); r.add(new Key("⌫", "⌫", 1, 1.4f)); rows.add(r);
                rows.add(bottom(ar, act));
            } else if (ARABIC.equals(layout)) {
                rows.add(row("1234567890", 3));
                rows.add(row("ضصثقفغعهخحج", 0));
                rows.add(row("شسيبلاتنمكط", 0));
                List<Key> r = row("ئءؤرىةوزظد", 0); r.add(new Key("⌫", "⌫", 1, 1)); rows.add(r);
                rows.add(bottom(true, act));
            } else {
                rows.add(row("1234567890", 3));
                rows.add(row(shift > 0 ? "QWERTYUIOP" : "qwertyuiop", 0));
                rows.add(row(shift > 0 ? "ASDFGHJKL" : "asdfghjkl", 0));
                List<Key> r = new ArrayList<>(); r.add(new Key("⇧", "⇧", 1, 1.4f)); r.addAll(row(shift > 0 ? "ZXCVBNM" : "zxcvbnm", 0)); r.add(new Key("⌫", "⌫", 1, 1.4f)); rows.add(r);
                rows.add(bottom(false, act));
            }
            requestLayout(); invalidate();
        }

        private List<Key> bottom(boolean ar, String act) {
            List<Key> b = new ArrayList<>();
            b.add(SYMBOLS.equals(layout) ? new Key("abc", ar ? "أبج" : "ABC", 1, 1.2f) : new Key("sym", ar ? "؟123" : "?#@", 1, 1.2f));
            b.add(new Key("🌐", "🌐", 1, 1.1f));
            b.add(new Key("space", ar ? "العربية" : "English", 4, 5f));
            b.add(new Key(ar ? "،" : ".", ar ? "،" : ".", 0, 1.1f));
            b.add(new Key("↵", act, 2, 1.8f));
            return b;
        }

        float keyH() { return 56 * s; }
        float gap() { return 8 * s; }

        @Override protected void onMeasure(int w, int hs) {
            int width = MeasureSpec.getSize(w);
            int hh = Math.round(rows.size() * keyH() + (rows.size() - 1) * gap() + 12 * s + 16 * s);
            setMeasuredDimension(width, hh);
        }

        private void place() {
            float W = getWidth(), pad = 16 * s, y = 12 * s, g = gap(), kh = keyH(), maxKey = 108 * s;
            boolean rtl = ARABIC.equals(layout);   /* Arabic runs right to left; the digits row keeps 1 at the left */
            for (List<Key> r : rows) {
                float units = 0; for (Key k : r) units += k.w;
                float unit = (W - 2 * pad - g * (r.size() - 1)) / units;
                /* letter rows keep keys at most 108 px wide and are centred; rows with wide keys fill the width */
                boolean plain = true; for (Key k : r) if (k.kind != 0 && k.kind != 3) plain = false;
                if (plain) unit = Math.min(unit, maxKey);
                float rowW = unit * units + g * (r.size() - 1);
                float x = (W - rowW) / 2;
                List<Key> order = r;
                if (rtl && r.get(0).kind != 3) { order = new ArrayList<>(r); java.util.Collections.reverse(order); }
                for (Key k : order) { float kw = unit * k.w; k.r.set(x, y, x + kw, y + kh); x += kw + g; }
                y += kh + g;
            }
        }

        @Override protected void onDraw(Canvas c) {
            place();
            boolean d = dark();
            /* M3 teal scheme (the brand scheme), light or dark: surface container for the board, keys a step lighter */
            int bg = d ? 0xFF1B2023 : 0xFFDEE3E6, keyC = d ? 0xFF303538 : 0xFFFFFFFF, numC = d ? 0xFF262B2E : 0xFFEEF2F4,
                fnC = d ? 0xFF334A52 : 0xFFCFE6F1, onFn = d ? 0xFFCFE6F1 : 0xFF344A52, actC = d ? 0xFF88D1EB : 0xFF00677F,
                onAct = d ? 0xFF003544 : 0xFFFFFFFF, on = d ? 0xFFDEE3E6 : 0xFF171C1F, pressC = d ? 0xFF41484B : 0xFFC0C8CC;
            c.drawColor(bg);
            float rad = 12 * s;
            for (List<Key> r : rows) for (Key k : r) {
                if (k.kind == 5) continue;
                int col = k.kind == 1 ? fnC : k.kind == 2 ? actC : k.kind == 3 ? numC : keyC;
                if (k == down) col = k.kind == 2 ? (d ? 0xFFB6EAFF : 0xFF004D60) : pressC;
                if ("⇧".equals(k.id) && shift > 0) col = actC;
                fill.setColor(col);
                c.drawRoundRect(k.r, rad, rad, fill);
                int fg = k.kind == 1 ? ("⇧".equals(k.id) && shift > 0 ? onAct : onFn) : k.kind == 2 ? onAct : on;
                if (icon(c, k, fg)) continue;
                text.setColor(fg);
                text.setTextSize((k.kind == 1 || k.kind == 2 || k.kind == 4 ? 24 : 28) * s);
                text.setFakeBoldText(false);
                Paint.FontMetrics fm = text.getFontMetrics();
                c.drawText(k.label, k.r.centerX(), k.r.centerY() - (fm.ascent + fm.descent) / 2, text);
            }
        }

        /* Material outline icons, 28 px, 2 px stroke */
        private boolean icon(Canvas c, Key k, int col) {
            String id = k.id;
            if (!"⌫".equals(id) && !"⇧".equals(id) && !"🌐".equals(id) && !"hide".equals(id)) return false;
            float u = 28 * s / 24f, ox = k.r.centerX() - 12 * u, oy = k.r.centerY() - 12 * u;
            line.setColor(col); line.setStrokeWidth(2 * s);
            Path p = new Path();
            if ("⌫".equals(id)) {
                boolean rtl = ARABIC.equals(layout);
                p.moveTo(X(rtl, 21, ox, u), oy + 5 * u); p.lineTo(X(rtl, 9, ox, u), oy + 5 * u); p.lineTo(X(rtl, 3, ox, u), oy + 12 * u);
                p.lineTo(X(rtl, 9, ox, u), oy + 19 * u); p.lineTo(X(rtl, 21, ox, u), oy + 19 * u); p.close();
                p.moveTo(X(rtl, 12, ox, u), oy + 9 * u); p.lineTo(X(rtl, 18, ox, u), oy + 15 * u);
                p.moveTo(X(rtl, 18, ox, u), oy + 9 * u); p.lineTo(X(rtl, 12, ox, u), oy + 15 * u);
            } else if ("⇧".equals(id)) {
                p.moveTo(ox + 12 * u, oy + 4 * u); p.lineTo(ox + 20 * u, oy + 12 * u); p.lineTo(ox + 15 * u, oy + 12 * u); p.lineTo(ox + 15 * u, oy + 20 * u);
                p.lineTo(ox + 9 * u, oy + 20 * u); p.lineTo(ox + 9 * u, oy + 12 * u); p.lineTo(ox + 4 * u, oy + 12 * u); p.close();
                if (shift == 2) { p.moveTo(ox + 9 * u, oy + 23 * u); p.lineTo(ox + 15 * u, oy + 23 * u); }
            } else if ("🌐".equals(id)) {
                c.drawCircle(ox + 12 * u, oy + 12 * u, 9 * u, line);
                p.moveTo(ox + 3 * u, oy + 12 * u); p.lineTo(ox + 21 * u, oy + 12 * u);
                p.addOval(new RectF(ox + 7.5f * u, oy + 3 * u, ox + 16.5f * u, oy + 21 * u), Path.Direction.CW);
            } else {
                p.addRoundRect(new RectF(ox + 3 * u, oy + 4 * u, ox + 21 * u, oy + 15 * u), 2 * u, 2 * u, Path.Direction.CW);
                p.moveTo(ox + 8 * u, oy + 12 * u); p.lineTo(ox + 16 * u, oy + 12 * u);
                p.moveTo(ox + 9 * u, oy + 19 * u); p.lineTo(ox + 12 * u, oy + 21 * u); p.lineTo(ox + 15 * u, oy + 19 * u);
                c.drawCircle(ox + 7 * u, oy + 8 * u, 0.6f * u, line); c.drawCircle(ox + 12 * u, oy + 8 * u, 0.6f * u, line); c.drawCircle(ox + 17 * u, oy + 8 * u, 0.6f * u, line);
            }
            c.drawPath(p, line);
            return true;
        }

        private float X(boolean rtl, float x, float ox, float u) { return ox + (rtl ? 24 - x : x) * u; }

        private Key at(float x, float y) {
            for (List<Key> r : rows) for (Key k : r) if (k.kind != 5 && x >= k.r.left - 4 * s && x <= k.r.right + 4 * s && y >= k.r.top - 4 * s && y <= k.r.bottom + 4 * s) return k;
            return null;
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    down = at(e.getX(), e.getY());
                    if (down != null && "⌫".equals(down.id)) { press("⌫"); h.postDelayed(repeat, 450); }
                    invalidate(); return true;
                case MotionEvent.ACTION_MOVE: {
                    Key k = at(e.getX(), e.getY());
                    if (k != down && (down == null || !"⌫".equals(down.id))) { down = k; invalidate(); }
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    Key k = down; down = null; h.removeCallbacks(repeat);
                    if (k != null && !"⌫".equals(k.id)) press(k.id);
                    invalidate(); return true;
                }
                case MotionEvent.ACTION_CANCEL:
                    down = null; h.removeCallbacks(repeat); invalidate(); return true;
            }
            return super.onTouchEvent(e);
        }
    }
}
