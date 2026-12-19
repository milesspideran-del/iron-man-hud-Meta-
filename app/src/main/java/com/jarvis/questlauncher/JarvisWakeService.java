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
import android.media.AudioManager;
import android.media.AudioRecordingConfiguration;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import org.json.JSONArray;
import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;
import org.vosk.android.RecognitionListener;
import org.vosk.android.SpeechService;
import org.vosk.android.StorageService;
import java.util.ArrayList;
import java.util.List;

public class JarvisWakeService extends Service implements RecognitionListener {
    public static final String ACTION_PAUSE_WAKE = "com.jarvis.questlauncher.ACTION_PAUSE_WAKE";
    public static final String ACTION_RESUME_WAKE = "com.jarvis.questlauncher.ACTION_RESUME_WAKE";
    public static final String ACTION_WAKE_DETECTED = "com.jarvis.questlauncher.ACTION_WAKE_DETECTED";
    public static final String ACTION_WAKE_STATUS = "com.jarvis.questlauncher.ACTION_WAKE_STATUS";
    public static final String EXTRA_WAKE_TRIGGERED = "JARVIS_WAKE_TRIGGERED";
    public static final String EXTRA_STATUS_TEXT = "status_text";

    private static final String CHANNEL_ID = "jarvis_wake_channel";
    private static final int NOTIFICATION_ID = 1001;
    private static final long SILENCE_POLL_MS = 1000L;
    private static final long WAKE_RESUME_COOLDOWN_MS = 18000L;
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
    private SpeechService speechService;
    private Handler mainHandler;

    private boolean isPausedForCommand = false;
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

    private final Runnable autoResumeRunnable = new Runnable() {
        @Override
        public void run() {
            resumeWakeListening();
        }
    };

