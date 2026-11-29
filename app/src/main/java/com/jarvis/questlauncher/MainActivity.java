package com.jarvis.questlauncher;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.MediaPlayer;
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
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity implements RecognitionListener {
    private WebView webView;
    private TextToSpeech tts;
    private Model model;
    private SpeechService speechService;
    private MediaPlayer voicePlayer;
    private boolean isListening = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        MediaPlayer bootPlayer = MediaPlayer.create(this, R.raw.jarvis_boot);
        if (bootPlayer != null) {
            bootPlayer.setOnCompletionListener(MediaPlayer::release);
            bootPlayer.start();
        }

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 100);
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

        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient());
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
        runOnUiThread(() -> webView.evaluateJavascript("document.getElementById('status').textContent='Mic error - check permissions'", null));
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
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 100);
                    webView.evaluateJavascript("document.getElementById('status').textContent='Please allow Mic permission'", null);
                    return;
                }
                if (model == null) {
                    webView.evaluateJavascript("document.getElementById('status').textContent='Loading voice engine...'", null);
                    return;
                }
                try {
                    stopVoiceService();
                    Recognizer rec = new Recognizer(model, 16000.0f);
                    speechService = new SpeechService(rec, 16000.0f);
                    isListening = true;
                    speechService.startListening(MainActivity.this, 12000);
                    webView.evaluateJavascript("document.getElementById('status').textContent='Listening... Speak now'", null);
                } catch (Exception e) {
                    isListening = false;
                    webView.evaluateJavascript("document.getElementById('status').textContent='Allow Mic in Quest Settings'", null);
                }
            });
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
