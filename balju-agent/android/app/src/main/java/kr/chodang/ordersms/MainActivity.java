package kr.chodang.ordersms;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.app.PendingIntent;
import android.app.TimePickerDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.ContactsContract;
import android.telephony.SmsManager;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/**
 * 발주에이전트 2.2
 *  - 오늘 발주: 추천 체크 → [발주하기] → 문자 작성 탭으로 넘김
 *  - 문자 작성: 발주처 골라 문자 다듬고 발송 (★발주처 + 오늘 발주면 시트1 기록, 그 외 기타발주내역)
 *  - 발주처: 추가(직접/연락처)·수정·삭제, 시트 '발주처'와 동기화
 *  - 매일 알림: 정한 시각에 한 번 깨어나 추천 개수 알림 (상주 없음)
 */
public class MainActivity extends Activity {
    // ── 색 ──
    static final int[] THEME = {0xFF12805C, 0xFF2F5BEA, 0xFFE8650F};       // 오늘 발주 / 문자 작성 / 발주처
    static final int[] THEME_2 = {0xFF2BB38A, 0xFF6B8CFF, 0xFFFF9B50};     // 그라데이션 끝 색
    static final int[] THEME_SOFT = {0xFFE6F6EF, 0xFFEAF0FF, 0xFFFFF0E5};
    private int PRIMARY = THEME[0], PRIMARY_SOFT = THEME_SOFT[0];
    static final int BG = 0xFFF5F6F8, CARD = Color.WHITE, TEXT = 0xFF0F172A, SUB = 0xFF64748B, MUTED = 0xFF94A3B8,
            LINE = 0xFFE9EDF2, DANGER = 0xFFE11D48, DANGER_SOFT = 0xFFFFE4EA, AMBER = 0xFFB45309, AMBER_SOFT = 0xFFFEF3C7,
            BLUE = 0xFF2563EB, BLUE_SOFT = 0xFFE0EAFF, SLATE_SOFT = 0xFFF1F5F9;

    private static final String ACTION_SENT = "kr.chodang.ordersms.SMS_SENT";
    static final String ACTION_CHANGED = "kr.chodang.ordersms.CHANGED"; // 예약 발송 결과 등
    private static final int REQ_PERM = 1, REQ_CONTACT = 2;

    private SharedPreferences prefs;
    private FrameLayout content;
    private TextView titleView, captionView;
    private LinearLayout bottomArea;
    private final LinearLayout[] navPills = new LinearLayout[3];
    private final ImageView[] navIcons = new ImageView[3];
    private final TextView[] navLabels = new TextView[3];
    private int tab = 0;

    // ── 오늘 발주 상태 ──
    static final class Row {
        String name, line, status, sub, category = "신선";
        int group; // 0 추천, 1 곧 필요, 2 직접 추가
        boolean checked;
        View view;
        ImageView check;
        TextView lineView;
    }
    private JSONObject rec;
    private JSONArray queue = new JSONArray();
    private final List<Row> rows = new ArrayList<>();
    private boolean loading;
    private String loadError;
    private TextView orderButton;

    // ── 문자 작성 상태 ──
    private int selected = 0;
    private String draft;
    private List<Row> orderCtx;          // 오늘 발주에서 넘어온 문자면 not null
    private List<String> orderSkipped;

    // ── 발송 상태 (한 번에 한 건) ──
    private String sendingKey;
    private int partsLeft;
    private boolean partFailed;
    private Runnable onSentOk;

    private EditText pickName, pickPhone;
    private boolean hadSched;

