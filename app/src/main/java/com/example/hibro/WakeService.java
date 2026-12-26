package com.example.hibro;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.android.StorageService;

import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Holds the microphone while the assistant is turned on. Only the small wake
 * word check runs while it waits; Python, the internet and the voice are used
 * after "hi bro" is heard.
 */
public class WakeService extends Service {

    static final String ACTION_STOP = "com.example.hibro.STOP";
    private static final String TAG = "HiBro";
    private static final String CHANNEL = "listening";
    private static final int NOTIFICATION_ID = 1;

    static volatile boolean running;
    static volatile String status = "Off";
    static volatile String lastExchange = "";

    /** Answers to "is there something else" that end the conversation. */
    private static final String DONE =
            "(no|nope|no no|no thanks?|no thank you|no bro|nothing|nothing else|that's all|"
            + "that is all|stop|cancel|never ?mind|go to sleep|bye)( bro)?";

    private volatile boolean stopRequested;
    private volatile boolean voiceReady;
    private Thread worker;
    private TextToSpeech voice;
    private PowerManager.WakeLock wakeLock;
    private volatile CountDownLatch spoken;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (running) {
            return START_NOT_STICKY;
        }
        running = true;
        stopRequested = false;
        status = "Loading the voice model…";
        showNotification();

        PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HiBro:listening");
        wakeLock.setReferenceCounted(false);
        startVoice();

