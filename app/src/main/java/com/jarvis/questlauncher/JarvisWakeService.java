package com.jarvis.questlauncher;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import org.json.JSONArray;
import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;
import org.vosk.android.StorageService;
import java.util.ArrayList;
import java.util.List;

public class JarvisWakeService extends Service {
    public static final String ACTION_PAUSE_WAKE = "com.jarvis.questlauncher.ACTION_PAUSE_WAKE";
    public static final String ACTION_RESUME_WAKE = "com.jarvis.questlauncher.ACTION_RESUME_WAKE";
    public static final String ACTION_WAKE_DETECTED = "com.jarvis.questlauncher.ACTION_WAKE_DETECTED";
    public static final String ACTION_WAKE_STATUS = "com.jarvis.questlauncher.ACTION_WAKE_STATUS";
    public static final String EXTRA_WAKE_TRIGGERED = "JARVIS_WAKE_TRIGGERED";
    public static final String EXTRA_STATUS_TEXT = "status_text";

    private static final String CHANNEL_ID = "jarvis_wake_channel";
    private static final int NOTIFICATION_ID = 1001;
    private static final int SAMPLE_RATE = 16000;
    private static final long SILENCE_POLL_MS = 600L;
    private static final long BT_SCO_TIMEOUT_MS = 3000L;

    public interface ModelCallback {
        void onModelReady(Model model);
        void onModelError(Exception e);
    }

    private static volatile Model sharedModel;
    private static boolean isUnpacking = false;
    private static final List<ModelCallback> pendingCallbacks = new ArrayList<>();

    public static void loadSharedModel(Context context, ModelCallback callback) {
        synchronized (JarvisWakeService.class) {
            if (sharedModel != null) {
                if (callback != null) callback.onModelReady(sharedModel);
                return;
            }
            if (callback != null) pendingCallbacks.add(callback);
            if (isUnpacking) return;
            isUnpacking = true;
        }

        StorageService.unpack(context.getApplicationContext(), "model-en-us", "model",
            unpackedModel -> {
                List<ModelCallback> callbacks;
                synchronized (JarvisWakeService.class) {
                    sharedModel = unpackedModel;
                    isUnpacking = false;
                    callbacks = new ArrayList<>(pendingCallbacks);
                    pendingCallbacks.clear();
                }
                for (ModelCallback cb : callbacks) {
                    cb.onModelReady(unpackedModel);
                }
            },
            exception -> {
                List<ModelCallback> callbacks;
                synchronized (JarvisWakeService.class) {
                    isUnpacking = false;
                    callbacks = new ArrayList<>(pendingCallbacks);
                    pendingCallbacks.clear();
                }
                for (ModelCallback cb : callbacks) {
                    cb.onModelError(exception);
                }
            }
        );
    }

    private AudioManager audioManager;
    private NotificationManager notificationManager;
    private Model model;
    private Handler mainHandler;

    private volatile boolean isRunning = false;
    private volatile boolean isPausedForCommand = false;
    private Thread wakeThread;

    private boolean wasSilenced = false;
    private boolean usingBluetoothMic = false;
    private boolean receiverRegistered = false;
    private String lastStatusBroadcast = "";

    private final Runnable silencePollRunnable = new Runnable() {
        @Override
        public void run() {
            checkRecordingSilenceState();
            if (mainHandler != null) {
                mainHandler.postDelayed(this, SILENCE_POLL_MS);
            }
        }
    };