    private final Runnable btScoTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            if (!usingBluetoothMic) {
                disableBluetoothSco();
                broadcastStatus("Wake: Listening ('Hey Jarvis' Active)");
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
                    updateNotification("J.A.R.V.I.S. Online - Listening (BT Mic)");
                    broadcastStatus("Wake: Listening ('Hey Jarvis' • BT Mic)");
                } else if (state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED) {
                    if (!isBluetoothHeadsetConnected()) {
                        disableBluetoothSco();
                        updateNotification("J.A.R.V.I.S. Online - Listening for 'Hey Jarvis'");
                        broadcastStatus("Wake: Listening ('Hey Jarvis' Active)");
                        if (!isPausedForCommand && model != null) {
                            restartWakeListener();
                        }
                    }
                }
            } else if (BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED.equals(action)) {
                int btState = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED);
                if (btState == BluetoothProfile.STATE_CONNECTED) {
                    configureAudioRouting();
                    if (!isPausedForCommand && model != null) {
                        restartWakeListener();
                    }
                } else if (btState == BluetoothProfile.STATE_DISCONNECTED) {
                    disableBluetoothSco();
                    updateNotification("J.A.R.V.I.S. Online - Listening for 'Hey Jarvis'");
                    broadcastStatus("Wake: Listening ('Hey Jarvis' Active)");
                    if (!isPausedForCommand && model != null) {
                        restartWakeListener();
                    }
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
        startAsForeground("J.A.R.V.I.S. Online - Starting wake listener...");
        registerAudioReceivers();
        configureAudioRouting();
        loadVoskModelAndListen();
        mainHandler.postDelayed(silencePollRunnable, SILENCE_POLL_MS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            String action = intent.getAction();
            if (ACTION_PAUSE_WAKE.equals(action)) {
                pauseWakeListening(false);
            } else if (ACTION_RESUME_WAKE.equals(action)) {
                resumeWakeListening();
            }
        } else if (!isPausedForCommand && speechService == null && model != null) {
            configureAudioRouting();
            startWakeListener();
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
                "J.A.R.V.I.S. Background Wake",
                NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Persistent wake-word detection for J.A.R.V.I.S.");
            channel.setShowBadge(false);
            notificationManager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification(String contentText) {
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
            .setContentTitle("J.A.R.V.I.S. Wake Listener")
            .setContentText(contentText)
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
            broadcastStatus("Wake FGS Error: " + e.getMessage());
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
                    if (dev.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                        return true;
                    }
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

    private void loadVoskModelAndListen() {
        if (model != null) {
            if (!isPausedForCommand) startWakeListener();
            return;
        }
        broadcastStatus("Wake: Loading voice model...");
        loadSharedModel(this, new ModelCallback() {
            @Override
            public void onModelReady(Model readyModel) {
                model = readyModel;
                if (mainHandler != null) {
                    mainHandler.post(() -> {
                        if (!isPausedForCommand) {
                            startWakeListener();
                        }
                    });
                }
            }

            @Override
            public void onModelError(Exception e) {
                updateNotification("J.A.R.V.I.S. Voice Model Error");
                broadcastStatus("Wake Model Error: " + e.getMessage());
            }
        });
    }

    private synchronized void startWakeListener() {
        if (isPausedForCommand || model == null) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            broadcastStatus("Wake Error: Mic permission missing");
            return;
        }
        try {
            stopWakeListenerInternal();
            JSONArray wakeGrammar = new JSONArray();
            wakeGrammar.put("hey jarvis");
            wakeGrammar.put("jarvis");
            wakeGrammar.put("hi jarvis");
            wakeGrammar.put("okay jarvis");
            wakeGrammar.put("hey jar vis");
            wakeGrammar.put("jar vis");
            wakeGrammar.put("[unk]");

            Recognizer rec = new Recognizer(model, 16000.0f, wakeGrammar.toString());
            speechService = new SpeechService(rec, 16000.0f);
            speechService.startListening(this);
            updateNotification("J.A.R.V.I.S. Online - Listening for 'Hey Jarvis'");
            broadcastStatus(usingBluetoothMic
                ? "Wake: Listening ('Hey Jarvis' • BT Mic)"
                : "Wake: Listening ('Hey Jarvis' Active)");
        } catch (Exception e) {
            stopWakeListenerInternal();
            broadcastStatus("Wake Start Error: " + e.getMessage());
        }
    }

    private synchronized void stopWakeListenerInternal() {
        if (speechService != null) {
            try {
                speechService.stop();
                speechService.shutdown();
            } catch (Exception ignored) {}
            speechService = null;
        }
    }

    private void restartWakeListener() {
        stopWakeListenerInternal();
        startWakeListener();
    }

    private void pauseWakeListening(boolean scheduleSafetyResume) {
        isPausedForCommand = true;
        if (mainHandler != null) {
            mainHandler.removeCallbacks(autoResumeRunnable);
            if (scheduleSafetyResume) {
                mainHandler.postDelayed(autoResumeRunnable, WAKE_RESUME_COOLDOWN_MS);
            }
        }
        stopWakeListenerInternal();
    }

    private void resumeWakeListening() {
        isPausedForCommand = false;
        if (mainHandler != null) {
            mainHandler.removeCallbacks(autoResumeRunnable);
        }
        configureAudioRouting();
        if (model != null) {
            startWakeListener();
        } else {
            loadVoskModelAndListen();
        }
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

            if (wasSilenced && !currentlySilenced && !isPausedForCommand) {
                configureAudioRouting();
                restartWakeListener();
            }
            wasSilenced = currentlySilenced;
        } catch (Exception ignored) {}
    }

    private void processWakeHypothesis(String hypothesis, String jsonKey) {
        if (isPausedForCommand || hypothesis == null) return;
        try {
            String heard = new JSONObject(hypothesis).optString(jsonKey, "").toLowerCase().trim();
            if (heard.contains("jarvis") || heard.contains("jar vis")) {
                pauseWakeListening(true);

                // Direct internal broadcast for instant trigger if MainActivity is already open
                Intent directBroadcast = new Intent(ACTION_WAKE_DETECTED);
                directBroadcast.setPackage(getPackageName());
                sendBroadcast(directBroadcast);

                // Also launch/bring MainActivity forward if currently in another VR app
                if (!MainActivity.isActivityInForeground) {
                    Intent wakeIntent = new Intent(this, MainActivity.class);
                    wakeIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    wakeIntent.putExtra(EXTRA_WAKE_TRIGGERED, true);
                    startActivity(wakeIntent);
                }
            }
        } catch (Exception ignored) {}
    }

    @Override
    public void onPartialResult(String hypothesis) {
        processWakeHypothesis(hypothesis, "partial");
    }

    @Override
    public void onResult(String hypothesis) {
        processWakeHypothesis(hypothesis, "text");
    }

    @Override
    public void onFinalResult(String hypothesis) {
        processWakeHypothesis(hypothesis, "text");
    }

    @Override
    public void onError(Exception e) {
        stopWakeListenerInternal();
        broadcastStatus("Wake Mic Error: " + e.getMessage());
        if (!isPausedForCommand && mainHandler != null) {
            mainHandler.postDelayed(this::restartWakeListener, 1500);
        }
    }

    @Override
    public void onTimeout() {
        stopWakeListenerInternal();
        if (!isPausedForCommand) {
            startWakeListener();
        }
    }

    @Override
    public void onDestroy() {
        if (mainHandler != null) {
            mainHandler.removeCallbacksAndMessages(null);
        }
        stopWakeListenerInternal();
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