        StorageService.unpack(this, "model", "models",
                model -> {
                    if (stopRequested) {
                        model.close();
                        return;
                    }
                    worker = new Thread(() -> listen(model), "hibro-ears");
                    worker.start();
                },
                error -> {
                    Log.e(TAG, "Model did not load", error);
                    status = "Could not load the voice model: " + error.getMessage();
                    stopSelf();
                });
        return START_NOT_STICKY;
    }

    private void showNotification() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager manager = getSystemService(NotificationManager.class);
            manager.createNotificationChannel(new NotificationChannel(
                    CHANNEL, "Listening for hi bro", NotificationManager.IMPORTANCE_LOW));
        }
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, WakeService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        Notification notification = builder
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("Hi Bro is on")
                .setContentText("Say \"hi bro\"")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Turn off", stop).build())
                .build();
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void startVoice() {
        voice = new TextToSpeech(getApplicationContext(), result -> {
            if (result != TextToSpeech.SUCCESS || voice == null) {
                return;
            }
            if (voice.setLanguage(new Locale("en", "IN")) < TextToSpeech.LANG_AVAILABLE) {
                voice.setLanguage(Locale.US);
            }
            voice.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String id) {
                }

                @Override
                public void onDone(String id) {
                    finishedSpeaking();
                }

                @Override
                public void onError(String id) {
                    finishedSpeaking();
                }

                @Override
                public void onStop(String id, boolean interrupted) {
                    finishedSpeaking();
                }
            });
            voice.setPitch(1.15f); // a little higher and softer
            voice.setSpeechRate(0.95f);
            voiceReady = true;
        });
    }

    private void finishedSpeaking() {
        CountDownLatch latch = spoken;
        if (latch != null) {
            latch.countDown();
        }
    }

    /** Blocks until the sentence is finished, so the mic never hears our own voice. */
    private void say(String text) {
        if (!voiceReady || stopRequested || text.isEmpty()) {
            return;
        }
        spoken = new CountDownLatch(1);
        if (voice.speak(text, TextToSpeech.QUEUE_FLUSH, null, "reply") != TextToSpeech.SUCCESS) {
            return;
        }
        try {
            spoken.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private AudioRecord openMicrophone() {
        int minimum = AudioRecord.getMinBufferSize(VoiceSession.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord recorder = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,
                VoiceSession.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, Math.max(minimum, VoiceSession.SAMPLE_RATE * 2));
        if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
            recorder.release();
            throw new IllegalStateException("The microphone is not available");
        }
        return recorder;
    }

    /** Beeps and starts the microphone again, ready for a command. */
    private void startListening(AudioRecord recorder, ToneGenerator beep, short[] audio) {
        recorder.startRecording();
        status = "Listening…";
        beep.startTone(ToneGenerator.TONE_PROP_BEEP, 150);
        // Throw away the audio that contains the beep.
        recorder.read(audio, 0, audio.length);
        recorder.read(audio, 0, audio.length);
    }

    private void listen(Model model) {
        AudioRecord recorder = null;
        ToneGenerator beep = null;
        PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
        SharedPreferences settings = getSharedPreferences("settings", MODE_PRIVATE);
        try (VoiceSession session = new VoiceSession(model)) {
            recorder = openMicrophone();
            beep = new ToneGenerator(AudioManager.STREAM_MUSIC, 80);
            short[] audio = new short[VoiceSession.SAMPLE_RATE / 10];
            status = "Sleeping. Say \"hi bro\".";
            boolean followUp = false;

            while (!stopRequested) {
                boolean paused = settings.getBoolean("screenOnly", false) && !power.isInteractive();
                if (paused) {
                    if (recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder.stop();
                        session.sleep();
                        followUp = false;
                        wakeLock.release();
                        status = "Mic off while the screen is off.";
                    }
                    Thread.sleep(500);
                    continue;
                }
                if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    wakeLock.acquire();
                    recorder.startRecording();
                    status = "Sleeping. Say \"hi bro\".";
                }

                int count = recorder.read(audio, 0, audio.length);
                if (count <= 0) {
                    // Another app or the system took the microphone; open it again.
                    recorder.release();
                    Thread.sleep(1000);
                    recorder = openMicrophone();
                    continue;
                }

                VoiceSession.Event event = session.feed(audio, count);
                if (event == null) {
                    continue;
                }
                switch (event.type) {
                    case WOKE:
                        followUp = false;
                        recorder.stop(); // so it doesn't hear its own voice
                        status = "Speaking…";
                        say("Yes bro?");
                        startListening(recorder, beep, audio);
                        break;
                    case TIMEOUT:
                        followUp = false;
                        status = "Sleeping. Say \"hi bro\".";
                        break;
                    case COMMAND:
                        recorder.stop();
                        if (followUp && event.text.matches(DONE)) {
                            followUp = false;
                            status = "Speaking…";
                            say("Okay bro.");
                        } else if (answer(event.text, event.hint)) {
                            say("Is there something else to do?");
                            session.listenAgain();
                            followUp = true;
                            startListening(recorder, beep, audio);
                        }
                        break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            Log.e(TAG, "Listening failed", e);
            status = "Stopped: " + e.getMessage();
            stopSelf();
        } finally {
            if (recorder != null) {
                recorder.release();
            }
            if (beep != null) {
                beep.release();
            }
            model.close();
        }
    }

    /** Returns true if the assistant should keep the conversation going. */
    private boolean answer(String heard, String hint) {
        status = "Thinking…";
        try {
            if (!Python.isStarted()) {
                Python.start(new AndroidPlatform(getApplicationContext()));
            }
            SharedPreferences settings = getSharedPreferences("settings", MODE_PRIVATE);
            String json = Python.getInstance().getModule("brain")
                    .callAttr("handle", heard, hint,
                            settings.getString("apiKey", ""),
                            settings.getString("aiModel", ""))
                    .toString();
            JSONObject result = new JSONObject(json);
            String reply = PhoneActions.run(this, result);
            lastExchange = "You: " + result.getString("heard") + "\nHi Bro: " + reply;
            status = "Speaking…";
            say(reply);
            if ("shutdown".equals(result.getString("action"))) {
                stopSelf();
                stopRequested = true;
                return false;
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Could not answer", e);
            status = "Error: " + e.getMessage();
            say("Sorry, something went wrong.");
            return false;
        }
    }

    @Override
    public void onDestroy() {
        stopRequested = true;
        finishedSpeaking();
        if (worker != null) {
            try {
                worker.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (voice != null) {
            voice.shutdown();
        }
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        running = false;
        if (!status.startsWith("Stopped") && !status.startsWith("Could not")) {
            status = "Off";
        }
        super.onDestroy();
    }
}
