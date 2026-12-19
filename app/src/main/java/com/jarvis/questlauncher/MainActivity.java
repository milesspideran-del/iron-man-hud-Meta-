package com.jarvis.questlauncher;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int PERMISSION_REQUEST_CODE = 100;
    private static final int SAMPLE_RATE = 16000;
    private static final int MODE_NONE = 0;
    private static final int MODE_WAKE = 1;
    private static final int MODE_COMMAND = 2;

    public static volatile boolean isActivityInForeground = false;

    private WebView webView;
    private TextToSpeech tts;
    private Model model;
    private MediaPlayer voicePlayer;
    private Handler mainHandler;

    private volatile int listenMode = MODE_NONE;
    private volatile boolean captureRunning = false;
    private volatile boolean commandStopRequested = false;
    private Thread captureThread;

    private boolean pageLoaded = false;
    private boolean pendingWakeTrigger = false;
    private boolean wakeReceiverRegistered = false;

    private final BroadcastReceiver wakeBridgeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            if (JarvisWakeService.ACTION_WAKE_DETECTED.equals(intent.getAction())) {
                if (pageLoaded) {
                    triggerJsWake();
                } else {
                    pendingWakeTrigger = true;
                }
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mainHandler = new Handler(Looper.getMainLooper());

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
                if (listenMode == MODE_WAKE) {
                    setHudStatus("J.A.R.V.I.S. Ready • Say \"Hey Jarvis\"");
                } else if (listenMode == MODE_NONE && isActivityInForeground && model != null) {
                    startInAppWakeListener();
                }
                if (pendingWakeTrigger) {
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

        registerWakeBridgeReceiver();
        requestAllRequiredPermissions();

        JarvisWakeService.loadSharedModel(this, new JarvisWakeService.ModelCallback() {
            @Override
            public void onModelReady(Model unpackedModel) {
                model = unpackedModel;
                runOnUiThread(() -> {
                    if (pendingWakeTrigger && pageLoaded) {
                        pendingWakeTrigger = false;
                        triggerJsWake();
                    } else if (isActivityInForeground && listenMode == MODE_NONE) {
                        startInAppWakeListener();
                    }
                });
            }

            @Override
            public void onModelError(Exception e) {
                runOnUiThread(() -> setHudStatus("Tap 🎙 VOICE COMMAND to talk (AI Mic)"));
            }
        });

        handleWakeIntent(getIntent());
    }

    @Override
    protected void onResume() {
        super.onResume();
        isActivityInForeground = true;
        sendWakeServiceAction(JarvisWakeService.ACTION_PAUSE_WAKE);
        if (model != null && listenMode == MODE_NONE && !pendingWakeTrigger) {
            startInAppWakeListener();
        }
    }

    @Override
    protected void onPause() {
        isActivityInForeground = false;
        stopVoiceCapture();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            sendWakeServiceAction(JarvisWakeService.ACTION_RESUME_WAKE);
        }
        super.onPause();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleWakeIntent(intent);
    }

    private void registerWakeBridgeReceiver() {
        if (wakeReceiverRegistered) return;
        IntentFilter filter = new IntentFilter(JarvisWakeService.ACTION_WAKE_DETECTED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(wakeBridgeReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(wakeBridgeReceiver, filter);
        }
        wakeReceiverRegistered = true;
    }

    private void handleWakeIntent(Intent intent) {
        if (intent != null && intent.getBooleanExtra(JarvisWakeService.EXTRA_WAKE_TRIGGERED, false)) {
            intent.removeExtra(JarvisWakeService.EXTRA_WAKE_TRIGGERED);
            if (pageLoaded) {
                triggerJsWake();
            } else {
                pendingWakeTrigger = true;
            }
        }
    }

    private void triggerJsWake() {
        stopVoiceCapture();
        runOnUiThread(() -> webView.evaluateJavascript("if (window.onJarvisWake) { window.onJarvisWake(); }", null));
    }

    private void setHudStatus(String text) {
        if (!pageLoaded || webView == null || text == null) return;
        String jsArg = JSONObject.quote(text);
        runOnUiThread(() -> webView.evaluateJavascript(
            "var el=document.getElementById('status'); if(el) el.textContent=" + jsArg + ";",
            null
        ));
    }

    private void requestAllRequiredPermissions() {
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
            if (isActivityInForeground && model != null && listenMode == MODE_NONE) {
                startInAppWakeListener();
            }
        }
    }

    private void sendWakeServiceAction(String action) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        try {
            Intent serviceIntent = new Intent(this, JarvisWakeService.class);
            serviceIntent.setAction(action);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent);
            } else {
                startService(serviceIntent);
            }
        } catch (Exception ignored) {}
    }

    private AudioRecord openBestAudioRecord(int minBufBytes) {
        int[] sources = new int[] {
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.DEFAULT,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        };
        for (int src : sources) {
            try {
                AudioRecord rec = new AudioRecord(
                    src,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBufBytes
                );
                if (rec.getState() == AudioRecord.STATE_INITIALIZED) {
                    return rec;
                }
                rec.release();
            } catch (Exception ignored) {}
        }
        return null;
    }

    private synchronized void stopVoiceCapture() {
        captureRunning = false;
        listenMode = MODE_NONE;
        if (captureThread != null) {
            try {
                captureThread.join(450);
            } catch (InterruptedException ignored) {}
            captureThread = null;
        }
    }

    private synchronized void startInAppWakeListener() {
        if (!isActivityInForeground || model == null) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            setHudStatus("Allow Mic permission in Quest Settings");
            return;
        }
        stopVoiceCapture();
        listenMode = MODE_WAKE;
        captureRunning = true;
        setHudStatus("J.A.R.V.I.S. Ready • Say \"Hey Jarvis\"");

        captureThread = new Thread(() -> {
            int minBuf = Math.max(AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 6400);
            AudioRecord recorder = openBestAudioRecord(minBuf * 2);
            if (recorder == null) {
                listenMode = MODE_NONE;
                captureRunning = false;
                setHudStatus("Mic init failed - tap 🎙 to retry");
                return;
            }

            Recognizer wakeRec = null;
            try {
                JSONArray grammar = new JSONArray();
                grammar.put("hey jarvis");
                grammar.put("jarvis");
                grammar.put("hi jarvis");
                grammar.put("okay jarvis");
                grammar.put("hey jar vis");
                grammar.put("jar vis");
                grammar.put("charvis");
                grammar.put("garvis");
                grammar.put("[unk]");

                wakeRec = new Recognizer(model, (float) SAMPLE_RATE, grammar.toString());
                short[] buf = new short[1600]; // 100ms
                recorder.startRecording();

                while (captureRunning && listenMode == MODE_WAKE) {
                    int read = recorder.read(buf, 0, buf.length);
                    if (read <= 0) continue;

                    // Apply 3x software gain for quiet Quest 3S pinhole mic
                    for (int i = 0; i < read; i++) {
                        int boosted = (int) (buf[i] * 3.0f);
                        if (boosted > 32767) boosted = 32767;
                        else if (boosted < -32768) boosted = -32768;
                        buf[i] = (short) boosted;
                    }

                    boolean isFinal = wakeRec.acceptWaveForm(buf, read);
                    String json = isFinal ? wakeRec.getResult() : wakeRec.getPartialResult();
                    String key = isFinal ? "text" : "partial";
                    String heard = new JSONObject(json).optString(key, "").toLowerCase();

                    if (heard.contains("jarvis") || heard.contains("jar vis") ||
                        heard.contains("charvis") || heard.contains("garvis")) {
                        captureRunning = false;
                        listenMode = MODE_NONE;
                        runOnUiThread(this::triggerJsWake);
                        break;
                    }
                }
            } catch (Exception e) {
                if (captureRunning) {
                    setHudStatus("Wake error: " + e.getMessage());
                }
            } finally {
                try { recorder.stop(); } catch (Exception ignored) {}
                try { recorder.release(); } catch (Exception ignored) {}
                if (wakeRec != null) {
                    try { wakeRec.close(); } catch (Exception ignored) {}
                }
            }
        }, "JarvisWakeThread");
        captureThread.start();
    }

    private synchronized void startCommandCapture() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestAllRequiredPermissions();
            setHudStatus("Please allow Mic permission");
            return;
        }
        // Tapping mic again while recording stops immediately and sends audio
        if (listenMode == MODE_COMMAND && captureRunning) {
            commandStopRequested = true;
            return;
        }

        stopVoiceCapture();
        listenMode = MODE_COMMAND;
        captureRunning = true;
        commandStopRequested = false;
        setHudStatus("🎙 Listening... Speak now (tap to send)");

        captureThread = new Thread(() -> {
            int minBuf = Math.max(AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 6400);
            AudioRecord recorder = openBestAudioRecord(minBuf * 2);
            if (recorder == null) {
                listenMode = MODE_NONE;
                captureRunning = false;
                setHudStatus("Mic unavailable");
                runOnUiThread(() -> webView.evaluateJavascript("if(window.resumeBackgroundWake)window.resumeBackgroundWake();", null));
                return;
            }

            List<short[]> recordedChunks = new ArrayList<>();
            int maxChunks = 80;       // 8.0 seconds max
            int initWaitChunks = 45;  // 4.5 seconds max wait for speech start
            int silenceAfterSpeechLimit = 12; // 1.2s silence stops recording automatically
            boolean speechStarted = false;
            int silentChunks = 0;

            try {
                short[] buf = new short[1600]; // 100ms
                recorder.startRecording();

                for (int c = 0; c < maxChunks && captureRunning && listenMode == MODE_COMMAND && !commandStopRequested; c++) {
                    int read = recorder.read(buf, 0, buf.length);
                    if (read <= 0) continue;

                    short[] copy = new short[read];
                    long sumSq = 0;
                    for (int i = 0; i < read; i++) {
                        copy[i] = buf[i];
                        sumSq += (long) buf[i] * buf[i];
                    }
                    recordedChunks.add(copy);

                    double rms = Math.sqrt((double) sumSq / read);
                    int bars = Math.min(6, (int) (rms / 250.0));
                    StringBuilder meter = new StringBuilder("🎙 Listening ");
                    for (int b = 0; b < 6; b++) meter.append(b < bars ? "█" : "░");
                    setHudStatus(meter.toString());

                    if (rms > 180.0) {
                        speechStarted = true;
                        silentChunks = 0;
                    } else if (speechStarted) {
                        silentChunks++;
                        if (silentChunks >= silenceAfterSpeechLimit) {
                            break;
                        }
                    } else if (c >= initWaitChunks) {
                        break;
                    }
                }
            } catch (Exception ignored) {
            } finally {
                try { recorder.stop(); } catch (Exception ignored) {}
                try { recorder.release(); } catch (Exception ignored) {}
                captureRunning = false;
                listenMode = MODE_NONE;
            }

            if ((!speechStarted && !commandStopRequested) || recordedChunks.size() < 4) {
                runOnUiThread(() -> webView.evaluateJavascript("handleVoiceCommand('')", null));
                return;
            }

            // Find peak amplitude to normalize quiet mic audio before sending to Gemini
            int peak = 1;
            int totalSamples = 0;
            for (short[] chunk : recordedChunks) {
                totalSamples += chunk.length;
                for (short s : chunk) {
                    int a = Math.abs((int) s);
                    if (a > peak) peak = a;
                }
            }
            float gain = (peak < 22000) ? Math.min(6.0f, 22000.0f / peak) : 1.0f;

            ByteArrayOutputStream pcmOut = new ByteArrayOutputStream(totalSamples * 2);
            for (short[] chunk : recordedChunks) {
                for (short s : chunk) {
                    int scaled = (int) (s * gain);
                    if (scaled > 32767) scaled = 32767;
                    else if (scaled < -32768) scaled = -32768;
                    pcmOut.write(scaled & 0xff);
                    pcmOut.write((scaled >> 8) & 0xff);
                }
            }

            byte[] wavBytes = buildWavBytes(pcmOut.toByteArray(), SAMPLE_RATE);
            String wavBase64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP);
            String jsArg = JSONObject.quote(wavBase64);
            runOnUiThread(() -> webView.evaluateJavascript("if(window.handleVoiceAudio){window.handleVoiceAudio(" + jsArg + ");}", null));
        }, "JarvisCommandThread");
        captureThread.start();
    }

    private byte[] buildWavBytes(byte[] pcmData, int sampleRate) {
        int dataLen = pcmData.length;
        int totalLen = dataLen + 36;
        int byteRate = sampleRate * 2;
        byte[] wav = new byte[44 + dataLen];

        wav[0] = 'R'; wav[1] = 'I'; wav[2] = 'F'; wav[3] = 'F';
        wav[4] = (byte) (totalLen & 0xff);
        wav[5] = (byte) ((totalLen >> 8) & 0xff);
        wav[6] = (byte) ((totalLen >> 16) & 0xff);
        wav[7] = (byte) ((totalLen >> 24) & 0xff);
        wav[8] = 'W'; wav[9] = 'A'; wav[10] = 'V'; wav[11] = 'E';
        wav[12] = 'f'; wav[13] = 'm'; wav[14] = 't'; wav[15] = ' ';
        wav[16] = 16; wav[17] = 0; wav[18] = 0; wav[19] = 0;
        wav[20] = 1;  wav[21] = 0;
        wav[22] = 1;  wav[23] = 0;
        wav[24] = (byte) (sampleRate & 0xff);
        wav[25] = (byte) ((sampleRate >> 8) & 0xff);
        wav[26] = (byte) ((sampleRate >> 16) & 0xff);
        wav[27] = (byte) ((sampleRate >> 24) & 0xff);
        wav[28] = (byte) (byteRate & 0xff);
        wav[29] = (byte) ((byteRate >> 8) & 0xff);
        wav[30] = (byte) ((byteRate >> 16) & 0xff);
        wav[31] = (byte) ((byteRate >> 24) & 0xff);
        wav[32] = 2; wav[33] = 0;
        wav[34] = 16; wav[35] = 0;
        wav[36] = 'd'; wav[37] = 'a'; wav[38] = 't'; wav[39] = 'a';
        wav[40] = (byte) (dataLen & 0xff);
        wav[41] = (byte) ((dataLen >> 8) & 0xff);
        wav[42] = (byte) ((dataLen >> 16) & 0xff);
        wav[43] = (byte) ((dataLen >> 24) & 0xff);
        System.arraycopy(pcmData, 0, wav, 44, dataLen);
        return wav;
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
    protected void onDestroy() {
        isActivityInForeground = false;
        if (mainHandler != null) {
            mainHandler.removeCallbacksAndMessages(null);
        }
        if (wakeReceiverRegistered) {
            try {
                unregisterReceiver(wakeBridgeReceiver);
            } catch (Exception ignored) {}
            wakeReceiverRegistered = false;
        }
        stopVoiceCapture();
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
            runOnUiThread(() -> startCommandCapture());
        }

        @JavascriptInterface
        public void resumeWakeListener() {
            runOnUiThread(() -> {
                if (isActivityInForeground) {
                    if (listenMode == MODE_NONE) {
                        startInAppWakeListener();
                    }
                } else {
                    sendWakeServiceAction(JarvisWakeService.ACTION_RESUME_WAKE);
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
                    voicePlayer.setAudioAttributes(
                        new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    );
                    try (FileInputStream fis = new FileInputStream(outFile)) {
                        voicePlayer.setDataSource(fis.getFD());
                    }
                    voicePlayer.setOnCompletionListener(mp -> stopVoicePlayer());
                    voicePlayer.setOnErrorListener((mp, what, extra) -> {
                        stopVoicePlayer();
                        return true;
                    });
                    voicePlayer.prepare();
                    voicePlayer.start();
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
