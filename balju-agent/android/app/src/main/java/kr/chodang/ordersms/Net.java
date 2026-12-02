package kr.chodang.ordersms;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 구글시트 웹앱 호출 */
final class Net {
    interface Ok { void on(JSONObject r); }
    interface Err { void on(String e); }

    private static final ExecutorService IO = Executors.newFixedThreadPool(3);   // 추천·대기열·이력을 동시에
    private static final Handler UI = new Handler(Looper.getMainLooper());

    static SharedPreferences prefs(Context c) {
        SharedPreferences p = c.getApplicationContext().getSharedPreferences("cfg", Context.MODE_PRIVATE);
        if (p.getString("url", "").isEmpty() && !BuildConfig.WEB_APP_URL.isEmpty())
            p.edit().putString("url", BuildConfig.WEB_APP_URL).putString("token", BuildConfig.TOKEN).apply();
        return p;
    }

    /** 비동기 호출, 결과는 메인 스레드로 */
    static void call(Context c, String action, String id, JSONObject body, Ok ok, Err err) {
        Context app = c.getApplicationContext();
        IO.execute(() -> {
            try {
                JSONObject r = request(app, action, id, body);
                UI.post(() -> { if (ok != null) ok.on(r); });
            } catch (Exception e) {
                String m = friendly(e);
                UI.post(() -> { if (err != null) err.on(m); });
            }
        });
    }

    /** 네트워크 오류를 사장님이 이해할 수 있는 말로 */
    static String friendly(Exception e) {
        if (e instanceof java.net.UnknownHostException || e instanceof java.net.ConnectException || e instanceof java.net.NoRouteToHostException)
            return "인터넷에 연결되어 있지 않아요. 와이파이나 데이터를 켜고 새로고침(↻)을 눌러 주세요.";
        if (e instanceof java.net.SocketTimeoutException)
            return "응답이 늦어요. 잠시 뒤 새로고침(↻)을 눌러 주세요.";
        if (e instanceof javax.net.ssl.SSLException)
            return "연결이 불안정해요. 잠시 뒤 다시 시도해 주세요.";
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    /** 동기 호출 (백그라운드 스레드에서만) */
    static JSONObject request(Context c, String action, String id, JSONObject body) throws Exception {
        SharedPreferences p = prefs(c);
        String base = p.getString("url", "");
        if (base.isEmpty()) throw new Exception("설정(⚙)에서 웹앱 주소를 입력하세요.");
        String u = base + "?action=" + action + "&token=" + URLEncoder.encode(p.getString("token", ""), "UTF-8")
                + (id != null ? "&id=" + URLEncoder.encode(id, "UTF-8") : "");
        String text;
        if (body == null) {
            text = read(open(u, true));
        } else {
            // Apps Script 는 POST 처리 후 302 로 결과 주소를 알려 줌 → 그 주소를 GET
            HttpURLConnection c1 = open(u, false);
            c1.setRequestMethod("POST");
            c1.setDoOutput(true);
            c1.setRequestProperty("Content-Type", "text/plain;charset=utf-8");
            try (OutputStream os = c1.getOutputStream()) { os.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
            int code = c1.getResponseCode();
            if (code >= 300 && code < 400 && c1.getHeaderField("Location") != null)
                text = read(open(c1.getHeaderField("Location"), true));
            else text = read(c1);
        }
        JSONObject r;
        try { r = new JSONObject(text); } catch (Exception e) { throw new Exception("웹앱 응답 오류"); }
        if (!r.optBoolean("ok")) throw new Exception("서버 오류: " + r.optString("error"));
        return r;
    }

    private static HttpURLConnection open(String u, boolean follow) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setInstanceFollowRedirects(follow);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        return c;
    }

    private static String read(HttpURLConnection c) throws Exception {
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in == null) throw new Exception("HTTP " + code);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) bo.write(buf, 0, n);
        return bo.toString("UTF-8");
    }
}
