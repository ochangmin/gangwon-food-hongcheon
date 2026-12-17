package kr.metaict.gwfood;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.speech.tts.TextToSpeech;
import android.webkit.CookieManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 운행 중 위치 보고 서비스 (포그라운드 서비스 · 알림 표시)
 * - 기사가 T맵·카카오맵 등 내비 앱으로 넘어가거나 화면이 꺼져도 휴대폰 GPS 위치를 센터(dev_pos/{기사ID})로 보낸다
 *   (30초마다 또는 50m 이동 시 · 센터가 '위치 찾기'를 누르면 바로)
 * - 다음 배송지 150m 안에 들어오면 진동·음성·알림으로 도착을 알린다 (도착 처리는 기사가 앱에서 직접)
 * - 운행이 끝나거나 로그아웃하면 웹 화면이 stop 을 보내 서비스가 꺼진다
 */
public class TrackService extends Service implements LocationListener {
    static final String CH = "track", CH_ARRIVE = "arrive";
    static final int NID = 71, NID_ARRIVE = 72;
    static final String ACT_START = "start", ACT_UPDATE = "update", ACT_STOP = "stop";
    static volatile boolean running = false;

    String server = "", driverId = "", name = "", veh = "", course = "";
    JSONArray stops = new JSONArray(); int next = -1; boolean run = false;
    Location last, lastSent; long lastSentAt = 0, lastReqCheck = 0, ackAt = 0;
    int arrivedNotified = -1;
    HandlerThread worker; Handler bg; final Handler ui = new Handler(Looper.getMainLooper());
    TextToSpeech tts; boolean ttsOk = false;
    PowerManager.WakeLock wl;

    @Override public IBinder onBind(Intent i){return null;}

