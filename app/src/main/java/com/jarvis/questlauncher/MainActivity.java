package com.jarvis.questlauncher;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import org.json.JSONArray;
import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;
import org.vosk.android.RecognitionListener;
import org.vosk.android.SpeechService;
import org.vosk.android.StorageService;
import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity implements RecognitionListener {
    private static final int PERMISSION_REQUEST_CODE = 100;

    private WebView webView;
    private TextToSpeech tts;
    private Model model;
    private SpeechService speechService;
    private MediaPlayer voicePlayer;
    private boolean isListening = false;
    private boolean pageLoaded = false;
    private boolean pendingWakeTrigger = false;
    private boolean wakeServiceStarted = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        MediaPlayer bootPlayer = MediaPlayer.create(this, R.raw.jarvis_boot);
        if (bootPlayer != null) {
            bootPlayer.setOnCompletionListener(MediaPlayer::release);
            bootPlayer.start();
        }

        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                int res = tts.setLanguage(Locale.UK);
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(Locale.US);
                }
                tts.setPitch(0.92f);
                tts.setSpeechRate(1.0f);
            }
        });

        webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                pageLoaded = true;
                if (wakeServiceStarted) {
                    updateWakeStatusOnHud();
                } else if (model != null) {
                    webView.evaluateJavascript("var el=document.getElementById('status'); if(el) el.textContent='J.A.R.V.I.S. Voice Ready';", null);
                }
                if (pendingWakeTrigger && model != null) {
                    pendingWakeTrigger = false;
                    triggerJsWake();
                }
            }
        });
        webView.setWebChromeClient(new WebChromeClient());

        QuestBridge bridge = new QuestBridge();
        webView.addJavascriptInterface(bridge, "QuestBridge");
        webView.addJavascriptInterface(bridge, "Android");
        webView.loadUrl("file:///android_asset/jarvis-launcher.html");
        setContentView(webView);

        StorageService.unpack(this, "model-en-us", "model",
            unpackedModel -> {
                this.model = unpackedModel;
                runOnUiThread(() -> {
                    if (wakeServiceStarted) {
                        updateWakeStatusOnHud();
                    } else {
                        webView.evaluateJavascript("var el=document.getElementById('status'); if(el) el.textContent='J.A.R.V.I.S. Voice Ready';", null);
                    }
                    if (pendingWakeTrigger && pageLoaded) {
                        pendingWakeTrigger = false;
                        triggerJsWake();
                    }
                });
            },
            exception -> runOnUiThread(() -> webView.evaluateJavascript("var el=document.getElementById('status'); if(el) el.textContent='Voice model load error';", null))
        );

        requestAllRequiredPermissions();
        handleWakeIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleWakeIntent(intent);
    }

    private void handleWakeIntent(Intent intent) {
        if (intent != null && intent.getBooleanExtra(JarvisWakeService.EXTRA_WAKE_TRIGGERED, false)) {
            intent.removeExtra(JarvisWakeService.EXTRA_WAKE_TRIGGERED);
            if (pageLoaded && model != null) {
                triggerJsWake();
            } else {
                pendingWakeTrigger = true;
            }
        }
    }

    private void triggerJsWake() {
        runOnUiThread(() -> webView.evaluateJavascript("if (window.onJarvisWake) { window.onJarvisWake(); }", null));
    }

    private void requestAllRequiredPermissions() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startWakeService();
        }

        List<String> needed = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }

        if (!needed.isEmpty()) {
            requestPermissions(needed.toArray(new String[0]), PERMISSION_REQUEST_CODE);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERMISSION_REQUEST_CODE &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startWakeService();
        }
    }

    private void startWakeService() {
        if (wakeServiceStarted) return;
        wakeServiceStarted = true;
        Intent serviceIntent = new Intent(this, JarvisWakeService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent);
        } else {
            startService(serviceIntent);
        }
        updateWakeStatusOnHud();
    }

    private void updateWakeStatusOnHud() {
        if (!pageLoaded || webView == null) return;
        String msg = (model != null)
            ? "J.A.R.V.I.S. Voice Ready • \"Hey Jarvis\" Active"
            : "Background \"Hey Jarvis\" Listener Active";
        String jsArg = JSONObject.quote(msg);
        runOnUiThread(() -> webView.evaluateJavascript(
            "var el=document.getElementById('status'); if(el) el.textContent=" + jsArg + ";",
            null
        ));
    }

    private void sendWakeServiceAction(String action) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        Intent serviceIntent = new Intent(this, JarvisWakeService.class);
        serviceIntent.setAction(action);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent);
        } else {
            startService(serviceIntent);
        }
    }

    private void stopVoiceService() {
        isListening = false;
        if (speechService != null) {
            try {
                speechService.stop();
                speechService.shutdown();
            } catch (Exception ignored) {}
            speechService = null;
        }
    }

    private void stopVoicePlayer() {
        if (voicePlayer != null) {
            try {
                if (voicePlayer.isPlaying()) voicePlayer.stop();
                voicePlayer.release();
            } catch (Exception ignored) {}
            voicePlayer = null;
        }
    }

    @Override
    public void onPartialResult(String hypothesis) {
        if (!isListening) return;
        try {
            String partial = new JSONObject(hypothesis).optString("partial", "").trim();
            if (!partial.isEmpty()) {
                String jsArg = JSONObject.quote("Hearing: " + partial + "...");
                runOnUiThread(() -> webView.evaluateJavascript("document.getElementById('status').textContent=" + jsArg, null));
            }
        } catch (Exception ignored) {}
    }

    @Override
    public void onResult(String hypothesis) {
        if (!isListening) return;
        try {
            String text = new JSONObject(hypothesis).optString("text", "").trim();
            if (!text.isEmpty()) {
                stopVoiceService();
                String jsArg = JSONObject.quote(text);
                runOnUiThread(() -> webView.evaluateJavascript("handleVoiceCommand(" + jsArg + ")", null));
            }
        } catch (Exception ignored) {}
    }

    @Override
    public void onFinalResult(String hypothesis) {
        if (!isListening) return;
        try {
            String text = new JSONObject(hypothesis).optString("text", "").trim();
            stopVoiceService();
            String jsArg = JSONObject.quote(text);
            runOnUiThread(() -> webView.evaluateJavascript("handleVoiceCommand(" + jsArg + ")", null));
        } catch (Exception ignored) {}
    }

    @Override
    public void onError(Exception e) {
        stopVoiceService();
        runOnUiThread(() -> {
            webView.evaluateJavascript("document.getElementById('status').textContent='Mic error - check permissions'", null);
            webView.evaluateJavascript("if (window.resumeBackgroundWake) { window.resumeBackgroundWake(); }", null);
        });
    }

    @Override
    public void onTimeout() {
        if (!isListening) return;
        stopVoiceService();
        runOnUiThread(() -> webView.evaluateJavascript("handleVoiceCommand('')", null));
    }

    @Override
    protected void onDestroy() {
        stopVoiceService();
        stopVoicePlayer();
        if (tts != null) {
            tts.stop();
            tts.shutdown();
        }
        super.onDestroy();
    }

    public class QuestBridge {
        @JavascriptInterface
        public String getInstalledApps() {
            PackageManager pm = getPackageManager();
            List<ApplicationInfo> apps = pm.getInstalledApplications(PackageManager.GET_META_DATA);
            JSONArray list = new JSONArray();
            for (ApplicationInfo app : apps) {
                if (pm.getLaunchIntentForPackage(app.packageName) != null) {
                    try {
                        JSONObject obj = new JSONObject();
                        obj.put("name", pm.getApplicationLabel(app).toString());
                        obj.put("pkg", app.packageName);
                        list.put(obj);
                    } catch (Exception ignored) {}
                }
            }
            return list.toString();
        }

        @JavascriptInterface
        public void launchApp(String pkg) {
            Intent intent = getPackageManager().getLaunchIntentForPackage(pkg);
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            }
        }

        @JavascriptInterface
        public void listenVoice() {
            runOnUiThread(() -> {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, PERMISSION_REQUEST_CODE);
                    webView.evaluateJavascript("document.getElementById('status').textContent='Please allow Mic permission'", null);
                    return;
                }
                if (model == null) {
                    webView.evaluateJavascript("document.getElementById('status').textContent='Loading voice engine...'", null);
                    return;
                }
                try {
                    sendWakeServiceAction(JarvisWakeService.ACTION_PAUSE_WAKE);
                    stopVoiceService();
                    Recognizer rec = new Recognizer(model, 16000.0f);
                    speechService = new SpeechService(rec, 16000.0f);
                    isListening = true;
                    speechService.startListening(MainActivity.this, 12000);
                    webView.evaluateJavascript("document.getElementById('status').textContent='Listening... Speak now'", null);
                } catch (Exception e) {
                    isListening = false;
                    sendWakeServiceAction(JarvisWakeService.ACTION_RESUME_WAKE);
                    webView.evaluateJavascript("document.getElementById('status').textContent='Allow Mic in Quest Settings'", null);
                }
            });
        }

        @JavascriptInterface
        public void resumeWakeListener() {
            runOnUiThread(() -> sendWakeServiceAction(JarvisWakeService.ACTION_RESUME_WAKE));
        }

        @JavascriptInterface
        public void playAudioBase64(String base64, String ext) {
            runOnUiThread(() -> {
                try {
                    byte[] audioBytes = Base64.decode(base64, Base64.DEFAULT);
                    String safeExt = "mp3".equals(ext) ? "mp3" : "wav";
                    File outFile = new File(getCacheDir(), "jarvis_voice." + safeExt);
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        fos.write(audioBytes);
                    }

                    stopVoicePlayer();
                    voicePlayer = new MediaPlayer();
                    voicePlayer.setDataSource(outFile.getAbsolutePath());
                    voicePlayer.setOnPreparedListener(MediaPlayer::start);
                    voicePlayer.setOnCompletionListener(mp -> stopVoicePlayer());
                    voicePlayer.setOnErrorListener((mp, what, extra) -> {
                        stopVoicePlayer();
                        return true;
                    });
                    voicePlayer.prepareAsync();
                } catch (Exception e) {
                    String errJs = JSONObject.quote("Audio play error: " + e.getMessage());
                    webView.evaluateJavascript("document.getElementById('jarvis-log').innerText=" + errJs, null);
                }
            });
        }

        @JavascriptInterface
        public void speak(String text) {
            if (tts != null) {
                tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis");
            }
        }
    }
}
