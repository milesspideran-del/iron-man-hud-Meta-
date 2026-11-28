package com.jarvis.questlauncher;

import android.media.MediaPlayer;
import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.webkit.JavascriptInterface;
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
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity implements RecognitionListener {
    private WebView webView;
    private TextToSpeech tts;
    private Model model;
    private SpeechService speechService;
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        MediaPlayer bootPlayer = MediaPlayer.create(this, R.raw.jarvis_boot);
        if (bootPlayer != null) {
            bootPlayer.setOnCompletionListener(player -> player.release());
            bootPlayer.start();
        }

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 100);
        }

        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                tts.setLanguage(Locale.US);
            }
        });

        webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);

        webView.setWebViewClient(new WebViewClient());
        webView.addJavascriptInterface(new QuestBridge(), "QuestBridge");
        webView.loadUrl("file:///android_asset/jarvis-launcher.html");
        setContentView(webView);

        StorageService.unpack(this, "model-en-us", "model",
            unpackedModel -> {
                this.model = unpackedModel;
                runOnUiThread(() -> webView.evaluateJavascript("document.getElementById('status').textContent='J.A.R.V.I.S. Voice Ready'", null));
            },
            exception -> runOnUiThread(() -> webView.evaluateJavascript("document.getElementById('status').textContent='Voice model load error'", null))
        );
    }

    @Override
    public void onPartialResult(String hypothesis) {
        try {
            String partial = new JSONObject(hypothesis).optString("partial", "").trim();
            if (!partial.isEmpty()) {
                String safe = partial.replace("'", "\\'");
                runOnUiThread(() -> webView.evaluateJavascript("document.getElementById('status').textContent='Hearing: " + safe + "...'", null));
            }
        } catch (Exception ignored) {}
    }

    @Override
    public void onResult(String hypothesis) {
        try {
            String text = new JSONObject(hypothesis).optString("text", "").trim();
            if (!text.isEmpty()) {
                if (speechService != null) {
                    speechService.stop();
                    speechService = null;
                }
                String safe = text.replace("'", "\\'");
                runOnUiThread(() -> webView.evaluateJavascript("handleVoiceCommand('" + safe + "')", null));
            }
        } catch (Exception ignored) {}
    }

    @Override
    public void onFinalResult(String hypothesis) {
        onResult(hypothesis);
    }

    @Override
    public void onError(Exception e) {
        runOnUiThread(() -> webView.evaluateJavascript("document.getElementById('status').textContent='Mic error - check permissions'", null));
    }

    @Override
    public void onTimeout() {
        if (speechService != null) {
            speechService.stop();
            speechService = null;
        }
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
                if (model == null) {
                    webView.evaluateJavascript("document.getElementById('status').textContent='Loading voice engine...'", null);
                    return;
                }
                try {
                    if (speechService != null) {
                        speechService.stop();
                        speechService = null;
                    }

                    JSONArray vocab = new JSONArray();
                    vocab.put("open");
                    vocab.put("launch");
                    vocab.put("start");
                    vocab.put("jarvis");
                    vocab.put("lightning");
                    vocab.put("browser");
                    vocab.put("youtube");
                    vocab.put("discord");
                    vocab.put("spotify");
                    vocab.put("settings");
                    vocab.put("files");

                    PackageManager pm = getPackageManager();
                    for (ApplicationInfo app : pm.getInstalledApplications(PackageManager.GET_META_DATA)) {
                        if (pm.getLaunchIntentForPackage(app.packageName) != null) {
                            String clean = pm.getApplicationLabel(app).toString()
                                .toLowerCase().replaceAll("[^a-z0-9 ]", " ").trim();
                            if (!clean.isEmpty()) vocab.put(clean);
                        }
                    }
                    vocab.put("[unk]");

                    Recognizer rec = new Recognizer(model, 16000.0f, vocab.toString());
                    speechService = new SpeechService(rec, 16000.0f);
                    speechService.startListening(MainActivity.this);
                    webView.evaluateJavascript("document.getElementById('status').textContent='Listening... Speak now'", null);
                } catch (Exception e) {
                    webView.evaluateJavascript("document.getElementById('status').textContent='Allow Mic in Quest Settings'", null);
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
