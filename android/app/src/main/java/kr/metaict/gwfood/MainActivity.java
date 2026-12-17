package kr.metaict.gwfood;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.ParcelUuid;
import android.print.PageRange;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintDocumentInfo;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.speech.tts.TextToSpeech;
import java.util.Locale;
import android.text.InputType;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 강원 먹거리 이음 — 학교급식 배송 시스템 통합 앱
 * - 센터 관리자·직원·열람·학교·공급업체·배송 기사가 각자 계정으로 로그인하면 역할에 맞는 화면이 열린다
 *   (권한은 서버가 판단 — 앱은 화면을 담는 틀)
 * - 서버 주소: 기본 급식.shop, 센터 전산실 서버로 옮기면 앱 설정에서 주소만 바꾼다 (http 는 내부망 주소만 허용)
 * - 기사: 휴대폰이 차량 단말 역할 — 블루투스 온습도계(환경센서 0x181A / 샤오미 LYWSD03) 값을 웹 화면(window.__ble)으로 넘긴다
 * - 웹뷰가 못 하는 일 보완: 서류 인쇄(PDF 저장), CSV 저장, 새 버전 알림·내려받기
 */
public class MainActivity extends Activity {
    static final String DEF_SERVER = "https://www.xn--kj0b080b.shop"; // 급식.shop
    static final String APP_VER = "2.1";
    String server = DEF_SERVER;
    String home(){return server + "/?app=android";}
    // 지금 열린 페이지의 출처 — 앱 기능(블루투스·인쇄·저장·바깥 링크)은 설정된 서버 페이지에서만 허용
    volatile String curOrigin = "";
    boolean trusted(){return server.equals(curOrigin);}
    SharedPreferences prefs;