    private final Runnable btScoTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            if (!usingBluetoothMic) {
                disableBluetoothSco();
            }
        }
    };

    private final BroadcastReceiver audioRoutingReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();

            if (AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED.equals(action)) {
                int state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1);
                if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                    if (mainHandler != null) mainHandler.removeCallbacks(btScoTimeoutRunnable);
                    if (audioManager != null) audioManager.setBluetoothScoOn(true);
                    usingBluetoothMic = true;
                    updateNotification("J.A.R.V.I.S. Background Active (Bluetooth Mic)");
                    broadcastStatus("Wake: Background Active (BT Mic)");
                    restartWakeLoop();
                } else if (state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED) {
                    if (!isBluetoothHeadsetConnected()) {
                        disableBluetoothSco();
                        updateNotification("J.A.R.V.I.S. Online (Meta button un-mutes in-game)");
                        broadcastStatus("Wake: Background Active (Built-in Mic)");
                        restartWakeLoop();
                    }
                }
            } else if (BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED.equals(action)) {
                int btState = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED);
                if (btState == BluetoothProfile.STATE_CONNECTED) {
                    configureAudioRouting();
                    restartWakeLoop();
                } else if (btState == BluetoothProfile.STATE_DISCONNECTED) {
                    disableBluetoothSco();
                    updateNotification("J.A.R.V.I.S. Online (Meta button un-mutes in-game)");
                    restartWakeLoop();
                }
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        mainHandler = new Handler(Looper.getMainLooper());
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);

        createNotificationChannel();
        startAsForeground("J.A.R.V.I.S. Background Wake Active");
        registerAudioReceivers();
        configureAudioRouting();

        loadSharedModel(this, new ModelCallback() {
            @Override
            public void onModelReady(Model m) {
                model = m;
                if (!isPausedForCommand) {
                    startWakeLoop();
                }
            }
            @Override
            public void onModelError(Exception e) {
                broadcastStatus("Wake Model Error: " + e.getMessage());
            }
        });

        mainHandler.postDelayed(silencePollRunnable, SILENCE_POLL_MS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            String action = intent.getAction();
            if (ACTION_PAUSE_WAKE.equals(action)) {
                isPausedForCommand = true;
                stopWakeLoop();
            } else if (ACTION_RESUME_WAKE.equals(action)) {
                isPausedForCommand = false;
                configureAudioRouting();
                startWakeLoop();
            }
        }
        return START_STICKY;
    }

    private void broadcastStatus(String msg) {
        if (msg == null || msg.equals(lastStatusBroadcast)) return;
        lastStatusBroadcast = msg;
        Intent i = new Intent(ACTION_WAKE_STATUS);
        i.setPackage(getPackageName());
        i.putExtra(EXTRA_STATUS_TEXT, msg);
        sendBroadcast(i);
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notificationManager != null) {
            NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "J.A.R.V.I.S. Wake Listener",
                NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Background voice detection for J.A.R.V.I.S.");
            channel.setShowBadge(false);
            notificationManager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Notification.Builder builder = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            ? new Notification.Builder(this, CHANNEL_ID)
            : new Notification.Builder(this);

        return builder
            .setContentTitle("J.A.R.V.I.S. Status")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build();
    }

    private void startAsForeground(String text) {
        Notification notification = buildNotification(text);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Exception e) {
            stopSelf();
        }
    }

    private void updateNotification(String text) {
        if (notificationManager != null) {
            try {
                notificationManager.notify(NOTIFICATION_ID, buildNotification(text));
            } catch (Exception ignored) {}
        }
    }

    private void registerAudioReceivers() {
        if (receiverRegistered) return;
        IntentFilter filter = new IntentFilter();
        filter.addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED);
        filter.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(audioRoutingReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(audioRoutingReceiver, filter);
        }
        receiverRegistered = true;
    }

    private boolean isBluetoothHeadsetConnected() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        try {
            BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = (bm != null) ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
            if (adapter != null && adapter.isEnabled() &&
                adapter.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothProfile.STATE_CONNECTED) {
                return true;
            }
        } catch (Exception ignored) {}

        if (audioManager != null) {
            try {
                AudioDeviceInfo[] inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS);
                for (AudioDeviceInfo dev : inputs) {
                    if (dev.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return true;
                }
            } catch (Exception ignored) {}
        }
        return false;
    }

    private void configureAudioRouting() {
        if (audioManager == null) return;
        try {
            if (isBluetoothHeadsetConnected()) {
                audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
                audioManager.startBluetoothSco();
                if (mainHandler != null) {
                    mainHandler.removeCallbacks(btScoTimeoutRunnable);
                    mainHandler.postDelayed(btScoTimeoutRunnable, BT_SCO_TIMEOUT_MS);
                }
            } else {
                disableBluetoothSco();
            }
        } catch (Exception ignored) {}
    }

    private void disableBluetoothSco() {
        if (mainHandler != null) mainHandler.removeCallbacks(btScoTimeoutRunnable);
        if (audioManager == null) return;
        try {
            audioManager.setBluetoothScoOn(false);
            audioManager.stopBluetoothSco();
            audioManager.setMode(AudioManager.MODE_NORMAL);
        } catch (Exception ignored) {}
        usingBluetoothMic = false;
    }

    private void checkRecordingSilenceState() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || audioManager == null) return;
        try {
            List<AudioRecordingConfiguration> configs = audioManager.getActiveRecordingConfigurations();
            boolean currentlySilenced = false;
            for (AudioRecordingConfiguration config : configs) {
                if (config.isClientSilenced()) {
                    currentlySilenced = true;
                    break;
                }
            }

            // Immediately restart the moment you tap the Meta button and un-silence the mic
            if (wasSilenced && !currentlySilenced && !isPausedForCommand) {
                restartWakeLoop();
            }
            wasSilenced = currentlySilenced;
        } catch (Exception ignored) {}
    }

    private AudioRecord openRecord(int minBuf) {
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
                    minBuf
                );
                if (rec.getState() == AudioRecord.STATE_INITIALIZED) {
                    return rec;
                }
                rec.release();
            } catch (Exception ignored) {}
        }
        return null;
    }

    private synchronized void startWakeLoop() {
        if (isRunning || model == null || isPausedForCommand) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return;

        isRunning = true;
        wakeThread = new Thread(() -> {
            int minBuf = Math.max(AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 6400);
            AudioRecord recorder = openRecord(minBuf * 2);
            if (recorder == null) {
                isRunning = false;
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

                while (isRunning && !isPausedForCommand) {
                    int read = recorder.read(buf, 0, buf.length);
                    if (read <= 0) continue;

                    // Apply 3.5x gain boost for Quest pinhole mic
                    for (int i = 0; i < read; i++) {
                        int val = (int) (buf[i] * 3.5f);
                        if (val > 32767) val = 32767;
                        else if (val < -32768) val = -32768;
                        buf[i] = (short) val;
                    }

                    boolean isFinal = wakeRec.acceptWaveForm(buf, read);
                    String json = isFinal ? wakeRec.getResult() : wakeRec.getPartialResult();
                    String key = isFinal ? "text" : "partial";
                    String heard = new JSONObject(json).optString(key, "").toLowerCase();

                    if (heard.contains("jarvis") || heard.contains("jar vis") ||
                        heard.contains("charvis") || heard.contains("garvis")) {

                        isRunning = false;

                        // Broadcast to notify MainActivity immediately
                        Intent direct = new Intent(ACTION_WAKE_DETECTED);
                        direct.setPackage(getPackageName());
                        sendBroadcast(direct);

                        // Launch/bring launcher forward
                        Intent openIntent = new Intent(this, MainActivity.class);
                        openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                        openIntent.putExtra(EXTRA_WAKE_TRIGGERED, true);
                        startActivity(openIntent);
                        break;
                    }
                }
            } catch (Exception ignored) {
            } finally {
                try { recorder.stop(); } catch (Exception ignored) {}
                try { recorder.release(); } catch (Exception ignored) {}
                if (wakeRec != null) {
                    try { wakeRec.close(); } catch (Exception ignored) {}
                }
                isRunning = false;
            }
        }, "JarvisServiceWakeThread");
        wakeThread.start();
    }

    private synchronized void stopWakeLoop() {
        isRunning = false;
        if (wakeThread != null) {
            try {
                wakeThread.join(400);
            } catch (InterruptedException ignored) {}
            wakeThread = null;
        }
    }

    private void restartWakeLoop() {
        stopWakeLoop();
        if (!isPausedForCommand) {
            startWakeLoop();
        }
    }

    @Override
    public void onDestroy() {
        if (mainHandler != null) {
            mainHandler.removeCallbacksAndMessages(null);
        }
        stopWakeLoop();
        if (usingBluetoothMic) {
            disableBluetoothSco();
        }
        if (receiverRegistered) {
            try {
                unregisterReceiver(audioRoutingReceiver);
            } catch (Exception ignored) {}
            receiverRegistered = false;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