    /** 예약 발송이 끝나거나 실패하면 화면 갱신 */
    private final BroadcastReceiver changedReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (ScheduledSend.get(MainActivity.this) == null) loadToday();
            showTab(tab);
        }
    };

    private final BroadcastReceiver sentReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (sendingKey == null || !sendingKey.equals(i.getStringExtra("key"))) return;
            if (getResultCode() != Activity.RESULT_OK) partFailed = true;
            if (--partsLeft > 0) return;
            sendingKey = null;
            Runnable ok = onSentOk;
            onSentOk = null;
            if (partFailed) toast("문자 발송 실패. 신호를 확인하고 다시 시도해 주세요.");
            else if (ok != null) ok.run();
        }
    };

    // ═════════════════════════ 생명주기 ═════════════════════════

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = Net.prefs(this);
        if (!prefs.contains("suppliers")) {
            JSONArray s = new JSONArray();
            if (!BuildConfig.RECIPIENT.isEmpty()) s.put(supplier("드림푸드", BuildConfig.RECIPIENT));
            prefs.edit().putString("suppliers", s.toString()).apply();
        }
        draft = template(null);

        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(header());
        content = new FrameLayout(this);
        column.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        root.addView(column, new FrameLayout.LayoutParams(-1, -1));

        bottomArea = new LinearLayout(this);
        bottomArea.setOrientation(LinearLayout.VERTICAL);
        // 하단 버튼·탭바 뒤로 목록 글자가 비치지 않게: 위쪽은 투명 → 아래로 배경색
        bottomArea.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0x00F5F6F8, BG, BG, BG, BG, BG, BG}));
        bottomArea.setPadding(0, dp(22), 0, 0);   // 흐려지는 구간은 버튼 위쪽에만
        root.addView(bottomArea, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        setContentView(root);

        IntentFilter f = new IntentFilter(ACTION_SENT);
        IntentFilter f2 = new IntentFilter(ACTION_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(sentReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            registerReceiver(changedReceiver, f2, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(sentReceiver, f);
            registerReceiver(changedReceiver, f2);
        }
        hadSched = ScheduledSend.get(this) != null;

        List<String> need = new ArrayList<>();
        for (String p : Sms.PERMS) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), REQ_PERM);

        DailyAlarm.schedule(this);
        syncSuppliers();
        loadToday();
        showTab(0);
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (i.getBooleanExtra("refresh", false)) { loadToday(); showTab(0); }
    }

    @Override protected void onResume() {
        super.onResume();
        boolean has = ScheduledSend.get(this) != null;
        if ((hadSched && !has) || (rec != null && !rec.optString("date").equals(todayIso()))) loadToday();
        hadSched = has;
        if (titleView != null) showTab(tab);
    }

    @Override protected void onDestroy() { unregisterReceiver(sentReceiver); unregisterReceiver(changedReceiver); super.onDestroy(); }

    /** 뒤로가기: 다른 탭이면 '오늘 발주' 탭으로 (작성 중인 문자는 유지), 오늘 발주 탭이면 앱을 뒤로 보냄 */
    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() {
        if (tab != 0) { showTab(0); return; }
        moveTaskToBack(true);   // 앱을 닫지 않고 뒤로 보내 체크·작성 상태 유지
    }

    // ═════════════════════════ 골격: 헤더 / 하단 내비 ═════════════════════════

    private View header() {
        LinearLayout h = row();
        h.setPadding(dp(22), dp(18), dp(16), dp(8));
        LinearLayout t = new LinearLayout(this);
        t.setOrientation(LinearLayout.VERTICAL);
        captionView = text("", 13, SUB, true);
        titleView = text("", 28, TEXT, true);
        titleView.setLetterSpacing(-0.02f);
        t.addView(captionView);
        t.addView(titleView);
        h.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        ImageView bell = iconButton(R.drawable.ic_bell, TEXT, CARD);
        bell.setOnClickListener(v -> showSettings());
        h.addView(bell, new LinearLayout.LayoutParams(dp(44), dp(44)));
        return h;
    }

    private View bottomNav() {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(round(CARD, 26, LINE));
        bar.setElevation(dp(10));
        bar.setPadding(dp(6), dp(6), dp(6), dp(6));
        int[] icons = {R.drawable.ic_cart, R.drawable.ic_edit, R.drawable.ic_people};
        String[] names = {"오늘 발주", "문자 작성", "발주처"};
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            if (i > 0) {
                View sep = new View(this);
                sep.setBackgroundColor(LINE);
                LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(dp(1), dp(28));
                bar.addView(sep, sl);
            }
            LinearLayout pill = new LinearLayout(this);
            pill.setOrientation(LinearLayout.VERTICAL);
            pill.setGravity(Gravity.CENTER);
            pill.setPadding(0, dp(7), 0, dp(7));
            ImageView ic = new ImageView(this);
            ic.setImageResource(icons[i]);
            pill.addView(ic, new LinearLayout.LayoutParams(dp(22), dp(22)));
            TextView lb = text(names[i], 12, SUB, true);
            lb.setPadding(0, dp(3), 0, 0);
            lb.setGravity(Gravity.CENTER);
            pill.addView(lb, new LinearLayout.LayoutParams(-1, -2));
            pill.setOnClickListener(v -> showTab(idx));
            navPills[i] = pill;
            navIcons[i] = ic;
            navLabels[i] = lb;
            LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(0, -2, 1);
            pl.leftMargin = dp(4);
            pl.rightMargin = dp(4);
            bar.addView(pill, pl);
        }
        return bar;
    }

    private ScrollView pageScroll;

    /** 같은 탭을 다시 그릴 때는 스크롤 위치 유지 (칩·품목 추가 후 맨 위로 튀지 않게) */
    private void showTab(int i) {
        final int keepY = (i == tab && pageScroll != null) ? pageScroll.getScrollY() : 0;
        tab = i;
        PRIMARY = THEME[i];
        PRIMARY_SOFT = THEME_SOFT[i];
        String[] titles = {"오늘 발주", "문자 작성", "발주처"};
        titleView.setText(titles[i]);
        captionView.setText(i == 0 ? todayLabel() : (BuildConfig.STORE_NAME.isEmpty() ? "발주에이전트" : BuildConfig.STORE_NAME));
        captionView.setTextColor(PRIMARY);

        content.removeAllViews();
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(16), dp(8), dp(16), dp(i == 0 ? 190 : 110));
        sv.addView(page);
        content.addView(sv);
        pageScroll = sv;
        if (keepY > 0) sv.post(() -> sv.scrollTo(0, keepY));

        bottomArea.removeAllViews();
        orderButton = null;
        if (i == 0) buildToday(page);
        else if (i == 1) buildCompose(page);
        else buildSuppliers(page);

        LinearLayout.LayoutParams nl = new LinearLayout.LayoutParams(-1, -2);
        nl.setMargins(dp(14), dp(6), dp(14), dp(14));
        View nav = bottomNav();
        bottomArea.addView(nav, nl);
        for (int k = 0; k < 3; k++) {
            boolean on = k == i;
            navPills[k].setBackground(new RippleDrawable(ColorStateList.valueOf(0x14000000),
                    on ? round(THEME_SOFT[k], 20, 0) : new ColorDrawable(Color.TRANSPARENT), round(Color.BLACK, 20, 0)));
            navIcons[k].setImageTintList(ColorStateList.valueOf(on ? THEME[k] : MUTED));
            navLabels[k].setTextColor(on ? THEME[k] : MUTED);
        }
    }

    // ═════════════════════════ 탭 1: 오늘 발주 ═════════════════════════

    // ── 자동완성용 품목 목록 (시트1 이력에서 만듦) ──
    static final class Cat { String line, cho, last; int count; long day = -1; }
    private final List<Cat> catalog = new ArrayList<>();
    private String catalogDate;
    private static final char[] CHO = {'ㄱ','ㄲ','ㄴ','ㄷ','ㄸ','ㄹ','ㅁ','ㅂ','ㅃ','ㅅ','ㅆ','ㅇ','ㅈ','ㅉ','ㅊ','ㅋ','ㅌ','ㅍ','ㅎ'};

    private static String choseong(String s) {
        StringBuilder b = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (c >= 0xAC00 && c <= 0xD7A3) b.append(CHO[(c - 0xAC00) / 588]);
            else if (!Character.isWhitespace(c)) b.append(c);
        }
        return b.toString();
    }

    private static List<String> splitItems(String text) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        StringBuilder cur = new StringBuilder();
        for (char ch : text.toCharArray()) {
            if (ch == '(') depth++;
            if (ch == ')') depth = Math.max(0, depth - 1);
            if (ch == ',' && depth == 0) { if (cur.toString().trim().length() > 0) out.add(cur.toString().trim()); cur.setLength(0); continue; }
            cur.append(ch);
        }
        if (cur.toString().trim().length() > 0) out.add(cur.toString().trim());
        return out;
    }

    /** 시트1 이력 → 과거 발주 문구 목록 (하루 한 번) */
    private void loadCatalog() {
        if (todayIso().equals(catalogDate) && !catalog.isEmpty()) return;
        Net.call(this, "history", null, null, r -> {
            JSONArray v = r.optJSONArray("values");
            if (v == null) return;
            java.util.Map<String, Cat> m = new java.util.HashMap<>();
            java.util.regex.Pattern dp = java.util.regex.Pattern.compile("(\\d{4})\\D+(\\d{1,2})\\D+(\\d{1,2})");
            for (int i = 1; i < v.length(); i++) {
                JSONArray row = v.optJSONArray(i);
                if (row == null || row.length() < 2) continue;
                java.util.regex.Matcher mt = dp.matcher(row.optString(0));
                if (!mt.find()) continue;
                int mo = Integer.parseInt(mt.group(2)), da = Integer.parseInt(mt.group(3));
                long day;
                try { day = java.time.LocalDate.of(Integer.parseInt(mt.group(1)), mo, da).toEpochDay(); } catch (Exception ex) { continue; }
                for (String raw : splitItems(row.optString(1))) {
                    String line = raw.replaceAll("\\((조건부|대체[^)]*|없으면[^)]*)\\)", "").replaceAll("\\s{2,}", " ").trim();
                    if (line.length() < 2) continue;
                    String key = line.replaceAll("\\s", "");
                    Cat c = m.get(key);
                    if (c == null) { c = new Cat(); c.cho = choseong(line); m.put(key, c); }
                    c.count++;
                    if (day >= c.day) { c.day = day; c.line = line; c.last = mo + "/" + da; }
                }
            }
            catalog.clear();
            catalog.addAll(m.values());
            catalog.sort((a, b) -> Long.compare(b.day, a.day));
            catalogDate = todayIso();
        }, e -> { });
    }

    /** 입력어로 후보 찾기: 글자 포함 또는 초성(ㅂㅈㄹ) 포함, 앞부분 일치 우선 → 최근 순 */
    private List<Cat> suggest(String q, int max) {
        List<Cat> head = new ArrayList<>(), rest = new ArrayList<>();
        String nq = q.replaceAll("\\s", "");
        boolean jamo = nq.matches("[ㄱ-ㅎ]+");
        for (Cat c : catalog) {
            String target = jamo ? c.cho : c.line.replaceAll("\\s", "");
            int at = target.indexOf(nq);
            if (at == 0) head.add(c); else if (at > 0) rest.add(c);
        }
        head.addAll(rest);
        return head.size() > max ? head.subList(0, max) : head;
    }

    /** 입력 전 기본 후보: 최근 3일 안에 안 시킨 것 중, 최근 1년 동안 자주 시킨 순 (오늘 발주 목록에 이미 있는 품목은 뺌) */
    private List<Cat> frequentNotRecent(int max) {
        long today = java.time.LocalDate.now().toEpochDay();
        List<Cat> out = new ArrayList<>();
        for (Cat c : catalog) {
            if (today - c.day < 3 || today - c.day > 365) continue;
            boolean inRows = false;
            for (Row r : rows) if (c.line.contains(r.name) || r.line.equals(c.line)) inRows = true;
            if (!inRows) out.add(c);
        }
        out.sort((a, b) -> Integer.compare(b.count, a.count));
        return out.size() > max ? out.subList(0, max) : out;
    }

    private String categoryFor(String line) {
        for (Row r : rows) if (line.contains(r.name)) return r.category;
        return guessCategory(line);
    }

    /** [+ 품목 직접 추가]: 입력하면 과거 발주 문구가 후보로 뜨고, 누르면 자동완성 */
    private void addItemSheet() {
        loadCatalog();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        EditText et = field("품목 이름 (예: 바지락 또는 ㅂㅈㄹ)", InputType.TYPE_CLASS_TEXT);
        box.addView(et);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, dp(6), 0, 0);
        box.addView(list);
        TextView hint = text("", 13, MUTED, false);
        hint.setPadding(dp(4), dp(8), dp(4), 0);
        box.addView(hint);

        Runnable render = () -> {
            list.removeAllViews();
            String q = et.getText().toString().trim();
            if (catalog.isEmpty()) { hint.setText(q.isEmpty() ? "발주 이력을 불러오는 중이에요…" : ""); return; }
            List<Cat> found = q.isEmpty() ? frequentNotRecent(5) : suggest(q, 6);
            boolean exact = false;
            for (Cat c : found) if (c.line.equals(q)) exact = true;
            if (q.isEmpty()) hint.setText("자주 시키는데 최근 며칠 안 시킨 품목이에요. 눌러서 고르거나 이름을 입력하세요.");
            else if (found.isEmpty()) hint.setText("✨ 처음 시키는 품목이에요. 그대로 [추가]하면 새 품목으로 기록돼요.");
            else hint.setText(exact ? "수량이 다르면 고친 뒤 [추가]를 누르세요." : "");
            for (Cat c : found) {
                if (c.line.equals(q)) continue;
                LinearLayout rw = new LinearLayout(this);
                rw.setOrientation(LinearLayout.VERTICAL);
                rw.setPadding(dp(14), dp(10), dp(14), dp(10));
                rw.setBackground(ripple(BG, 12, 0));
                rw.addView(text(c.line, 15, TEXT, true));
                TextView sub = text("최근 " + c.last + " · " + c.count + "회 발주", 12, MUTED, false);
                sub.setPadding(0, dp(2), 0, 0);
                rw.addView(sub);
                rw.setOnClickListener(x -> { et.setText(c.line); et.setSelection(c.line.length()); });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                lp.topMargin = dp(6);
                list.addView(rw, lp);
            }
        };
        et.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence a, int b, int c, int d) { }
            public void onTextChanged(CharSequence a, int b, int c, int d) { }
            public void afterTextChanged(Editable e) { render.run(); }
        });
        render.run();
        if (catalog.isEmpty()) content.postDelayed(render, 2500);   // 목록을 막 받는 중이면 잠시 뒤 다시 그림

        Dialog d = sheet("품목 추가", box, "추가", PRIMARY, () -> {
            String s = et.getText().toString().trim();
            if (s.isEmpty()) { toast("품목을 입력해 주세요."); return false; }
            addCustom(s, s, categoryFor(s));
            return true;
        }, null, null);
        et.requestFocus();
        if (d.getWindow() != null) d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }

    private void loadToday() {
        loading = true;
        loadError = null;
        final boolean[] done = {false, false};   // 추천, 대기열을 동시에 받고 둘 다 오면 그림
        Runnable finish = () -> { if (done[0] && done[1]) { loading = false; if (tab == 0) showTab(0); loadCatalog(); } };
        Net.call(this, "recommend", null, null, r -> {
            rec = r;
            rows.clear();
            addRows(r.optJSONArray("list"), 0);
            addRows(r.optJSONArray("upcoming"), 1);
            done[0] = true;
            finish.run();
        }, e -> { loadError = e; done[0] = true; finish.run(); });
        Net.call(this, "pending", null, null, q -> {
            queue = q.optJSONArray("queue") == null ? new JSONArray() : q.optJSONArray("queue");
            done[1] = true;
            finish.run();
        }, e -> { done[1] = true; finish.run(); });
    }

    private void addRows(JSONArray a, int group) {
        if (a == null) return;
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            Row r = new Row();
            r.name = o.optString("name");
            r.line = o.optString("line");
            r.status = o.optString("status");
            r.category = o.optString("category", "신선");
            r.sub = o.optInt("daysSince") + "일 전 · 평균 " + num(o.optDouble("cycle")) + "일 주기" + ("low".equals(o.optString("confidence")) ? " · 이력 적음" : "");
            r.group = group;
            rows.add(r);
        }
    }

    private void buildToday(LinearLayout page) {
        page.addView(heroCard());
        View sc = schedCard();
        if (sc != null) page.addView(sc);
        if (loading || loadError != null || rec == null) return;

        for (int i = 0; i < queue.length(); i++) page.addView(queueCard(queue.optJSONObject(i)));

        boolean any = false;
        String[] titles = {"추천", "곧 필요", "직접 추가"};
        for (int g = 0; g < 3; g++) {
            List<Row> grp = new ArrayList<>();
            for (Row r : rows) if (r.group == g) grp.add(r);
            if (grp.isEmpty()) continue;
            any = true;
            page.addView(sectionHeader(titles[g], String.valueOf(grp.size())));
            LinearLayout c = card();
            c.setPadding(dp(6), dp(6), dp(6), dp(6));
            for (Row r : grp) c.addView(rowView(r));
            page.addView(c);
        }
        if (!any) page.addView(empty("오늘은 추천할 품목이 없어요", "필요한 품목은 아래 [+ 품목 직접 추가]로 넣으세요."));

        TextView addBtn = tonal("＋ 품목 직접 추가");
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(-1, -2);
        alp.topMargin = dp(12);
        addBtn.setOnClickListener(v -> addItemSheet());
        page.addView(addBtn, alp);

        chipSection(page, "작년 이맘때 주문한 품목", "눌러서 추가", rec.optJSONArray("seasonal"), "lastYear", "");
        chipSection(page, "한동안 안 시킨 품목", "지난 일수 · 추천 제외 이유", rec.optJSONArray("stale"), "daysSince", "일");

        JSONArray sn = rec.optJSONArray("snoozed");
        if (sn != null && sn.length() > 0) {
            StringBuilder sb = new StringBuilder("재고 있음 · 보류 중  ");
            for (int i = 0; i < sn.length(); i++) sb.append(i == 0 ? "" : ", ").append(sn.optJSONObject(i).optString("name")).append("(~").append(sn.optJSONObject(i).optString("until")).append(")");
            TextView it = text(sb.toString(), 12, MUTED, false);
            it.setPadding(dp(4), dp(18), dp(4), 0);
            page.addView(it);
        }

        // 하단 고정 버튼
        LinearLayout cta = row();
        cta.setPadding(dp(14), dp(10), dp(14), 0);
        TextView pass = text("패스", 15, SUB, true);
        pass.setGravity(Gravity.CENTER);
        pass.setBackground(ripple(CARD, 18, LINE));
        pass.setElevation(dp(4));
        pass.setOnClickListener(v -> passToday());
        cta.addView(pass, new LinearLayout.LayoutParams(0, dp(54), 1));
        cta.addView(space(10));
        orderButton = text("", 16, Color.WHITE, true);
        orderButton.setGravity(Gravity.CENTER);
        orderButton.setElevation(dp(6));
        orderButton.setOnClickListener(v -> placeOrder());
        cta.addView(orderButton, new LinearLayout.LayoutParams(0, dp(54), 2.6f));
        bottomArea.addView(cta);
        updateOrderButton();
    }

    private View heroCard() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{THEME[0], THEME_2[0]});
        g.setCornerRadius(dp(24));
        c.setBackground(g);
        c.setElevation(dp(4));
        c.setPadding(dp(20), dp(18), dp(14), dp(18));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        c.setLayoutParams(lp);

        LinearLayout top = row();
        String last = rec == null ? "" : "마지막 발주 " + rec.optString("lastOrder");
        if (rec != null && rec.optInt("lookahead") > 0) last += " · 내일 쉬는 날이라 하루 앞당김";
        top.addView(text(last, 13, 0xE6FFFFFF, false), new LinearLayout.LayoutParams(0, -2, 1));
        ImageView refresh = iconButton(R.drawable.ic_refresh, Color.WHITE, 0x33FFFFFF);
        refresh.setOnClickListener(v -> { loadToday(); showTab(0); });
        top.addView(refresh, new LinearLayout.LayoutParams(dp(38), dp(38)));
        c.addView(top);

        if (loading) {
            c.addView(text("분석 중…", 30, Color.WHITE, true));
            c.addView(text("구글시트 발주 이력을 계산하고 있어요", 13, 0xCCFFFFFF, false));
            return c;
        }
        if (loadError != null) {
            c.addView(text("불러오지 못했어요", 26, Color.WHITE, true));
            TextView e = text(loadError, 13, 0xCCFFFFFF, false);
            e.setPadding(0, dp(4), dp(8), 0);
            c.addView(e);
            return c;
        }
        if (ScheduledSend.get(this) != null) {
            JSONObject j = ScheduledSend.get(this);
            c.addView(text("예약 완료", 32, Color.WHITE, true));
            c.addView(text(ScheduledSend.timeLabel(j.optLong("at")) + "에 " + j.optString("name") + "로 보내요", 13, 0xE6FFFFFF, false));
            return c;
        }
        int due = 0, today = 0, soon = 0;
        for (Row r : rows) {
            if (r.group != 0) continue;
            if ("주기 지남".equals(r.status)) due++; else if ("오늘쯤".equals(r.status)) today++; else soon++;
        }
        int n = 0;
        for (Row r : rows) if (r.group == 0) n++;
        TextView big = text(n == 0 ? "추천 없음" : "추천 " + n + "개", 32, Color.WHITE, true);
        big.setLetterSpacing(-0.02f);
        c.addView(big);
        LinearLayout stats = row();
        stats.setPadding(0, dp(10), 0, 0);
        if (due > 0) stats.addView(glassChip("주기 지남 " + due));
        if (today > 0) stats.addView(glassChip("오늘쯤 " + today));
        if (soon > 0) stats.addView(glassChip("곧 필요 " + soon));
        if (queue.length() > 0) stats.addView(glassChip("Claude 대기 " + queue.length()));
        c.addView(stats);
        return c;
    }

    private TextView glassChip(String s) {
        TextView t = text(s, 12, Color.WHITE, true);
        t.setBackground(round(0x2EFFFFFF, 12, 0));
        t.setPadding(dp(10), dp(5), dp(10), dp(5));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.rightMargin = dp(6);
        t.setLayoutParams(lp);
        return t;
    }

    private void chipSection(LinearLayout page, String title, String hint, JSONArray a, String key, String suffix) {
        if (a == null || a.length() == 0) return;
        page.addView(sectionHeader(title, hint));
        FlowLayout fl = new FlowLayout(this, dp(8), dp(8));
        fl.setPadding(0, dp(2), 0, 0);
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            String reason = o.optString("reason", "");
            TextView ch = chip(o.optString("name") + "  " + (reason.isEmpty() ? o.optString(key) + suffix : reason), false);
            if (!reason.isEmpty()) ch.setTextColor(SUB);
            ch.setOnClickListener(v -> addCustom(o.optString("name"), o.optString("line", o.optString("name")), o.optString("category", "신선")));
            fl.addView(ch);
        }
        page.addView(fl, new LinearLayout.LayoutParams(-1, -2));
    }

    private View rowView(Row r) {
        LinearLayout v = row();
        v.setPadding(dp(12), dp(12), dp(10), dp(12));
        r.view = v;

        r.check = new ImageView(this);
        r.check.setImageResource(R.drawable.ic_check);
        r.check.setPadding(dp(4), dp(4), dp(4), dp(4));
        v.addView(r.check, new LinearLayout.LayoutParams(dp(26), dp(26)));
        v.addView(space(14));

        LinearLayout t = new LinearLayout(this);
        t.setOrientation(LinearLayout.VERTICAL);
        r.lineView = text(r.line, 16, TEXT, true);
        t.addView(r.lineView);
        LinearLayout meta = row();
        meta.setPadding(0, dp(5), 0, 0);
        if (r.status != null) {
            meta.addView(tag(r.status, statusColor(r.status), statusSoft(r.status)));
            meta.addView(space(6));
        }
        if ("공산품".equals(r.category)) { meta.addView(tag("공산품", SUB, SLATE_SOFT)); meta.addView(space(6)); }
        if (r.sub != null) meta.addView(text(r.sub, 12, MUTED, false));
        if (meta.getChildCount() > 0) t.addView(meta);
        v.addView(t, new LinearLayout.LayoutParams(0, -2, 1));

        TextView edit = text("수량", 13, PRIMARY, true);
        edit.setPadding(dp(12), dp(7), dp(12), dp(7));
        edit.setBackground(ripple(PRIMARY_SOFT, 14, 0));
        edit.setOnClickListener(x -> editLine("수량/문구 수정", r.line, line -> { r.line = line; r.lineView.setText(line); r.checked = true; paintRow(r); updateOrderButton(); }));
        v.addView(edit);

        v.setOnClickListener(x -> { r.checked = !r.checked; paintRow(r); updateOrderButton(); });
        paintRow(r);
        return v;
    }

    private void paintRow(Row r) {
        r.check.setBackground(r.checked ? round(PRIMARY, 13, 0) : round(CARD, 13, 0xFFCBD5E1));
        r.check.setImageTintList(ColorStateList.valueOf(r.checked ? Color.WHITE : Color.TRANSPARENT));
        r.view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x14000000),
                r.checked ? round(PRIMARY_SOFT, 16, 0) : new ColorDrawable(Color.TRANSPARENT), round(Color.BLACK, 16, 0)));
    }

    private void updateOrderButton() {
        if (orderButton == null) return;
        int n = 0;
        for (Row r : rows) if (r.checked) n++;
        orderButton.setText(n == 0 ? "품목을 골라 주세요" : "선택한 " + n + "개 발주하기");
        orderButton.setBackground(ripple(n == 0 ? 0xFFB8C2CF : PRIMARY, 18, 0));
    }

    /** 직접 추가 (이미 목록에 있으면 체크만) */
    private void addCustom(String name, String line, String category) {
        for (Row r : rows) if (r.name.equals(name)) { r.checked = true; toast(name + " 체크"); showTab(0); return; }
        Row r = new Row();
        r.name = name;
        r.line = line;
        r.group = 2;
        r.checked = true;
        r.category = category == null || category.isEmpty() ? "신선" : category;
        rows.add(r);
        toast(name + " 추가");
        showTab(0);
    }

    private String guessCategory(String line) {
        String[] goods = {"종이컵", "참기름", "들기름", "간장", "식초", "핸드타올", "점보롤", "식용유", "다시다", "설탕", "중화면", "궁채", "물티슈", "비닐", "랩", "호일", "세제", "소금", "고춧가루", "참깨"};
        for (String g : goods) if (line.contains(g)) return "공산품";
        return "신선";
    }

    /** 체크한 품목 → 문자 작성 탭 (신선식품, 한 줄 띄고, 공산품) */
    private void placeOrder() {
        List<Row> chosen = new ArrayList<>();
        for (Row r : rows) if (r.checked) chosen.add(r);
        if (chosen.isEmpty()) { toast("발주할 품목을 눌러서 골라 주세요."); return; }
        if (mainIndex() < 0) { toast("발주처 탭에서 드림푸드를 먼저 등록해 주세요."); return; }
        StringBuilder fresh = new StringBuilder(), goods = new StringBuilder();
        for (Row r : chosen) ("공산품".equals(r.category) ? goods : fresh).append("*").append(r.line).append("\n");
        String lines = fresh.toString().trim();
        if (goods.length() > 0) lines = lines.isEmpty() ? goods.toString().trim() : lines + "\n\n" + goods.toString().trim();
        draft = template(lines);
        selected = mainIndex();
        orderCtx = chosen;
        orderSkipped = new ArrayList<>();
        for (Row r : rows) if (!r.checked && r.group == 0) orderSkipped.add(r.name);
        showTab(1);
    }

    private void passToday() {
        List<String> names = new ArrayList<>();
        for (Row r : rows) if (r.group == 0) names.add(r.name);
        if (names.isEmpty()) { toast("보류할 추천 품목이 없습니다."); return; }
        confirm("오늘은 패스", "오늘은 발주하지 않을게요.\n추천 " + names.size() + "개는 내일 다시 보여드릴게요.", "패스", () -> {
            JSONArray a = new JSONArray();
            for (String n : names) a.put(n);
            try {
                Net.call(this, "skip", null, new JSONObject().put("names", a), r -> { toast("오늘은 패스 · 내일 다시 알려드릴게요"); loadToday(); showTab(0); }, this::toast);
            } catch (Exception e) { toast(e.toString()); }
        });
    }

    /** 오늘 발주 문자를 ★발주처로 보낸 뒤: '*' 줄을 품목으로 시트 기록 + 고르지 않은 추천 보류 */
    /** 문자 속 '*' 줄 → 웹앱 'ordered' 본문 (품목이 없으면 null) */
    private JSONObject orderPayload(String msg) {
        try {
            JSONArray items = new JSONArray(), skipped = new JSONArray();
            for (String ln : msg.split("\n")) {
                String t = ln.trim();
                if (!t.startsWith("*")) continue;
                String line = t.substring(1).trim();
                if (!line.isEmpty()) items.put(new JSONObject().put("name", nameForLine(line)).put("line", line));
            }
            if (orderSkipped != null) for (String n : orderSkipped) skipped.put(n);
            return items.length() == 0 ? null : new JSONObject().put("items", items).put("skipped", skipped);
        } catch (Exception e) { return null; }
    }

    private void recordOrderFromMessage(String msg) {
        try {
            JSONObject payload = orderPayload(msg);
            orderCtx = null;
            orderSkipped = null;
            if (payload == null) { toast("문자는 보냈지만 '*' 품목 줄이 없어 시트에 기록하지 않았습니다."); return; }
            Net.call(this, "ordered", null, payload, res -> {
                JSONArray s = res.optJSONArray("snoozed");
                toast("발주 완료 · 시트에 기록했어요");
                loadToday();
                if (tab == 0) showTab(0);
            }, e -> toast("문자는 보냈지만 시트 기록 실패: " + e));
        } catch (Exception e) { toast(e.toString()); }
    }

    private String nameForLine(String line) {
        for (Row r : rows) if (r.line.equals(line)) return r.name;
        Row best = null;
        for (Row r : rows) if (line.contains(r.name) && (best == null || r.name.length() > best.name.length())) best = r;
        return best != null ? best.name : line;
    }

    interface LineOk { void on(String line); }

    private void editLine(String title, String init, LineOk ok) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        EditText et = field("예: 표고 2kg", InputType.TYPE_CLASS_TEXT);
        et.setText(init);
        et.setSelection(init.length());
        box.addView(et);
        box.setPadding(0, 0, 0, 0);
        Dialog d = sheet(title, box, "확인", PRIMARY, () -> {
            String s = et.getText().toString().trim();
            if (s.isEmpty()) { toast("내용을 입력해 주세요."); return false; }
            ok.on(s);
            return true;
        }, null, null);
        et.requestFocus();
        if (d.getWindow() != null) d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }

    private View queueCard(JSONObject o) {
        String id = o.optString("id"), to = o.optString("recipient"), msg = o.optString("message");
        LinearLayout c = card();
        LinearLayout top = row();
        top.addView(tag("Claude 발주 대기", AMBER, AMBER_SOFT));
        top.addView(text("  " + o.optString("createdAt"), 12, MUTED, false));
        c.addView(top);
        TextView who = text(nameOf(to) + " · " + to, 15, TEXT, true);
        who.setPadding(0, dp(10), 0, dp(8));
        c.addView(who);
        TextView body = text(msg, 15, TEXT, false);
        body.setLineSpacing(dp(3), 1f);
        body.setBackground(round(BG, 14, 0));
        body.setPadding(dp(14), dp(12), dp(14), dp(12));
        c.addView(body, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout btns = row();
        btns.setPadding(0, dp(12), 0, 0);
        btns.setGravity(Gravity.END);
        TextView cancel = text("대기 취소", 14, SUB, true);
        cancel.setPadding(dp(14), dp(9), dp(14), dp(9));
        cancel.setOnClickListener(v -> confirm("대기 취소", "이 발주를 대기열에서 뺄까요?\n(문자는 보내지 않습니다)", "빼기",
                () -> Net.call(this, "cancel", id, null, r -> loadToday(), this::toast)));
        TextView send = pill("발송", true);
        send.setOnClickListener(v -> sheet("발주 문자 보내기", sendBody(nameOf(to), to, msg, "보내면 시트1에 오늘 발주로 기록돼요", null), "보내기", PRIMARY, () -> {
            sendSms(to, msg, () -> Net.call(this, "sent", id, null, r -> { toast("발송 완료 · 시트에 기록했어요"); loadToday(); showTab(0); }, this::toast));
            return true;
        }, null, null));
        btns.addView(cancel);
        btns.addView(space(6));
        btns.addView(send);
        c.addView(btns);
        return c;
    }

    // ═════════════════════════ 탭 2: 문자 작성 ═════════════════════════

    private void buildCompose(LinearLayout page) {
        JSONArray s = suppliers();
        View sc = schedCard();
        if (sc != null) page.addView(sc);
        if (orderCtx != null) {
            LinearLayout banner = row();
            banner.setBackground(round(THEME_SOFT[0], 16, 0));
            banner.setPadding(dp(14), dp(12), dp(8), dp(12));
            ImageView ic = new ImageView(this);
            ic.setImageResource(R.drawable.ic_cart);
            ic.setImageTintList(ColorStateList.valueOf(THEME[0]));
            banner.addView(ic, new LinearLayout.LayoutParams(dp(20), dp(20)));
            banner.addView(space(10));
            TextView bt = text("오늘 발주에서 넘어온 문자예요.\n★ 발주처로 보내면 시트에 발주로 기록돼요.", 13, THEME[0], false);
            bt.setLineSpacing(dp(2), 1f);
            banner.addView(bt, new LinearLayout.LayoutParams(0, -2, 1));
            TextView back = text("돌아가기", 13, THEME[0], true);
            back.setPadding(dp(10), dp(6), dp(6), dp(6));
            back.setOnClickListener(v -> { orderCtx = null; orderSkipped = null; draft = template(null); showTab(0); });
            banner.addView(back);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, -2);
            blp.topMargin = dp(8);
            page.addView(banner, blp);
        }

        // 받는 곳
        LinearLayout toCard = card();
        toCard.addView(label("받는 곳"));
        FlowLayout chips = new FlowLayout(this, dp(8), dp(8));
        chips.setPadding(0, dp(10), 0, 0);
        if (selected >= s.length()) selected = 0;
        for (int i = 0; i < s.length(); i++) {
            final int idx = i;
            TextView chip = chip((i == mainIndex() ? "★ " : "") + s.optJSONObject(i).optString("name"), i == selected);
            chip.setOnClickListener(v -> { selected = idx; showTab(1); });
            chips.addView(chip);
        }
        TextView add = chip("＋ 추가", false);
        add.setOnClickListener(v -> editSupplier(-1, () -> { selected = suppliers().length() - 1; showTab(1); }));
        chips.addView(add);
        toCard.addView(chips, new LinearLayout.LayoutParams(-1, -2));
        JSONObject sup = s.length() > 0 ? s.optJSONObject(selected) : null;
        TextView to = text(sup == null ? "발주처를 먼저 추가해 주세요." : sup.optString("phone"), 13, MUTED, false);
        to.setPadding(dp(2), dp(10), 0, 0);
        toCard.addView(to);
        page.addView(toCard);

        // 문자 내용
        LinearLayout msgCard = card();
        LinearLayout titleRow = row();
        titleRow.addView(label("문자 내용"), new LinearLayout.LayoutParams(0, -2, 1));
        TextView counter = text("", 12, MUTED, false);
        titleRow.addView(counter);
        msgCard.addView(titleRow);

        EditText et = new EditText(this);
        et.setText(draft);
        et.setTextSize(16);
        et.setTextColor(TEXT);
        et.setGravity(Gravity.TOP);
        et.setMinLines(10);
        et.setLineSpacing(dp(4), 1f);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        et.setBackground(round(BG, 14, 0));
        et.setPadding(dp(16), dp(14), dp(16), dp(14));
        counter.setText(draft.length() + "자");
        et.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence a, int b, int c, int d) { }
            public void onTextChanged(CharSequence a, int b, int c, int d) { }
            public void afterTextChanged(Editable e) { draft = e.toString(); counter.setText(draft.length() + "자"); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(10);
        msgCard.addView(et, lp);
        int star = draft.indexOf("*\n");
        if (star >= 0) et.setSelection(star + 1);

        LinearLayout tools = row();
        tools.setPadding(0, dp(10), 0, 0);
        TextView addLine = pill("＋ 품목 줄", false);
        addLine.setOnClickListener(v -> insertItemLine(et));
        TextView reset = pill("양식 다시 넣기", false);
        reset.setOnClickListener(v -> { orderCtx = null; orderSkipped = null; draft = template(null); showTab(1); });
        tools.addView(addLine);
        tools.addView(space(8));
        tools.addView(reset);
        msgCard.addView(tools);
        page.addView(msgCard);

        // [⏰ 예약]  [➤ 지금 보내기]
        LinearLayout actions = row();
        LinearLayout sched = row();
        sched.setGravity(Gravity.CENTER);
        sched.setBackground(ripple(CARD, 18, 0xFFD5DCE5));
        ImageView ci = new ImageView(this);
        ci.setImageResource(R.drawable.ic_schedule);
        ci.setImageTintList(ColorStateList.valueOf(PRIMARY));
        sched.addView(ci, new LinearLayout.LayoutParams(dp(18), dp(18)));
        sched.addView(space(6));
        sched.addView(text("예약", 16, PRIMARY, true));
        actions.addView(sched, new LinearLayout.LayoutParams(0, dp(56), 1));
        actions.addView(space(10));
        LinearLayout send = row();
        send.setGravity(Gravity.CENTER);
        send.setBackground(ripple(PRIMARY, 18, 0));
        send.setElevation(dp(6));
        ImageView si = new ImageView(this);
        si.setImageResource(R.drawable.ic_send);
        si.setImageTintList(ColorStateList.valueOf(Color.WHITE));
        send.addView(si, new LinearLayout.LayoutParams(dp(18), dp(18)));
        send.addView(space(8));
        send.addView(text("지금 보내기", 16, Color.WHITE, true));
        actions.addView(send, new LinearLayout.LayoutParams(0, dp(56), 2));
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(-1, -2);
        al.topMargin = dp(16);
        page.addView(actions, al);

        sched.setOnClickListener(v -> {
            JSONObject sp = suppliers().optJSONObject(selected);
            String msg = et.getText().toString().trim();
            if (sp == null) { toast("발주처를 먼저 추가해 주세요."); return; }
            if (msg.isEmpty()) { toast("문자 내용을 입력해 주세요."); return; }
            if (emptyItems(msg)) { toast("품목 줄(*)이 비어 있어요. 품목을 적어 주세요."); return; }
            scheduleSheet(sp, msg, orderCtx != null && selected == mainIndex());
        });
        send.setOnClickListener(v -> {
            JSONObject sp = suppliers().optJSONObject(selected);
            if (sp == null) { toast("발주처를 먼저 추가해 주세요."); return; }
            String msg = et.getText().toString().trim();
            if (msg.isEmpty()) { toast("문자 내용을 입력해 주세요."); return; }
            if (emptyItems(msg)) { toast("품목 줄(*)이 비어 있어요. 품목을 적어 주세요."); return; }
            boolean asOrder = orderCtx != null && selected == mainIndex();
            sheet(asOrder ? "발주 문자 보내기" : "문자 보내기",
                    sendBody(sp.optString("name"), sp.optString("phone"), msg, asOrder ? "보내면 시트1에 오늘 발주로 기록돼요" : "'기타발주내역'에 기록돼요", null),
                    "보내기", PRIMARY, () -> {
                        sendSms(sp.optString("phone"), msg, () -> {
                            if (asOrder) recordOrderFromMessage(msg);
                            else {
                                toast(sp.optString("name") + "에 문자를 보냈어요");
                                try {
                                    Net.call(this, "log", null, new JSONObject().put("name", sp.optString("name")).put("phone", sp.optString("phone")).put("message", msg),
                                            r -> { }, e -> toast("문자는 보냈지만 시트 기록 실패: " + e));
                                } catch (Exception ignored) { }
                            }
                            draft = template(null);
                            showTab(asOrder ? 0 : 1);
                        });
                        return true;
                    }, null, null);
        });
    }

    /** 예약 발송 시트: 기본 오늘 18:20 (지났으면 30분 뒤) */
    private void scheduleSheet(JSONObject sp, String msg, boolean asOrder) {
        if (ScheduledSend.get(this) != null) { toast("이미 예약된 문자가 있어요. 먼저 취소하거나 보내 주세요."); return; }
        Calendar t = Calendar.getInstance();
        t.set(Calendar.HOUR_OF_DAY, 18);
        t.set(Calendar.MINUTE, 20);
        t.set(Calendar.SECOND, 0);
        t.set(Calendar.MILLISECOND, 0);
        if (t.getTimeInMillis() <= System.currentTimeMillis() + 60_000) {
            t = Calendar.getInstance();
            t.add(Calendar.MINUTE, 30);
            t.set(Calendar.SECOND, 0);
        }
        final long[] at = {t.getTimeInMillis()};

        LinearLayout timeRow = row();
        timeRow.setBackground(round(PRIMARY_SOFT, 16, 0));
        timeRow.setPadding(dp(16), dp(12), dp(10), dp(12));
        ImageView ic = new ImageView(this);
        ic.setImageResource(R.drawable.ic_schedule);
        ic.setImageTintList(ColorStateList.valueOf(PRIMARY));
        timeRow.addView(ic, new LinearLayout.LayoutParams(dp(22), dp(22)));
        timeRow.addView(space(10));
        TextView tv = text(ScheduledSend.timeLabel(at[0]), 20, PRIMARY, true);
        timeRow.addView(tv, new LinearLayout.LayoutParams(0, -2, 1));
        TextView change = text("시간 변경", 14, PRIMARY, true);
        change.setPadding(dp(12), dp(8), dp(12), dp(8));
        change.setBackground(ripple(CARD, 12, 0));
        change.setOnClickListener(v -> {
            Calendar cur = Calendar.getInstance();
            cur.setTimeInMillis(at[0]);
            new TimePickerDialog(this, (tp, h, m) -> {
                Calendar n = Calendar.getInstance();
                n.set(Calendar.HOUR_OF_DAY, h);
                n.set(Calendar.MINUTE, m);
                n.set(Calendar.SECOND, 0);
                n.set(Calendar.MILLISECOND, 0);
                if (n.getTimeInMillis() <= System.currentTimeMillis()) n.add(Calendar.DAY_OF_MONTH, 1);
                at[0] = n.getTimeInMillis();
                tv.setText(ScheduledSend.timeLabel(at[0]));
            }, cur.get(Calendar.HOUR_OF_DAY), cur.get(Calendar.MINUTE), true).show();
        });
        timeRow.addView(change);

        String note = asOrder ? "그 시각에 자동으로 보내고 시트1에 기록해요" : "그 시각에 자동으로 보내요 (앱을 안 열어도 돼요)";
        sheet("예약 발송", sendBody(sp.optString("name"), sp.optString("phone"), msg, note, timeRow), "예약하기", PRIMARY, () -> {
            if (at[0] <= System.currentTimeMillis() + 30_000) { toast("지난 시각이에요. 시간을 다시 골라 주세요."); return false; }
            try {
                JSONObject body;
                String kind;
                if (asOrder) {
                    body = orderPayload(msg);
                    kind = "ordered";
                    if (body == null) { toast("'*' 품목 줄이 없어요."); return false; }
                } else {
                    body = new JSONObject().put("name", sp.optString("name")).put("phone", sp.optString("phone")).put("message", msg);
                    kind = "log";
                }
                JSONObject job = new JSONObject().put("at", at[0]).put("to", sp.optString("phone")).put("name", sp.optString("name"))
                        .put("msg", msg).put("kind", kind).put("body", body);
                ScheduledSend.set(this, job);
                hadSched = true;
            } catch (Exception e) { toast(e.toString()); return false; }
            toast(ScheduledSend.timeLabel(at[0]) + "에 보낼게요");
            orderCtx = null;
            orderSkipped = null;
            draft = template(null);
            showTab(0);
            return true;
        }, null, null);
    }

    /** 예약 대기 중 카드 (오늘 발주·문자 작성 탭 위쪽) */
    private View schedCard() {
        JSONObject j = ScheduledSend.get(this);
        if (j == null) return null;
        boolean failed = j.optBoolean("failed"), sending = j.optBoolean("sending");
        LinearLayout c = card();
        c.setBackground(round(failed ? DANGER_SOFT : 0xFFEFF4FF, 20, failed ? 0xFFFBCFD8 : 0xFFD6E2FF));
        LinearLayout top = row();
        ImageView ic = new ImageView(this);
        ic.setImageResource(R.drawable.ic_schedule);
        int col = failed ? DANGER : THEME[1];
        ic.setImageTintList(ColorStateList.valueOf(col));
        top.addView(ic, new LinearLayout.LayoutParams(dp(22), dp(22)));
        top.addView(space(10));
        LinearLayout tt = new LinearLayout(this);
        tt.setOrientation(LinearLayout.VERTICAL);
        tt.addView(text(failed ? "예약 발송 실패" : sending ? "예약 문자 보내는 중…" : ScheduledSend.timeLabel(j.optLong("at")) + " 예약 발송", 16, col, true));
        int n = 0;
        for (String ln : j.optString("msg").split("\n")) if (ln.trim().startsWith("*")) n++;
        tt.addView(text(j.optString("name") + " · 품목 " + n + "줄" + ("ordered".equals(j.optString("kind")) ? " · 오늘 발주" : ""), 13, SUB, false));
        top.addView(tt, new LinearLayout.LayoutParams(0, -2, 1));
        c.addView(top);
        if (!sending) {
            LinearLayout btns = row();
            btns.setGravity(Gravity.END);
            btns.setPadding(0, dp(12), 0, 0);
            TextView view = text("내용 보기", 14, SUB, true);
            view.setPadding(dp(12), dp(8), dp(12), dp(8));
            view.setOnClickListener(v -> sheet("예약된 문자", sendBody(j.optString("name"), j.optString("to"), j.optString("msg"), null, null), "닫기", PRIMARY, () -> true, null, null));
            TextView cancel = text("예약 취소", 14, DANGER, true);
            cancel.setPadding(dp(12), dp(8), dp(12), dp(8));
            cancel.setOnClickListener(v -> confirm("예약 취소", "예약한 문자를 보내지 않고 지울까요?", "예약 취소", DANGER, () -> { ScheduledSend.cancel(this); hadSched = false; showTab(tab); }));
            TextView now = pill("지금 보내기", true);
            now.setBackground(ripple(col, 20, 0));
            now.setOnClickListener(v -> confirm("지금 보내기", "예약 시각을 기다리지 않고 지금 바로 보낼까요?", "보내기", () -> { ScheduledSend.fireNow(this); toast("보내는 중…"); showTab(tab); }));
            btns.addView(view);
            btns.addView(cancel);
            btns.addView(space(6));
            btns.addView(now);
            c.addView(btns);
        }
        return c;
    }

    /** 아바타 글자: '#지평막걸리' → '지' (기호는 건너뜀) */
    private static String initial(String name) {
        for (int k = 0; k < name.length(); k++) if (Character.isLetterOrDigit(name.charAt(k))) return name.substring(k, k + 1);
        return "?";
    }

    /** '*' 줄은 있는데 모두 비어 있으면 true (양식만 있고 품목이 없는 문자) */
    private static boolean emptyItems(String msg) {
        boolean star = false;
        for (String ln : msg.split("\n")) {
            String t = ln.trim();
            if (!t.startsWith("*")) continue;
            star = true;
            if (t.substring(1).trim().length() > 0) return false;
        }
        return star;
    }

    private void insertItemLine(EditText et) {
        String t = et.getText().toString();
        int pos = et.getSelectionEnd() < 0 ? t.length() : et.getSelectionEnd();
        int eol = t.indexOf('\n', pos);
        if (eol < 0) eol = t.length();
        et.getText().insert(eol, "\n*");
        et.setSelection(eol + 2);
    }

    private String template(String lines) {
        String store = BuildConfig.STORE_NAME.isEmpty() ? "" : BuildConfig.STORE_NAME + "\n";
        return store + "-\n" + (lines == null ? "*" : lines) + "\n-\n부탁드립니다";
    }

    // ═════════════════════════ 탭 3: 발주처 ═════════════════════════

    private void buildSuppliers(LinearLayout page) {
        JSONArray s = suppliers();
        page.addView(sectionHeader("등록된 발주처", s.length() + "곳"));
        if (s.length() == 0) page.addView(empty("등록된 발주처가 없어요", "아래 버튼으로 추가해 주세요."));
        else {
            LinearLayout c = card();
            c.setPadding(dp(6), dp(6), dp(6), dp(6));
            for (int i = 0; i < s.length(); i++) {
                final int idx = i;
                JSONObject o = s.optJSONObject(i);
                LinearLayout r = row();
                r.setPadding(dp(10), dp(12), dp(8), dp(12));
                r.setBackground(ripple(CARD, 16, 0));
                r.setOnClickListener(v -> editSupplier(idx, () -> showTab(2)));
                String nm = o.optString("name");
                TextView avatar = text(initial(nm), 18, PRIMARY, true);
                avatar.setGravity(Gravity.CENTER);
                avatar.setBackground(round(PRIMARY_SOFT, 14, 0));
                r.addView(avatar, new LinearLayout.LayoutParams(dp(46), dp(46)));
                r.addView(space(14));
                LinearLayout info = new LinearLayout(this);
                info.setOrientation(LinearLayout.VERTICAL);
                LinearLayout nmRow = row();
                nmRow.addView(text(nm, 16, TEXT, true));
                if (i == mainIndex()) { nmRow.addView(space(6)); nmRow.addView(tag("★ 오늘 발주", PRIMARY, PRIMARY_SOFT)); }
                info.addView(nmRow);
                TextView ph = text(o.optString("phone"), 13, MUTED, false);
                ph.setPadding(0, dp(3), 0, 0);
                info.addView(ph);
                r.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
                TextView write = pill("문자", true);
                write.setOnClickListener(v -> { selected = idx; showTab(1); });
                r.addView(write);
                c.addView(r);
            }
            page.addView(c);
        }
        TextView hint = text("눌러서 수정·삭제 · 구글시트 '발주처' 탭과 자동으로 맞춰져요", 12, MUTED, false);
        hint.setPadding(dp(4), dp(10), 0, 0);
        page.addView(hint);

        TextView add = text("＋  발주처 추가", 16, PRIMARY, true);
        add.setGravity(Gravity.CENTER);
        GradientDrawable dash = new GradientDrawable();
        dash.setColor(CARD);
        dash.setCornerRadius(dp(18));
        dash.setStroke(dp(2), PRIMARY, dp(8), dp(6));
        add.setBackground(new RippleDrawable(ColorStateList.valueOf(0x14000000), dash, round(Color.BLACK, 18, 0)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(58));
        lp.topMargin = dp(16);
        add.setOnClickListener(v -> editSupplier(-1, () -> showTab(2)));
        page.addView(add, lp);
    }

    private void editSupplier(int idx, Runnable after) {
        JSONArray s = suppliers();
        JSONObject cur = idx >= 0 ? s.optJSONObject(idx) : null;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        EditText name = field("발주처 이름 (예: 드림푸드)", InputType.TYPE_CLASS_TEXT);
        EditText phone = field("전화번호", InputType.TYPE_CLASS_PHONE);
        if (cur != null) { name.setText(cur.optString("name")); phone.setText(cur.optString("phone")); }
        TextView fromContacts = tonal("연락처에서 가져오기");
        fromContacts.setOnClickListener(v -> {
            pickName = name;
            pickPhone = phone;
            try { startActivityForResult(new Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI), REQ_CONTACT); }
            catch (Exception e) { toast("연락처 앱을 열 수 없습니다."); }
        });
        box.addView(fromContacts, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams fl = new LinearLayout.LayoutParams(-1, -2);
        fl.topMargin = dp(12);
        box.addView(name, fl);
        LinearLayout.LayoutParams fl2 = new LinearLayout.LayoutParams(-1, -2);
        fl2.topMargin = dp(8);
        box.addView(phone, fl2);

        Runnable delete = () -> confirm("발주처 삭제", cur.optString("name") + "을(를) 목록에서 지울까요?", "삭제", DANGER, () -> {
            JSONArray n = new JSONArray();
            for (int i = 0; i < s.length(); i++) if (i != idx) n.put(s.optJSONObject(i));
            saveSuppliers(n);
            if (selected >= n.length()) selected = 0;
            after.run();
        });
        sheet(cur == null ? "발주처 추가" : "발주처 수정", box, "저장", PRIMARY, () -> {
            String nm = name.getText().toString().trim(), ph = phone.getText().toString().trim();
            if (nm.isEmpty() || ph.replaceAll("[^0-9]", "").length() < 8) { toast("이름과 전화번호를 확인해 주세요."); return false; }
            try { if (cur != null) s.put(idx, supplier(nm, ph)); else s.put(supplier(nm, ph)); } catch (Exception ignored) { }
            saveSuppliers(s);
            after.run();
            return true;
        }, cur != null ? "삭제" : null, cur != null ? delete : null);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_CONTACT || res != RESULT_OK || data == null || data.getData() == null || pickPhone == null) return;
        Uri uri = data.getData();
        String[] cols = {ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER};
        try (Cursor c = getContentResolver().query(uri, cols, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                if (pickName.getText().toString().trim().isEmpty()) pickName.setText(c.getString(0));
                pickPhone.setText(c.getString(1));
            }
        } catch (Exception e) { toast("연락처를 읽지 못했습니다."); }
    }

    private JSONArray suppliers() {
        try { return new JSONArray(prefs.getString("suppliers", "[]")); } catch (Exception e) { return new JSONArray(); }
    }

    private void saveSuppliers(JSONArray a) {
        prefs.edit().putString("suppliers", a.toString()).apply();
        try { Net.call(this, "saveSuppliers", null, new JSONObject().put("suppliers", a), r -> { }, e -> toast("시트 저장 실패(휴대폰에는 저장됨): " + e)); }
        catch (Exception ignored) { }
    }

    private void syncSuppliers() {
        Net.call(this, "suppliers", null, null, r -> {
            JSONArray server = r.optJSONArray("suppliers");
            if (server != null && server.length() > 0) {
                prefs.edit().putString("suppliers", server.toString()).apply();
                if (tab != 0) showTab(tab);
            } else if (suppliers().length() > 0) saveSuppliers(suppliers());
        }, e -> { });
    }

    private static JSONObject supplier(String name, String phone) {
        JSONObject o = new JSONObject();
        try { o.put("name", name); o.put("phone", phone); } catch (Exception ignored) { }
        return o;
    }

    private int mainIndex() {
        JSONArray s = suppliers();
        String d = BuildConfig.RECIPIENT.replaceAll("[^0-9]", "");
        for (int i = 0; i < s.length(); i++) if (s.optJSONObject(i).optString("phone").replaceAll("[^0-9]", "").equals(d)) return i;
        return s.length() > 0 ? 0 : -1;
    }

    private String nameOf(String phone) {
        String d = phone.replaceAll("[^0-9]", "");
        JSONArray s = suppliers();
        for (int i = 0; i < s.length(); i++)
            if (s.optJSONObject(i).optString("phone").replaceAll("[^0-9]", "").equals(d)) return s.optJSONObject(i).optString("name");
        return "받는 번호";
    }

    // ═════════════════════════ 설정 ═════════════════════════

    private void showSettings() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        Switch sw = new Switch(this);
        sw.setText("매일 발주 알림");
        sw.setTextSize(16);
        sw.setChecked(DailyAlarm.enabled(this));
        box.addView(sw);
        final int[] hm = {DailyAlarm.hour(this), DailyAlarm.minute(this)};
        TextView time = tonal(String.format(Locale.KOREA, "알림 시각  %02d:%02d", hm[0], hm[1]));
        time.setOnClickListener(v -> new TimePickerDialog(this, (tp, h, m) -> {
            hm[0] = h; hm[1] = m;
            time.setText(String.format(Locale.KOREA, "알림 시각  %02d:%02d", h, m));
        }, hm[0], hm[1], true).show());
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(-1, -2);
        tl.topMargin = dp(10);
        box.addView(time, tl);

        // 웹앱 주소·토큰은 평소엔 숨김 (고급)
        TextView adv = text("고급 설정 보기 ▾", 13, MUTED, true);
        adv.setPadding(dp(4), dp(20), 0, dp(6));
        box.addView(adv);
        LinearLayout advBox = new LinearLayout(this);
        advBox.setOrientation(LinearLayout.VERTICAL);
        advBox.setVisibility(View.GONE);
        EditText url = field("웹앱 주소", InputType.TYPE_TEXT_VARIATION_URI);
        url.setText(prefs.getString("url", ""));
        EditText tok = field("토큰", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        tok.setText(prefs.getString("token", ""));
        advBox.addView(text("웹앱 연결 (바꿀 일이 거의 없어요)", 12, MUTED, false));
        LinearLayout.LayoutParams ul = new LinearLayout.LayoutParams(-1, -2);
        ul.topMargin = dp(6);
        advBox.addView(url, ul);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        advBox.addView(tok, lp);
        box.addView(advBox);
        adv.setOnClickListener(v -> {
            boolean show = advBox.getVisibility() != View.VISIBLE;
            advBox.setVisibility(show ? View.VISIBLE : View.GONE);
            adv.setText(show ? "고급 설정 접기 ▴" : "고급 설정 보기 ▾");
        });
        TextView ver = text("발주에이전트 " + BuildConfig.VERSION_NAME, 12, MUTED, false);
        ver.setPadding(dp(4), dp(12), 0, 0);
        box.addView(ver);

        sheet("알림 · 설정", box, "저장", PRIMARY, () -> {
            prefs.edit().putString("url", url.getText().toString().trim()).putString("token", tok.getText().toString().trim()).apply();
            DailyAlarm.set(this, sw.isChecked(), hm[0], hm[1]);
            toast(sw.isChecked() ? String.format(Locale.KOREA, "매일 %02d:%02d에 알려드릴게요", hm[0], hm[1]) : "매일 알림을 껐어요");
            loadToday();
            showTab(tab);
            return true;
        }, null, null);
    }

    // ═════════════════════════ SMS ═════════════════════════

    private void sendSms(String to, String msg, Runnable ok) {
        if (!Sms.granted(this)) {
            requestPermissions(Sms.PERMS, REQ_PERM);
            toast("문자 발송에 필요한 권한(SMS, 전화)을 허용한 뒤 다시 눌러 주세요.");
            return;
        }
        if (sendingKey != null) { toast("이전 문자를 보내는 중입니다."); return; }
        try {
            SmsManager sms = Sms.manager(this);
            ArrayList<String> parts = sms.divideMessage(msg);
            String key = String.valueOf(System.currentTimeMillis());
            ArrayList<PendingIntent> sent = new ArrayList<>();
            for (int i = 0; i < parts.size(); i++) {
                Intent it = new Intent(ACTION_SENT).setPackage(getPackageName()).putExtra("key", key);
                sent.add(PendingIntent.getBroadcast(this, i, it, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
            }
            sendingKey = key;
            partsLeft = parts.size();
            partFailed = false;
            onSentOk = ok;
            toast("문자 보내는 중…");
            sms.sendMultipartTextMessage(to.replaceAll("[^0-9]", ""), null, parts, sent, null);
        } catch (Exception e) {
            sendingKey = null;
            toast("발송 오류: " + e.getMessage());
        }
    }

    // ═════════════════════════ UI 헬퍼 ═════════════════════════

    private static String todayIso() {
        Calendar c = Calendar.getInstance();
        return String.format(Locale.KOREA, "%04d-%02d-%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH));
    }

    private static String todayLabel() {
        Calendar c = Calendar.getInstance();
        String[] w = {"일", "월", "화", "수", "목", "금", "토"};
        return (c.get(Calendar.MONTH) + 1) + "월 " + c.get(Calendar.DAY_OF_MONTH) + "일 " + w[c.get(Calendar.DAY_OF_WEEK) - 1] + "요일";
    }

    private static String num(double d) { return d == Math.floor(d) ? String.valueOf((int) d) : String.valueOf(d); }

    private int statusColor(String s) { return "주기 지남".equals(s) ? DANGER : "오늘쯤".equals(s) ? AMBER : BLUE; }
    private int statusSoft(String s) { return "주기 지남".equals(s) ? DANGER_SOFT : "오늘쯤".equals(s) ? AMBER_SOFT : BLUE_SOFT; }

    // ── 바텀시트 ──

    interface SheetOk { boolean run(); }   // true 면 닫힘

    /** 아래에서 올라오는 둥근 시트. extraText 가 있으면 왼쪽에 빨간 보조 버튼(삭제 등). */
    private Dialog sheet(String title, View body, String okText, int okColor, SheetOk ok, String extraText, Runnable extra) {
        Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        float r = dp(28);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        box.setBackground(bg);
        box.setPadding(dp(22), dp(10), dp(22), dp(26));

        View handle = new View(this);
        handle.setBackground(round(0xFFD5DBE3, 3, 0));
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(dp(40), dp(5));
        hl.gravity = Gravity.CENTER_HORIZONTAL;
        hl.bottomMargin = dp(18);
        box.addView(handle, hl);
        TextView t = text(title, 21, TEXT, true);
        t.setLetterSpacing(-0.01f);
        box.addView(t);
        if (body != null) {
            LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(-1, -2);
            bl.topMargin = dp(16);
            box.addView(body, bl);
        }
        LinearLayout btns = row();
        btns.setPadding(0, dp(22), 0, 0);
        if (extraText != null) {
            TextView ex = text(extraText, 15, DANGER, true);
            ex.setGravity(Gravity.CENTER);
            ex.setBackground(ripple(DANGER_SOFT, 16, 0));
            ex.setOnClickListener(v -> { d.dismiss(); extra.run(); });
            btns.addView(ex, new LinearLayout.LayoutParams(dp(72), dp(54)));
            btns.addView(space(10));
        }
        TextView cancel = text("취소", 16, SUB, true);
        cancel.setGravity(Gravity.CENTER);
        cancel.setBackground(ripple(SLATE_SOFT, 16, 0));
        cancel.setOnClickListener(v -> d.dismiss());
        btns.addView(cancel, new LinearLayout.LayoutParams(0, dp(54), 1));
        btns.addView(space(10));
        TextView okB = text(okText, 16, Color.WHITE, true);
        okB.setGravity(Gravity.CENTER);
        okB.setBackground(ripple(okColor, 16, 0));
        okB.setOnClickListener(v -> { if (ok.run()) d.dismiss(); });
        btns.addView(okB, new LinearLayout.LayoutParams(0, dp(54), 1.7f));
        box.addView(btns);

        d.setContentView(box);
        d.show();
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(-1, -2);
            w.setGravity(Gravity.BOTTOM);
            w.setWindowAnimations(android.R.style.Animation_InputMethod);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            w.setDimAmount(0.45f);
        }
        return d;
    }

    private void confirm(String title, String msg, String okText, Runnable ok) { confirm(title, msg, okText, PRIMARY, ok); }

    private void confirm(String title, String msg, String okText, int color, Runnable ok) {
        TextView b = text(msg, 15, SUB, false);
        b.setLineSpacing(dp(4), 1f);
        sheet(title, b, okText, color, () -> { ok.run(); return true; }, null, null);
    }

    /** 발송 확인 본문: 받는 곳 카드 + 문자 미리보기 + 안내 칩 */
    private View sendBody(String name, String phone, String msg, String note, View extra) {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);

        LinearLayout who = row();
        who.setBackground(round(BG, 16, 0));
        who.setPadding(dp(12), dp(12), dp(14), dp(12));
        TextView av = text(initial(name), 17, PRIMARY, true);
        av.setGravity(Gravity.CENTER);
        av.setBackground(round(PRIMARY_SOFT, 12, 0));
        who.addView(av, new LinearLayout.LayoutParams(dp(42), dp(42)));
        who.addView(space(12));
        LinearLayout nm = new LinearLayout(this);
        nm.setOrientation(LinearLayout.VERTICAL);
        nm.addView(text(name, 16, TEXT, true));
        TextView ph = text(phone, 13, MUTED, false);
        ph.setPadding(0, dp(2), 0, 0);
        nm.addView(ph);
        who.addView(nm, new LinearLayout.LayoutParams(0, -2, 1));
        b.addView(who);

        TextView m = text(msg, 14, TEXT, false);
        m.setLineSpacing(dp(3), 1f);
        m.setPadding(dp(16), dp(14), dp(16), dp(14));
        ScrollView sv = new ScrollView(this);
        sv.setBackground(round(CARD, 16, LINE));
        sv.addView(m);
        int lines = msg.split("\n").length;
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(-1, lines > 12 ? dp(280) : -2);
        ml.topMargin = dp(10);
        b.addView(sv, ml);

        if (extra != null) {
            LinearLayout.LayoutParams el = new LinearLayout.LayoutParams(-1, -2);
            el.topMargin = dp(10);
            b.addView(extra, el);
        }
        if (note != null) {
            LinearLayout n = row();
            n.setBackground(round(PRIMARY_SOFT, 12, 0));
            n.setPadding(dp(12), dp(10), dp(12), dp(10));
            ImageView ic = new ImageView(this);
            ic.setImageResource(R.drawable.ic_check);
            ic.setImageTintList(ColorStateList.valueOf(PRIMARY));
            n.addView(ic, new LinearLayout.LayoutParams(dp(18), dp(18)));
            n.addView(space(8));
            n.addView(text(note, 13, PRIMARY, true), new LinearLayout.LayoutParams(0, -2, 1));
            LinearLayout.LayoutParams nl = new LinearLayout.LayoutParams(-1, -2);
            nl.topMargin = dp(10);
            b.addView(n, nl);
        }
        return b;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(bold ? Typeface.create("sans-serif-medium", Typeface.BOLD) : Typeface.create("sans-serif", Typeface.NORMAL));
        t.setIncludeFontPadding(true);
        return t;
    }

    private TextView label(String s) { return text(s, 14, SUB, true); }

    private View sectionHeader(String title, String badge) {
        LinearLayout r = row();
        r.setPadding(dp(4), dp(22), dp(4), dp(10));
        r.addView(text(title, 18, TEXT, true));
        if (badge != null && !badge.isEmpty()) {
            r.addView(space(8));
            TextView b = text(badge, 12, SUB, true);
            b.setBackground(round(0xFFE8ECF1, 10, 0));
            b.setPadding(dp(8), dp(2), dp(8), dp(2));
            r.addView(b);
        }
        return r;
    }

    private TextView tag(String s, int fg, int bg) {
        TextView t = text(s, 11, fg, true);
        t.setBackground(round(bg, 8, 0));
        t.setPadding(dp(7), dp(2), dp(7), dp(2));
        return t;
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(round(CARD, 22, LINE));
        c.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(12);
        c.setLayoutParams(lp);
        return c;
    }

    private View empty(String title, String sub) {
        LinearLayout c = card();
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        c.setPadding(dp(16), dp(32), dp(16), dp(32));
        c.addView(text(title, 16, TEXT, true));
        TextView s = text(sub, 13, MUTED, false);
        s.setGravity(Gravity.CENTER);
        s.setPadding(0, dp(6), 0, 0);
        c.addView(s);
        return c;
    }

    private TextView pill(String s, boolean primary) {
        TextView t = text(s, 14, primary ? Color.WHITE : PRIMARY, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(16), dp(9), dp(16), dp(9));
        t.setBackground(ripple(primary ? PRIMARY : PRIMARY_SOFT, 20, 0));
        return t;
    }

    private TextView tonal(String s) {
        TextView t = text(s, 15, PRIMARY, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(16), dp(14), dp(16), dp(14));
        t.setBackground(ripple(PRIMARY_SOFT, 16, 0));
        return t;
    }

    private TextView chip(String s, boolean on) {
        TextView t = text(s, 14, on ? Color.WHITE : TEXT, on);
        t.setPadding(dp(14), dp(9), dp(14), dp(9));
        t.setBackground(ripple(on ? PRIMARY : CARD, 20, on ? 0 : 0xFFDDE3EA));
        return t;
    }

    private ImageView iconButton(int res, int tint, int bg) {
        ImageView iv = new ImageView(this);
        iv.setImageResource(res);
        iv.setImageTintList(ColorStateList.valueOf(tint));
        iv.setPadding(dp(10), dp(10), dp(10), dp(10));
        iv.setBackground(ripple(bg, 22, bg == CARD ? LINE : 0));
        return iv;
    }

    private EditText field(String hint, int type) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setInputType(type);
        e.setTextSize(16);
        e.setTextColor(TEXT);
        e.setBackground(round(BG, 12, LINE));
        e.setPadding(dp(14), dp(12), dp(14), dp(12));
        return e;
    }

    private View space(int w) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(w), 1));
        return v;
    }

    private GradientDrawable round(int color, int r, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(r));
        if (stroke != 0) g.setStroke(dp(1), stroke);
        return g;
    }

    private Drawable ripple(int color, int r, int stroke) {
        return new RippleDrawable(ColorStateList.valueOf(0x1F000000), round(color, r, stroke), round(Color.BLACK, r, 0));
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