    @Override public void onCreate(){
        super.onCreate();
        worker = new HandlerThread("track");worker.start();bg = new Handler(worker.getLooper());
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26){
            NotificationChannel c = new NotificationChannel(CH, "운행 중 위치 보고", NotificationManager.IMPORTANCE_LOW);c.setDescription("배송 운행 중 센터로 위치를 보내는 동안 표시됩니다.");nm.createNotificationChannel(c);
            NotificationChannel a = new NotificationChannel(CH_ARRIVE, "배송지 도착 알림", NotificationManager.IMPORTANCE_HIGH);a.setDescription("다음 배송지에 가까워지면 알립니다.");nm.createNotificationChannel(a);
        }
        tts = new TextToSpeech(this, st -> {ttsOk = st == TextToSpeech.SUCCESS;if (ttsOk) tts.setLanguage(Locale.KOREAN);});
    }

    @Override public int onStartCommand(Intent in, int flags, int id){
        String act = in == null ? ACT_START : String.valueOf(in.getAction());
        if (ACT_STOP.equals(act)){stopAll();return START_NOT_STICKY;}
        if (in != null && in.hasExtra("cfg")) apply(in.getStringExtra("cfg"));
        Notification n = note();
        try{if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION); else startForeground(NID, n);}
        catch(Exception e){running = false;stopSelf();return START_NOT_STICKY;} // 백그라운드에서 다시 띄워져 위치 권한을 못 쓰는 경우 (앱을 열면 다시 시작됨)
        if (!running){
            running = true;
            try{
                LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
                if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED){
                    if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 5000, 10, this, worker.getLooper());
                    if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 15000, 30, this, worker.getLooper());
                }
            }catch(SecurityException e){}
            // 화면이 꺼져도 위치 보고가 멈추지 않게 (운행 중에만, 최대 12시간)
            try{PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gwfood:track");wl.acquire(12 * 3600_000L);}catch(Exception e){}
            bg.postDelayed(tick, 20000);
        }
        return START_NOT_STICKY;
    }

    void apply(String cfg){
        try{
            JSONObject o = new JSONObject(cfg);
            // 보낼 곳은 앱에 설정된 서버로만 (웹 화면이 넘긴 값은 쓰지 않음)
            String mine = MainActivity.normalizeServer(getSharedPreferences("gw", MODE_PRIVATE).getString("server", MainActivity.DEF_SERVER));
            server = mine != null ? mine : MainActivity.DEF_SERVER;
            driverId = o.optString("driverId", driverId);name = o.optString("name", name);veh = o.optString("veh", veh);course = o.optString("course", course);
            stops = o.optJSONArray("stops") != null ? o.optJSONArray("stops") : stops;
            int nx = o.optInt("next", next);if (nx != next) arrivedNotified = -1;next = nx;
            run = o.optBoolean("run", run);
        }catch(Exception e){}
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        try{nm.notify(NID, note());}catch(Exception e){}
    }

    JSONObject nextStop(){return next >= 0 && next < stops.length() ? stops.optJSONObject(next) : null;}

    Notification note(){
        JSONObject s = nextStop();
        String title = run ? "운행 중 · 위치를 센터로 보내는 중" : "근무 중 · 위치를 센터로 보내는 중";
        String text = s != null ? "다음 배송지: " + s.optString("name") + (last != null ? " · " + km(dist(last, s)) : "") : (name.isEmpty() ? "" : name + " 기사");
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH) : new Notification.Builder(this);
        return b.setSmallIcon(R.mipmap.ic_launcher).setContentTitle(title).setContentText(text).setContentIntent(pi).setOngoing(true).setOnlyAlertOnce(true).build();
    }

    static double dist(Location l, JSONObject s){
        float[] r = new float[1];Location.distanceBetween(l.getLatitude(), l.getLongitude(), s.optDouble("lat"), s.optDouble("lng"), r);return r[0];
    }
    static String km(double m){return m < 1000 ? Math.round(m / 10) * 10 + "m" : String.format(Locale.KOREA, "%.1fkm", m / 1000);}

    @Override public void onLocationChanged(Location l){
        if (l == null) return;
        // 정확도가 아주 나쁜 값(1km 넘음)은 GPS 값이 있으면 버린다
        if (last != null && l.getAccuracy() > 1000 && last.getAccuracy() < 200 && l.getTime() - last.getTime() < 120000) return;
        last = l;
        long now = System.currentTimeMillis();
        boolean moved = lastSent == null || l.distanceTo(lastSent) > 50;
        if (now - lastSentAt > 30000 || moved) send(false);
        checkArrive(l);
        try{((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NID, note());}catch(Exception e){}
    }
    @Override public void onStatusChanged(String p, int s, Bundle b){}
    @Override public void onProviderEnabled(String p){}
    @Override public void onProviderDisabled(String p){}

    void checkArrive(Location l){
        JSONObject s = nextStop();if (s == null || !run || arrivedNotified == next || !"이동".equals(s.optString("status"))) return;
        if (dist(l, s) > 150) return;
        arrivedNotified = next;
        final String nm = s.optString("name");
        ui.post(() -> {
            say(nm + " 근처에 도착했습니다. 앱에서 도착 버튼을 눌러 주세요.");
            try{Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(new long[]{0, 400, 200, 400}, -1)); else v.vibrate(800);}catch(Exception e){}
            Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH_ARRIVE) : new Notification.Builder(this);
            try{((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NID_ARRIVE, b.setSmallIcon(R.mipmap.ic_launcher).setContentTitle(nm + " 도착")
                .setContentText("눌러서 앱을 열고 도착 처리하세요").setContentIntent(pi).setAutoCancel(true).build());}catch(Exception e){}
        });
    }

    void say(String t){if (ttsOk) tts.speak(t, TextToSpeech.QUEUE_ADD, null, "gw" + System.nanoTime());}

    final Runnable tick = new Runnable(){
        @Override public void run(){
            if (!running) return;
            checkRequest();
            if (last != null && System.currentTimeMillis() - lastSentAt > 60000) send(false);
            bg.postDelayed(this, 20000);
        }
    };

    // 센터가 '위치 찾기'를 눌렀는지 (dev_pos/{기사ID}.reqAt > ackAt)
    void checkRequest(){
        if (driverId.isEmpty() || server.isEmpty()) return;
        try{
            JSONObject r = post(new JSONObject().put("op", "get").put("path", "dev_pos/" + driverId));
            if (r == null || !r.optBoolean("exists")) return;
            JSONObject d = r.optJSONObject("data");if (d == null) return;
            long req = d.optLong("reqAt", 0), ack = d.optLong("ackAt", 0);
            if (req > ack && req > ackAt){ackAt = req;send(true);}
        }catch(Exception e){}
    }

    void send(boolean force){
        final Location l = last;if (l == null || driverId.isEmpty() || server.isEmpty()) return;
        bg.post(() -> {
            try{
                JSONObject s = nextStop();
                JSONObject d = new JSONObject().put("lat", l.getLatitude()).put("lng", l.getLongitude()).put("acc", Math.round(l.getAccuracy()))
                    .put("name", name).put("veh", veh).put("course", course).put("run", run).put("app", true).put("ackAt", ackAt)
                    .put("label", s != null ? "다음 " + s.optString("name") + "까지 " + km(dist(l, s)) + " (백그라운드)" : "앱 위치 보고 (백그라운드)")
                    .put("batt", batt());
                JSONObject r = post(new JSONObject().put("op", "set").put("path", "dev_pos/" + driverId).put("data", d));
                if (r != null && r.optBoolean("ok")){lastSent = l;lastSentAt = System.currentTimeMillis();}
            }catch(Exception e){}
        });
    }

    int batt(){try{android.os.BatteryManager bm = (android.os.BatteryManager) getSystemService(BATTERY_SERVICE);return bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);}catch(Exception e){return -1;}}

    // 로그인 쿠키(웹뷰와 같은 세션)로 /api/db 호출
    JSONObject post(JSONObject body){
        HttpURLConnection c = null;
        try{
            c = (HttpURLConnection) new URL(server + "/api/db").openConnection();
            c.setConnectTimeout(10000);c.setReadTimeout(10000);c.setRequestMethod("POST");c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            String ck = CookieManager.getInstance().getCookie(server);if (ck != null) c.setRequestProperty("Cookie", ck);
            byte[] b = body.toString().getBytes(StandardCharsets.UTF_8);try (OutputStream os = c.getOutputStream()){os.write(b);}
            int code = c.getResponseCode();
            if (code == 401){ui.post(this::stopAll);return null;} // 로그아웃·다른 기기 로그인 → 서비스 종료
            InputStream is = code < 400 ? c.getInputStream() : c.getErrorStream();if (is == null) return null;
            ByteArrayOutputStream bo = new ByteArrayOutputStream();byte[] buf = new byte[4096];int n;while ((n = is.read(buf)) > 0 && bo.size() < 262144) bo.write(buf, 0, n);
            return new JSONObject(bo.toString("UTF-8"));
        }catch(Exception e){return null;}finally{if (c != null) c.disconnect();}
    }

    void stopAll(){
        running = false;
        try{((LocationManager) getSystemService(LOCATION_SERVICE)).removeUpdates(this);}catch(Exception e){}
        try{if (wl != null && wl.isHeld()) wl.release();}catch(Exception e){}
        bg.removeCallbacks(tick);
        stopForeground(true);stopSelf();
    }

    @Override public void onDestroy(){
        running = false;
        try{((LocationManager) getSystemService(LOCATION_SERVICE)).removeUpdates(this);}catch(Exception e){}
        try{if (wl != null && wl.isHeld()) wl.release();}catch(Exception e){}
        try{tts.shutdown();}catch(Exception e){}
        worker.quitSafely();
        super.onDestroy();
    }
}