    static String originOf(String url){
        try{
            Uri u = Uri.parse(url);String sc = u.getScheme();if (sc == null) return "";sc = sc.toLowerCase();
            if (!sc.equals("https") && !sc.equals("http")) return "";
            String h = u.getHost();if (h == null || h.isEmpty()) return "";
            int p = u.getPort();if ((sc.equals("https") && p == 443) || (sc.equals("http") && p == 80)) p = -1;
            return sc + "://" + h.toLowerCase() + (p > 0 ? ":" + p : "");
        }catch(Exception e){return "";}
    }
    // http(암호화 안 됨)는 센터 내부망 주소에서만 허용
    static boolean privateHost(String h){
        if (h == null) return false;h = h.toLowerCase();
        if (h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".internal")) return true;
        String[] p = h.split("\\.");if (p.length != 4) return false;
        try{
            int[] v = new int[4];for (int i = 0; i < 4; i++){v[i] = Integer.parseInt(p[i]);if (v[i] < 0 || v[i] > 255) return false;}
            return v[0] == 10 || (v[0] == 192 && v[1] == 168) || (v[0] == 172 && v[1] >= 16 && v[1] <= 31);
        }catch(Exception e){return false;}
    }
    // 사용자가 넣은 주소 → 출처(https://host[:port]) 또는 null
    static String normalizeServer(String in){
        if (in == null) return null;String s = in.trim();if (s.isEmpty()) return null;
        if (s.equals("급식.shop") || s.equals("www.급식.shop")) return DEF_SERVER;
        s = s.replace("급식.shop", "xn--kj0b080b.shop");
        if (s.contains("://") && !s.matches("(?i)^https?://.*")) return null; // ftp:// 등 다른 형식은 받지 않음
        if (!s.matches("(?i)^https?://.*")){
            String host = s.replaceAll("[:/].*$", "");
            s = (privateHost(host) ? "http://" : "https://") + s;
        }
        String o = originOf(s);if (o.isEmpty()) return null;
        String host = Uri.parse(o).getHost();
        if (!host.matches("^[a-z0-9.-]+$")) return null;
        if (o.startsWith("http://") && !privateHost(host)) return null;
        return o;
    }
    void openExternal(Uri u){
        String sc = u == null ? "" : String.valueOf(u.getScheme()).toLowerCase();
        if (!(sc.equals("https") || sc.equals("http") || sc.equals("tel") || sc.equals("geo") || sc.equals("kakaomap") || sc.equals("nmap"))) return;
        try{Intent i = new Intent(Intent.ACTION_VIEW, u);i.addCategory(Intent.CATEGORY_BROWSABLE);startActivity(i);}catch(Exception e){}
    }
    static final int REQ_LOC = 11, REQ_BT = 12, REQ_FILE = 13;

    static final UUID ESS = uuid16(0x181A), TEMP = uuid16(0x2A6E), HUM = uuid16(0x2A6F);
    static final UUID BAT_S = uuid16(0x180F), BAT_C = uuid16(0x2A19);
    static final UUID CCCD = uuid16(0x2902);
    static final UUID MI_S = UUID.fromString("ebe0ccb0-7a0a-4b0c-8a1a-6ff2997da3a6");
    static final UUID MI_C = UUID.fromString("ebe0ccc1-7a0a-4b0c-8a1a-6ff2997da3a6");

    WebView web;
    FrameLayout root; View splash, offline; ProgressBar bar; TextView offSrv;
    ValueCallback<Uri[]> fileCb;
    long backAt = 0;
    final Handler ui = new Handler(Looper.getMainLooper());
    GeolocationPermissions.Callback geoCb; String geoOrigin;
    BluetoothAdapter bt; BluetoothLeScanner scanner; boolean scanning;
    final Map<String, BluetoothDevice> found = new LinkedHashMap<>();
    final Map<String, String> foundName = new LinkedHashMap<>();
    final Map<String, BluetoothGatt> gatts = new LinkedHashMap<>();
    long apkDl = -1; BroadcastReceiver dlRecv;
    TextToSpeech tts; boolean ttsOk = false; static final int REQ_NOTI = 14; String pendingTrack = null;

    static UUID uuid16(int v){return UUID.fromString(String.format("0000%04x-0000-1000-8000-00805f9b34fb", v));}

    // 서버 페이지에 넣는 보완 코드: 인쇄·CSV 저장을 앱으로 넘긴다
    static final String INJECT = "(function(){if(window.__gwApp||!window.AndroidBLE)return;window.__gwApp=1;var A=window.AndroidBLE;"
        + "window.print=function(){var c=[].slice.call(document.body.classList).filter(function(x){return/^printing/.test(x)});"
        + "var k=setInterval(function(){c.forEach(function(x){document.body.classList.add(x)})},100);"
        + "window.__printDone=function(){clearInterval(k);c.forEach(function(x){document.body.classList.remove(x)});window.__printDone=null};"
        + "A.print(document.title||'먹거리 이음 서류')};"
        + "function save(a){var h=a.href||'',n=a.getAttribute('download')||'download';fetch(h).then(function(r){return r.blob()}).then(function(b){"
        + "var f=new FileReader();f.onload=function(){var s=String(f.result);A.saveFile(n,b.type||'application/octet-stream',s.slice(s.indexOf(',')+1))};f.readAsDataURL(b)})"
        + ".catch(function(e){alert('파일을 저장하지 못했습니다: '+e.message)})}"
        + "var oc=HTMLAnchorElement.prototype.click;HTMLAnchorElement.prototype.click=function(){if(this.hasAttribute('download')&&/^(blob|data):/.test(this.href||'')){save(this);return}return oc.apply(this,arguments)};"
        + "document.addEventListener('click',function(e){var a=e.target&&e.target.closest&&e.target.closest('a[download]');if(a&&/^(blob|data):/.test(a.href||'')){e.preventDefault();save(a)}},true);"
        + "})();";

    @SuppressLint("SetJavaScriptEnabled")
    @Override protected void onCreate(Bundle b){
        super.onCreate(b);
        prefs = getSharedPreferences("gw", MODE_PRIVATE);
        tts = new TextToSpeech(this, st -> {ttsOk = st == TextToSpeech.SUCCESS;if (ttsOk) tts.setLanguage(Locale.KOREAN);});
        String sv = normalizeServer(prefs.getString("server", DEF_SERVER));server = sv == null ? DEF_SERVER : sv;
        web = new WebView(this);
        web.setBackgroundColor(Color.WHITE);
        root = new FrameLayout(this);
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        // 상단 로딩 막대
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);bar.setVisibility(View.GONE);
        root.addView(bar, new FrameLayout.LayoutParams(-1, dp(4), Gravity.TOP));
        // 시작 화면
        LinearLayout sp = new LinearLayout(this);sp.setOrientation(LinearLayout.VERTICAL);sp.setGravity(Gravity.CENTER);sp.setBackgroundColor(Color.parseColor("#12283F"));
        ImageView ic = new ImageView(this);ic.setImageResource(R.mipmap.ic_launcher);sp.addView(ic, new LinearLayout.LayoutParams(dp(96), dp(96)));
        TextView t1 = new TextView(this);t1.setText("강원 먹거리 이음");t1.setTextColor(Color.WHITE);t1.setTextSize(24);t1.setPadding(0, dp(16), 0, dp(4));t1.setGravity(Gravity.CENTER);sp.addView(t1);
        TextView t2 = new TextView(this);t2.setText("홍천 학교급식 배송 시스템");t2.setTextColor(Color.parseColor("#BFD0DC"));t2.setTextSize(16);t2.setGravity(Gravity.CENTER);sp.addView(t2);
        splash = sp;root.addView(sp, new FrameLayout.LayoutParams(-1, -1));
        // 연결 실패 화면
        LinearLayout off = new LinearLayout(this);off.setOrientation(LinearLayout.VERTICAL);off.setGravity(Gravity.CENTER);off.setBackgroundColor(Color.WHITE);off.setPadding(dp(32), 0, dp(32), 0);
        TextView o1 = new TextView(this);o1.setText("서버에 연결할 수 없습니다");o1.setTextSize(22);o1.setTextColor(Color.parseColor("#12283F"));o1.setGravity(Gravity.CENTER);off.addView(o1);
        TextView o2 = new TextView(this);o2.setText("데이터 또는 와이파이 연결을 확인한 뒤 다시 시도하세요. 센터 전산실 서버를 쓰는 경우 센터 와이파이(내부망)에 연결되어 있어야 합니다.");o2.setTextSize(16);o2.setTextColor(Color.parseColor("#33404C"));o2.setGravity(Gravity.CENTER);o2.setPadding(0, dp(10), 0, dp(8));off.addView(o2);
        offSrv = new TextView(this);offSrv.setTextSize(14);offSrv.setTextColor(Color.parseColor("#5B6B78"));offSrv.setGravity(Gravity.CENTER);offSrv.setPadding(0, 0, 0, dp(20));off.addView(offSrv);
        Button rb = new Button(this);rb.setText("다시 시도");rb.setTextSize(18);rb.setOnClickListener(v -> {offline.setVisibility(View.GONE);web.loadUrl(home());});off.addView(rb);
        Button sb = new Button(this);sb.setText("서버 주소 설정");sb.setTextSize(16);sb.setOnClickListener(v -> openSettings());off.addView(sb);
        off.setVisibility(View.GONE);offline = off;root.addView(off, new FrameLayout.LayoutParams(-1, -1));
        // 시작 화면을 길게 누르면 서버 주소 설정 (로그인 전에 서버를 바꿔야 할 때)
        sp.setOnLongClickListener(v -> {openSettings();return true;});
        setContentView(root);
        CookieManager.getInstance().setAcceptCookie(true);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setGeolocationEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(true);
        // 보안: 기기 파일·콘텐츠 접근 차단, http 혼합 콘텐츠 차단
        s.setAllowFileAccess(false);s.setAllowContentAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        // GwFoodDriver: 기존 웹 화면이 앱을 알아보는 표시 (호환 유지) · GwFoodApp: 통합 앱
        s.setUserAgentString(s.getUserAgentString() + " GwFoodDriver/" + APP_VER + " GwFoodApp/" + APP_VER);
        // 글씨 크기: 기본 115%, 화면에서 조절한 값이 있으면 그 값
        s.setTextZoom(prefs.getInt("zoom", 115));
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(false);
        s.setSupportZoom(true);s.setBuiltInZoomControls(true);s.setDisplayZoomControls(false);
        web.addJavascriptInterface(new Bridge(), "AndroidBLE");
        web.setWebViewClient(new WebViewClient(){
            @Override public void onPageStarted(WebView v, String url, android.graphics.Bitmap f){curOrigin = originOf(url);}
            @Override public void onPageFinished(WebView v, String url){
                curOrigin = originOf(url);
                if (trusted()){v.evaluateJavascript(INJECT, null);CookieManager.getInstance().flush();if (!url.contains("/login")) checkUpdate(false);}
                if (splash.getVisibility() == View.VISIBLE) ui.postDelayed(() -> splash.setVisibility(View.GONE), 400);
            }
            @Override public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e){
                if (r.isForMainFrame()){offSrv.setText("서버: " + shownServer());offline.setVisibility(View.VISIBLE);splash.setVisibility(View.GONE);}
            }
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r){
                Uri u = r.getUrl();
                if (server.equals(originOf(u.toString()))) return false;
                // 카카오맵 등 바깥 링크는 휴대폰 브라우저·지도 앱으로 (안전한 주소 형식만)
                openExternal(u);
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient(){
            @Override public void onProgressChanged(WebView v, int p){bar.setProgress(p);bar.setVisibility(p < 100 ? View.VISIBLE : View.GONE);}
            // 검수 사진 등 파일 첨부
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params){
                if (fileCb != null) fileCb.onReceiveValue(null);fileCb = cb;
                try{startActivityForResult(params.createIntent(), REQ_FILE);}catch(Exception e){fileCb = null;return false;}
                return true;
            }
            @Override public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb){
                if (!server.equals(originOf(origin))){cb.invoke(origin, false, false);return;}
                if (hasLoc()){cb.invoke(origin, true, false);return;}
                geoCb = cb;geoOrigin = origin;
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOC);
            }
        });
        // 서버에서 내려받는 파일(새 버전 앱 등)은 로그인 쿠키를 붙여 휴대폰 다운로드 폴더로
        web.setDownloadListener((url, ua, cd, mime, len) -> {
            if (!server.equals(originOf(url))){openExternal(Uri.parse(url));return;}
            download(url, URLUtil.guessFileName(url, cd, mime), mime);
        });
        if (b != null && server.equals(prefs.getString("lastServer", ""))) web.restoreState(b); else web.loadUrl(home());
        prefs.edit().putString("lastServer", server).apply();
    }

    String shownServer(){return server.replace("xn--kj0b080b.shop", "급식.shop");}

    // ── 서버 주소 설정 ──
    void openSettings(){
        ui.post(() -> {
            final EditText et = new EditText(this);et.setSingleLine();et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            et.setText(shownServer());et.setSelectAllOnFocus(true);
            LinearLayout box = new LinearLayout(this);box.setPadding(dp(20), dp(8), dp(20), 0);box.addView(et, new LinearLayout.LayoutParams(-1, -2));
            new AlertDialog.Builder(this).setTitle("서버 주소")
                .setMessage("기본은 급식.shop 입니다.\n센터 전산실 서버로 옮긴 경우 그 주소를 넣으세요.\n예) https://food.hongcheon.go.kr 또는 192.168.0.10:8080\n(http 주소는 센터 내부망 주소만 쓸 수 있습니다)")
                .setView(box)
                .setPositiveButton("저장", (d, w) -> {
                    String o = normalizeServer(et.getText().toString());
                    if (o == null){Toast.makeText(this, "주소 형식이 맞지 않습니다. 인터넷 주소는 https 로 시작해야 합니다.", Toast.LENGTH_LONG).show();return;}
                    saveServer(o);
                })
                .setNeutralButton("기본값(급식.shop)", (d, w) -> saveServer(DEF_SERVER))
                .setNegativeButton("취소", null).show();
        });
    }
    void saveServer(String o){
        boolean changed = !o.equals(server);
        server = o;prefs.edit().putString("server", o).putString("lastServer", o).apply();
        offline.setVisibility(View.GONE);web.clearHistory();web.loadUrl(home());
        Toast.makeText(this, (changed ? "서버를 바꿨습니다: " : "서버: ") + shownServer(), Toast.LENGTH_SHORT).show();
    }

    // ── 인쇄 (서류 출력 → 프린터 또는 PDF 저장) ──
    void doPrint(String title){
        PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);if (pm == null) return;
        final PrintDocumentAdapter a = web.createPrintDocumentAdapter(title);
        PrintDocumentAdapter w = new PrintDocumentAdapter(){
            @Override public void onStart(){a.onStart();}
            @Override public void onLayout(PrintAttributes o, PrintAttributes n, CancellationSignal c, LayoutResultCallback cb, Bundle x){a.onLayout(o, n, c, cb, x);}
            @Override public void onWrite(PageRange[] p, ParcelFileDescriptor d, CancellationSignal c, WriteResultCallback cb){a.onWrite(p, d, c, cb);}
            @Override public void onFinish(){a.onFinish();web.evaluateJavascript("window.__printDone&&window.__printDone()", null);}
        };
        String job = title.replaceAll("[\\\\/:*?\"<>|]", " ").trim();if (job.isEmpty()) job = "먹거리 이음 서류";
        pm.print(job, w, new PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).build());
    }

    // ── 화면에서 만든 파일(CSV 등) 저장: 다운로드/먹거리이음 폴더 ──
    void saveFile(String name, String mime, String b64){
        String fn = name.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_").trim();if (fn.isEmpty()) fn = "download";
        if (fn.length() > 120) fn = fn.substring(fn.length() - 120);
        if (mime == null || mime.isEmpty()) mime = "application/octet-stream";
        mime = mime.split(";")[0].trim();
        try{
            byte[] data = Base64.decode(b64, Base64.DEFAULT);
            Uri uri;
            if (Build.VERSION.SDK_INT >= 29){
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, fn);cv.put(MediaStore.Downloads.MIME_TYPE, mime);
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/먹거리이음");
                uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) throw new Exception("저장 위치를 만들지 못했습니다");
                try (OutputStream os = getContentResolver().openOutputStream(uri)){os.write(data);}
            } else {
                File dir = new File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "먹거리이음");dir.mkdirs();
                File f = new File(dir, fn);try (FileOutputStream os = new FileOutputStream(f)){os.write(data);}
                Toast.makeText(this, "저장했습니다: " + f.getAbsolutePath(), Toast.LENGTH_LONG).show();
                return;
            }
            final Uri u = uri;final String m = mime;final String shown = fn;
            new AlertDialog.Builder(this).setTitle("파일을 저장했습니다")
                .setMessage("다운로드 › 먹거리이음 폴더\n" + shown)
                .setPositiveButton("열기", (d, w) -> {
                    try{Intent i = new Intent(Intent.ACTION_VIEW);i.setDataAndType(u, m);i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);startActivity(Intent.createChooser(i, "열 앱 선택"));}
                    catch(Exception e){Toast.makeText(this, "이 파일을 열 수 있는 앱이 없습니다.", Toast.LENGTH_LONG).show();}
                })
                .setNeutralButton("보내기", (d, w) -> {
                    try{Intent i = new Intent(Intent.ACTION_SEND);i.setType(m);i.putExtra(Intent.EXTRA_STREAM, u);i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);startActivity(Intent.createChooser(i, "보내기"));}catch(Exception e){}
                })
                .setNegativeButton("닫기", null).show();
        }catch(Exception e){Toast.makeText(this, "파일을 저장하지 못했습니다: " + e.getMessage(), Toast.LENGTH_LONG).show();}
    }

    // ── 서버 파일 내려받기 (로그인 쿠키 포함) ──
    void download(String url, String name, String mime){
        try{
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            DownloadManager.Request rq = new DownloadManager.Request(Uri.parse(url));
            String ck = CookieManager.getInstance().getCookie(url);if (ck != null) rq.addRequestHeader("Cookie", ck);
            rq.setTitle(name);rq.setMimeType(mime);
            rq.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            rq.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
            long id = dm.enqueue(rq);
            if (name.endsWith(".apk")){apkDl = id;watchApk();}
            Toast.makeText(this, "내려받는 중: " + name, Toast.LENGTH_SHORT).show();
        }catch(Exception e){Toast.makeText(this, "내려받지 못했습니다: " + e.getMessage(), Toast.LENGTH_LONG).show();}
    }
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    void watchApk(){
        if (dlRecv != null) return;
        dlRecv = new BroadcastReceiver(){
            @Override public void onReceive(Context c, Intent i){
                long id = i.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);if (id != apkDl) return;
                DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);Uri u = dm.getUriForDownloadedFile(id);
                if (u == null){Toast.makeText(MainActivity.this, "새 버전을 내려받지 못했습니다. 다시 시도하세요.", Toast.LENGTH_LONG).show();return;}
                try{Intent in = new Intent(Intent.ACTION_VIEW);in.setDataAndType(u, "application/vnd.android.package-archive");in.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);startActivity(in);}
                catch(Exception e){Toast.makeText(MainActivity.this, "다운로드 폴더에서 설치 파일을 눌러 설치하세요.", Toast.LENGTH_LONG).show();}
            }
        };
        IntentFilter f = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(dlRecv, f, Context.RECEIVER_EXPORTED); else registerReceiver(dlRecv, f);
    }

    // ── 새 버전 알림: 서버의 downloads/version.json 빌드 번호가 이 앱보다 크면 ──
    void checkUpdate(boolean force){
        long now = System.currentTimeMillis();
        if (!force && now - prefs.getLong("updChk", 0) < 6 * 3600_000L) return;
        prefs.edit().putLong("updChk", now).apply();
        final String base = server;final String ck = CookieManager.getInstance().getCookie(base);
        new Thread(() -> {
            try{
                HttpURLConnection c = (HttpURLConnection) new URL(base + "/downloads/version.json").openConnection();
                c.setConnectTimeout(8000);c.setReadTimeout(8000);c.setUseCaches(false);if (ck != null) c.setRequestProperty("Cookie", ck);
                if (c.getResponseCode() != 200){if (force) ui.post(() -> Toast.makeText(this, "버전 정보를 받을 수 없습니다 (" + safeCode(c) + ")", Toast.LENGTH_SHORT).show());return;}
                InputStream is = c.getInputStream();ByteArrayOutputStream bo = new ByteArrayOutputStream();byte[] buf = new byte[4096];int n;while ((n = is.read(buf)) > 0 && bo.size() < 65536) bo.write(buf, 0, n);
                final int build = new JSONObject(bo.toString("UTF-8")).optInt("build", 0);final int mine = myVersionCode();
                ui.post(() -> {
                    if (build > mine) new AlertDialog.Builder(this).setTitle("새 버전이 있습니다")
                        .setMessage("지금 빌드 " + mine + " → 새 빌드 " + build + "\n내려받은 뒤 설치 화면에서 '업데이트'를 누르세요.")
                        .setPositiveButton("내려받기", (d, w) -> download(base + "/downloads/gwfood-driver.apk", "gwfood-app-" + build + ".apk", "application/vnd.android.package-archive"))
                        .setNegativeButton("나중에", null).show();
                    else if (force) Toast.makeText(this, "최신 버전입니다 (빌드 " + mine + ")", Toast.LENGTH_SHORT).show();
                });
            }catch(Exception e){if (force) ui.post(() -> Toast.makeText(this, "버전 확인 실패: " + e.getMessage(), Toast.LENGTH_SHORT).show());}
        }).start();
    }
    static int safeCode(HttpURLConnection c){try{return c.getResponseCode();}catch(Exception e){return 0;}}
    int myVersionCode(){try{android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);return Build.VERSION.SDK_INT >= 28 ? (int) pi.getLongVersionCode() : pi.versionCode;}catch(Exception e){return 0;}}

    @Override protected void onSaveInstanceState(Bundle o){super.onSaveInstanceState(o);web.saveState(o);}
    @Override protected void onPause(){super.onPause();CookieManager.getInstance().flush();}
    @Override public void onBackPressed(){
        if (offline.getVisibility() == View.VISIBLE){super.onBackPressed();return;}
        if (web.canGoBack()){web.goBack();return;}
        long now = System.currentTimeMillis();
        if (now - backAt < 2000){super.onBackPressed();return;}
        backAt = now;Toast.makeText(this, "한 번 더 누르면 앱을 닫습니다", Toast.LENGTH_SHORT).show();
    }
    @Override protected void onActivityResult(int req, int res, Intent data){
        super.onActivityResult(req, res, data);
        if (req == REQ_FILE && fileCb != null){fileCb.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data));fileCb = null;}
    }
    int dp(int v){return Math.round(v * getResources().getDisplayMetrics().density);}
    @Override protected void onDestroy(){
        for (BluetoothGatt g : gatts.values()) try{g.close();}catch(SecurityException e){}
        if (dlRecv != null) try{unregisterReceiver(dlRecv);}catch(Exception e){}
        try{tts.shutdown();}catch(Exception e){}
        super.onDestroy();
    }

    boolean hasLoc(){return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;}
    boolean hasBt(){
        if (Build.VERSION.SDK_INT >= 31) return checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        return hasLoc();
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r){
        boolean ok = r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED;
        if (code == REQ_LOC && geoCb != null){geoCb.invoke(geoOrigin, ok, false);geoCb = null;}
        if (code == REQ_NOTI && pendingTrack != null){String c = pendingTrack;pendingTrack = null;startTrack(c);}
        if (code == REQ_BT){if (ok) startScan(); else emit("{\"type\":\"error\",\"msg\":\"블루투스 권한이 거부되었습니다. 설정에서 허용해 주세요.\"}");}
    }

    // ── 웹 화면으로 이벤트 전달 ──
    void emit(String json){ui.post(() -> web.evaluateJavascript("window.__ble&&window.__ble(" + JSONObject.quote(json) + ")", null));}

    // ── 운행 중 위치 보고 서비스 ──
    void startTrack(String cfg){
        if (!hasLoc()){Toast.makeText(this, "위치 권한을 허용해야 운행 중 위치를 보낼 수 있습니다.", Toast.LENGTH_LONG).show();return;}
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !prefs.getBoolean("notiAsked", false)){
            prefs.edit().putBoolean("notiAsked", true).apply();pendingTrack = cfg;requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTI);return;
        }
        Intent i = new Intent(this, TrackService.class).setAction(TrackService.ACT_START).putExtra("cfg", cfg);
        try{if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);}catch(Exception e){}
    }
    void updateTrack(String cfg){
        if (!TrackService.running) return;
        try{startService(new Intent(this, TrackService.class).setAction(TrackService.ACT_UPDATE).putExtra("cfg", cfg));}catch(Exception e){}
    }
    void stopTrack(){if (TrackService.running) try{startService(new Intent(this, TrackService.class).setAction(TrackService.ACT_STOP));}catch(Exception e){}}

    // ── 내비 앱으로 길 안내 (T맵·카카오맵·네이버지도) — 없으면 플레이 스토어 ──
    void navigate(String app, String name, double lat, double lng){
        String nm = Uri.encode(name == null ? "목적지" : name);String uri, pkg;
        if ("kakao".equals(app)){uri = "kakaomap://route?ep=" + lat + "," + lng + "&by=CAR";pkg = "net.daum.android.map";}
        else if ("naver".equals(app)){uri = "nmap://navigation?dlat=" + lat + "&dlng=" + lng + "&dname=" + nm + "&appname=kr.metaict.gwfood";pkg = "com.nhn.android.nmap";}
        else {uri = "tmap://route?goalname=" + nm + "&goalx=" + lng + "&goaly=" + lat;pkg = "com.skt.tmap.ku";}
        try{Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(uri));i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);startActivity(i);}
        catch(Exception e){
            Toast.makeText(this, "길 안내 앱이 설치되어 있지 않습니다. 설치 화면으로 이동합니다.", Toast.LENGTH_LONG).show();
            try{startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + pkg)));}catch(Exception x){openExternal(Uri.parse("https://play.google.com/store/apps/details?id=" + pkg));}
        }
    }

    // 이름은 예전 기사 앱과 같이 AndroidBLE (웹 화면 호환)
    class Bridge {
        @JavascriptInterface public boolean available(){
            BluetoothManager m = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
            return m != null && m.getAdapter() != null;
        }
        @JavascriptInterface public void pick(){if (!trusted()) return;ui.post(MainActivity.this::beginPick);}
        @JavascriptInterface public void disconnect(String id){ui.post(() -> {BluetoothGatt g = gatts.remove(id);if (g != null) try{g.disconnect();g.close();}catch(SecurityException e){}});}
        @JavascriptInterface public String version(){return APP_VER;}
        @JavascriptInterface public int versionCode(){return myVersionCode();}
        @JavascriptInterface public String server(){return shownServer();}
        // 운행 중에는 화면이 꺼지지 않게
        @JavascriptInterface public void keepScreenOn(boolean on){ui.post(() -> {if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);});}
        @JavascriptInterface public void openUrl(String url){if (!trusted()) return;ui.post(() -> openExternal(Uri.parse(url)));}
        @JavascriptInterface public void reload(){ui.post(() -> web.reload());}
        @JavascriptInterface public void openSettings(){MainActivity.this.openSettings();}
        @JavascriptInterface public boolean hasNav(){return true;}
        @JavascriptInterface public void navigate(String app, String name, double lat, double lng){if (!trusted()) return;ui.post(() -> MainActivity.this.navigate(app, name, lat, lng));}
        @JavascriptInterface public void speak(String t){if (!trusted() || t == null || !ttsOk) return;tts.speak(t.length() > 300 ? t.substring(0, 300) : t, TextToSpeech.QUEUE_FLUSH, null, "gw");}
        @JavascriptInterface public void trackStart(String cfg){if (!trusted() || cfg == null || cfg.length() > 100000) return;ui.post(() -> startTrack(cfg));}
        @JavascriptInterface public void trackUpdate(String cfg){if (!trusted() || cfg == null || cfg.length() > 100000) return;ui.post(() -> updateTrack(cfg));}
        @JavascriptInterface public void trackStop(){ui.post(MainActivity.this::stopTrack);}
        @JavascriptInterface public boolean tracking(){return TrackService.running;}
        @JavascriptInterface public void checkUpdate(){if (!trusted()) return;ui.post(() -> MainActivity.this.checkUpdate(true));}
        @JavascriptInterface public void print(String title){if (!trusted()) return;ui.post(() -> doPrint(title == null ? "" : title));}
        @JavascriptInterface public void saveFile(String name, String mime, String b64){
            if (!trusted() || b64 == null || b64.length() > 40_000_000) return;
            ui.post(() -> MainActivity.this.saveFile(name == null ? "download" : name, mime, b64));
        }
        @JavascriptInterface public int getTextZoom(){return web.getSettings().getTextZoom();}
        @JavascriptInterface public void setTextZoom(int z){
            final int v = Math.max(80, Math.min(200, z));
            prefs.edit().putInt("zoom", v).apply();
            ui.post(() -> web.getSettings().setTextZoom(v));
        }
    }

    void beginPick(){
        BluetoothManager m = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        bt = m == null ? null : m.getAdapter();
        if (bt == null){emit("{\"type\":\"error\",\"msg\":\"이 휴대폰은 블루투스를 지원하지 않습니다.\"}");return;}
        if (!bt.isEnabled()){emit("{\"type\":\"error\",\"msg\":\"블루투스를 켜 주세요.\"}");return;}
        if (!hasBt()){
            if (Build.VERSION.SDK_INT >= 31) requestPermissions(new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT}, REQ_BT);
            else requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_BT);
            return;
        }
        startScan();
    }

    final ScanCallback scanCb = new ScanCallback(){
        @Override public void onScanResult(int type, ScanResult r){
            BluetoothDevice d = r.getDevice();ScanRecord rec = r.getScanRecord();
            String name = rec != null && rec.getDeviceName() != null ? rec.getDeviceName() : "";
            boolean ess = false;
            if (rec != null && rec.getServiceUuids() != null) for (ParcelUuid pu : rec.getServiceUuids()) if (pu.getUuid().equals(ESS)) ess = true;
            if (rec != null && rec.getServiceData() != null && rec.getServiceData().containsKey(new ParcelUuid(ESS))) ess = true;
            boolean named = name.startsWith("LYWSD") || name.startsWith("ATC_") || name.startsWith("MJ_HT") || name.startsWith("TH") || name.toLowerCase().contains("thermo") || name.toLowerCase().contains("hygro");
            if (!ess && !named) return;
            String id = d.getAddress();
            if (!found.containsKey(id)){found.put(id, d);foundName.put(id, (name.isEmpty() ? "온습도계" : name) + "  (" + id + ", " + r.getRssi() + "dBm)");}
        }
    };

    @SuppressLint("MissingPermission")
    void startScan(){
        try{
            scanner = bt.getBluetoothLeScanner();if (scanner == null){emit("{\"type\":\"error\",\"msg\":\"블루투스 검색을 시작할 수 없습니다.\"}");return;}
            found.clear();foundName.clear();scanning = true;
            scanner.startScan(scanCb);
            emit("{\"type\":\"scanning\"}");
            ui.postDelayed(this::stopScanAndChoose, 6000);
        }catch(SecurityException e){emit("{\"type\":\"error\",\"msg\":\"블루투스 권한이 필요합니다.\"}");}
    }

    @SuppressLint("MissingPermission")
    void stopScanAndChoose(){
        if (scanning){try{scanner.stopScan(scanCb);}catch(SecurityException e){}scanning = false;}
        if (found.isEmpty()){emit("{\"type\":\"error\",\"msg\":\"주변에서 블루투스 온습도계를 찾지 못했습니다. 센서를 가까이 두고 다시 시도하세요.\"}");return;}
        final List<String> ids = new ArrayList<>(found.keySet());
        String[] labels = new String[ids.size()];for (int i = 0; i < ids.size(); i++) labels[i] = foundName.get(ids.get(i));
        new AlertDialog.Builder(this).setTitle("연결할 온습도계 선택").setItems(labels, (dlg, which) -> connect(found.get(ids.get(which))))
            .setNegativeButton("취소", null).show();
    }

    @SuppressLint("MissingPermission")
    void connect(BluetoothDevice d){
        final String id = d.getAddress();final String name = d.getName() != null ? d.getName() : "온습도계";
        emit(json("connecting", id, name));
        BluetoothGatt g = d.connectGatt(this, false, new BluetoothGattCallback(){
            final List<BluetoothGattCharacteristic> pending = new ArrayList<>();
            Double lastT = null; Integer lastH = null; Integer batt = null;

            @Override public void onConnectionStateChange(BluetoothGatt gatt, int status, int state){
                try{
                    if (state == BluetoothProfile.STATE_CONNECTED){emit(json("connected", id, name));gatt.discoverServices();}
                    else if (state == BluetoothProfile.STATE_DISCONNECTED){emit(json("disconnected", id, name));gatt.close();gatts.remove(id);}
                }catch(SecurityException e){}
            }
            @Override public void onServicesDiscovered(BluetoothGatt gatt, int status){
                BluetoothGattService ess = gatt.getService(ESS), mi = gatt.getService(MI_S), bat = gatt.getService(BAT_S);
                if (ess != null){addIf(ess.getCharacteristic(TEMP));addIf(ess.getCharacteristic(HUM));}
                if (mi != null) addIf(mi.getCharacteristic(MI_C));
                if (bat != null) addIf(bat.getCharacteristic(BAT_C));
                if (pending.isEmpty()){emit("{\"type\":\"error\",\"msg\":\"온습도 값을 읽을 수 없는 기기입니다.\"}");return;}
                next(gatt);
            }
            void addIf(BluetoothGattCharacteristic c){if (c != null) pending.add(c);}
            // 한 번에 하나씩: 읽기 → 알림 켜기
            @SuppressLint("MissingPermission")
            void next(BluetoothGatt gatt){
                if (pending.isEmpty()) return;
                BluetoothGattCharacteristic c = pending.remove(0);
                try{
                    if ((c.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0){
                        gatt.setCharacteristicNotification(c, true);
                        BluetoothGattDescriptor dsc = c.getDescriptor(CCCD);
                        if (dsc != null){dsc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);gatt.writeDescriptor(dsc);return;}
                    }
                    if ((c.getProperties() & BluetoothGattCharacteristic.PROPERTY_READ) != 0){gatt.readCharacteristic(c);return;}
                }catch(SecurityException e){}
                next(gatt);
            }
            @Override public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor d, int status){
                BluetoothGattCharacteristic c = d.getCharacteristic();
                try{if ((c.getProperties() & BluetoothGattCharacteristic.PROPERTY_READ) != 0){gatt.readCharacteristic(c);return;}}catch(SecurityException e){}
                next(gatt);
            }
            @Override public void onCharacteristicRead(BluetoothGatt gatt, BluetoothGattCharacteristic c, int status){handle(c, c.getValue());next(gatt);}
            @Override public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic c){handle(c, c.getValue());}

            void handle(BluetoothGattCharacteristic c, byte[] v){
                if (v == null || v.length == 0) return;
                UUID u = c.getUuid();
                if (u.equals(TEMP) && v.length >= 2) lastT = (short) ((v[0] & 0xff) | (v[1] << 8)) / 100.0;
                else if (u.equals(HUM) && v.length >= 2) lastH = (int) Math.round(((v[0] & 0xff) | ((v[1] & 0xff) << 8)) / 100.0);
                else if (u.equals(MI_C) && v.length >= 3){lastT = (short) ((v[0] & 0xff) | (v[1] << 8)) / 100.0;lastH = v[2] & 0xff;}
                else if (u.equals(BAT_C)) batt = v[0] & 0xff;
                else return;
                try{
                    JSONObject o = new JSONObject();o.put("type", "data");o.put("id", id);o.put("name", name);
                    if (lastT != null) o.put("t", lastT);if (lastH != null) o.put("h", lastH);if (batt != null) o.put("batt", batt);
                    emit(o.toString());
                }catch(Exception e){}
            }
        });
        gatts.put(id, g);
    }

    static String json(String type, String id, String name){
        try{JSONObject o = new JSONObject();o.put("type", type);o.put("id", id);o.put("name", name);return o.toString();}catch(Exception e){return "{}";}
    }
}
