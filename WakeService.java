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
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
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
import org.vosk.SpeakerModel;
import org.vosk.android.StorageService;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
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

    static final String ACTION_TRAIN = "com.example.hibro.TRAIN";

    /** Sentences the user repeats so the app can learn how it mishears them. */
    private static final String[] SENTENCES = {
            "what time is it", "what is the battery level", "open youtube", "open whatsapp",
            "open camera", "open downloads", "turn on the torch", "turn off the torch",
            // longer sentences, which describe a voice much better
            "today is a good day to learn something new with my phone",
            "the weather outside is calm and the sky looks very clear",
            "please listen to my voice and remember how i speak"};
    private static final int COMMAND_SENTENCES = 8;
    /** 0 is the same voice. Raise this if it rejects you, lower it if it accepts others. */
    private static final double VOICE_LIMIT = 0.65;

    static volatile boolean running;
    static volatile String status = "Off";
    static volatile String lastExchange = "";

    /** Answers to "is there something else" that end the conversation. */
    private static final String DONE =
            "(no|nope|no no|no thanks?|no thank you|no bro|nothing|nothing else|that's all|"
            + "that is all|stop|cancel|never ?mind|go to sleep|bye)( bro)?";

    private volatile boolean stopRequested;
    private volatile boolean trainRequested;
    private NoiseSuppressor suppressor;
    private AutomaticGainControl gain;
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
        if (ACTION_TRAIN.equals(intent.getAction())
                || !getSharedPreferences("settings", MODE_PRIVATE).getBoolean("trained", false)) {
            trainRequested = true;
        }
        if (running) {
            showNotification();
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
        cleanSound(recorder.getAudioSessionId());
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

    /** Turns on the phone's own noise reduction and volume boost, if it has them. */
    private void cleanSound(int session) {
        releaseEffects();
        if (NoiseSuppressor.isAvailable()) {
            suppressor = NoiseSuppressor.create(session);
            if (suppressor != null) {
                suppressor.setEnabled(true);
            }
        }
        if (AutomaticGainControl.isAvailable()) {
            gain = AutomaticGainControl.create(session);
            if (gain != null) {
                gain.setEnabled(true);
            }
        }
    }

    private void releaseEffects() {
        if (suppressor != null) {
            suppressor.release();
            suppressor = null;
        }
        if (gain != null) {
            gain.release();
            gain = null;
        }
    }

    /** Reads out one practice sentence and waits for the user to repeat it. */
    private void practise(int step, VoiceSession session, AudioRecord recorder,
            ToneGenerator beep, short[] audio) {
        status = "Say: \"" + SENTENCES[step] + "\"";
        say(SENTENCES[step]);
        session.listenAgain();
        startListening(recorder, beep, audio);
        status = "Say: \"" + SENTENCES[step] + "\"";
    }

    /** Remembers what was heard when the user said a known sentence. */
    private void learn(String heard, String sentence) {
        // Single words are too risky, and another command must keep its own meaning.
        if (!heard.contains(" ") || Arrays.asList(SENTENCES).contains(heard)) {
            return;
        }
        getSharedPreferences("voice", MODE_PRIVATE).edit().putString(heard, sentence).apply();
    }

    /** Copies the speaker model out of the app and loads it. Null if that fails. */
    private SpeakerModel loadSpeaker() {
        try {
            File folder = new File(getFilesDir(), "model-spk");
            copyAssets("model-spk", folder);
            return new SpeakerModel(folder.getAbsolutePath());
        } catch (IOException e) {
            Log.e(TAG, "Speaker model did not load", e);
            return null;
        }
    }

    private void copyAssets(String path, File target) throws IOException {
        String[] children = getAssets().list(path);
        if (children != null && children.length > 0) {
            target.mkdirs();
            for (String child : children) {
                copyAssets(path + "/" + child, new File(target, child));
            }
            return;
        }
        try (InputStream in = getAssets().open(path);
                OutputStream out = new FileOutputStream(target)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
            }
        }
    }

    /** Saves the average of the practice recordings as the owner's voice. */
    private boolean saveVoice(List<float[]> samples) {
        if (samples.size() < 3) {
            return false;
        }
        double[] sum = new double[samples.get(0).length];
        for (float[] sample : samples) {
            double length = 0;
            for (float x : sample) {
                length += x * x;
            }
            for (int i = 0; i < sum.length; i++) {
                sum[i] += sample[i] / Math.sqrt(length);
            }
        }
        StringBuilder text = new StringBuilder();
        for (double x : sum) {
            text.append(x / samples.size()).append(' ');
        }
        getSharedPreferences("voice", MODE_PRIVATE).edit()
                .putString("print", text.toString().trim()).apply();
        return true;
    }

    /** Cosine distance from the owner's voice, or -1 if it cannot be judged. */
    private double difference(VoiceSession.Event event) {
        String saved = getSharedPreferences("voice", MODE_PRIVATE).getString("print", null);
        // Under about a second of speech is too little to judge.
        if (saved == null || event.voice == null || event.voiceFrames < 100) {
            return -1;
        }
        String[] parts = saved.split(" ");
        if (parts.length != event.voice.length) {
            return -1;
        }
        double dot = 0;
        double mine = 0;
        double theirs = 0;
        for (int i = 0; i < parts.length; i++) {
            double a = Double.parseDouble(parts[i]);
            double b = event.voice[i];
            dot += a * b;
            mine += a * a;
            theirs += b * b;
        }
        return 1 - dot / Math.sqrt(mine * theirs);
    }

    private void listen(Model model) {
        AudioRecord recorder = null;
        ToneGenerator beep = null;
        PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
        SharedPreferences settings = getSharedPreferences("settings", MODE_PRIVATE);
        SpeakerModel speaker = loadSpeaker();
        List<float[]> samples = new ArrayList<>();
        try (VoiceSession session = new VoiceSession(model, speaker)) {
            recorder = openMicrophone();
            beep = new ToneGenerator(AudioManager.STREAM_MUSIC, 80);
            short[] audio = new short[VoiceSession.SAMPLE_RATE / 10];
            status = "Sleeping. Say \"hi bro\".";
            boolean followUp = false;
            int step = -1; // which practice sentence, or -1 when not practising

            while (!stopRequested) {
                boolean paused = settings.getBoolean("screenOnly", false) && !power.isInteractive();
                if (paused) {
                    if (recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder.stop();
                        session.sleep();
                        followUp = false;
                        step = -1;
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

                if (trainRequested) {
                    trainRequested = false;
                    followUp = false;
                    step = 0;
                    samples.clear();
                    getSharedPreferences("voice", MODE_PRIVATE).edit().clear().apply();
                    recorder.stop();
                    session.sleep();
                    // Give the voice a few seconds to get ready on a fresh start.
                    for (int i = 0; i < 50 && !voiceReady; i++) {
                        Thread.sleep(100);
                    }
                    say("Let's learn your voice. Repeat each sentence after the beep.");
                    practise(step, session, recorder, beep, audio);
                    continue;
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
                if (step >= 0 && event.type != VoiceSession.Type.WOKE) {
                    recorder.stop();
                    if (event.type == VoiceSession.Type.COMMAND) {
                        if (step < COMMAND_SENTENCES) {
                            learn(event.text, SENTENCES[step]);
                        }
                        if (event.voice != null && event.voiceFrames >= 50) {
                            samples.add(event.voice);
                        }
                    }
                    step++;
                    if (step < SENTENCES.length) {
                        practise(step, session, recorder, beep, audio);
                    } else {
                        step = -1;
                        session.sleep();
                        settings.edit().putBoolean("trained", true).apply();
                        say(saveVoice(samples) ? "Thank you. I know your voice now. Say hi bro."
                                : "I could not learn your voice. Please try again somewhere quiet.");
                    }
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
                        double difference = difference(event);
                        String score = difference < 0 ? ""
                                : String.format(Locale.US, "\nVoice difference: %.2f", difference);
                        if (difference > VOICE_LIMIT && settings.getBoolean("onlyMe", true)) {
                            followUp = false;
                            lastExchange = "Ignored: that did not sound like you." + score;
                            say("Sorry, that didn't sound like you.");
                        } else if (followUp && event.text.matches(DONE)) {
                            followUp = false;
                            status = "Speaking…";
                            say("Okay bro.");
                        } else if (answerLearned(event.text, event.hint)) {
                            lastExchange += score;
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
            releaseEffects();
            model.close();
            if (speaker != null) {
                speaker.close();
            }
        }
    }

    private boolean answerLearned(String heard, String hint) {
        String meant = getSharedPreferences("voice", MODE_PRIVATE).getString(heard, null);
        return meant == null ? answer(heard, hint) : answer(meant, meant);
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
