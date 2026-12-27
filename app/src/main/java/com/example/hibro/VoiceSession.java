package com.example.hibro;

import org.vosk.Model;
import org.vosk.Recognizer;
import org.vosk.SpeakerModel;

import java.io.IOException;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The "ears" of the assistant. It has no Android code in it: feed it 16 kHz
 * mono audio and it tells you when "hi bro" was said and what came after.
 *
 * Asleep: a tiny vocabulary "spotter" watches for the wake word.
 * When the spotter thinks it heard it, a full recogniser re-checks the same
 * audio, so that words like "hybrid" or "high road" do not wake the phone.
 */
public final class VoiceSession implements AutoCloseable {

    public static final int SAMPLE_RATE = 16000;

    public enum Type { WOKE, COMMAND, TIMEOUT }

    public static final class Event {
        public final Type type;
        public final String text;
        /** The same audio heard with only command words allowed. May contain "[unk]". */
        public final String hint;

        /** Numbers describing the speaker's voice, or null if not known. */
        public float[] voice;
        /** How much speech they came from, in hundredths of a second. */
        public int voiceFrames;

        Event(Type type, String text, String hint) {
            this.type = type;
            this.text = text;
            this.hint = hint;
        }
    }

    // To change the wake word, change these two lines and use normal English words.
    // The extra words give similar sounds somewhere else to go.
    private static final String GRAMMAR =
            "[\"hi bro\",\"hi\",\"bro\",\"high\",\"hello\",\"hey\",\"brother\",\"boss\",\"bye\",\"[unk]\"]";
    private static final String[] ACCEPTED = {"hi bro", "i bro", "like bro", "high bro"};
    private static final String WAKE_PREFIX = "hi bro";

    // A second opinion on commands. Limiting the words makes short commands much
    // more accurate, and lets the small model "hear" names such as WhatsApp.
    private static final String COMMAND_GRAMMAR = grammar(
            "hi bro", "what time is it", "what is the date", "what is the battery level",
            "stop listening", "turn off", "go to sleep", "never mind",
            "turn on the torch", "turn off the torch",
            "turn on the flashlight", "turn off the flashlight",
            "open camera", "open what's app", "open you tube", "open instagram",
            "open phone pay", "open google pay", "open pay t m",
            "set a timer for", "set an alarm for", "wake me up at",
            "call", "dial", "double", "triple", "oh", "hours", "minutes", "seconds", "a m", "p m",
            "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
            "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen",
            "eighteen", "nineteen", "twenty", "thirty", "forty", "fifty", "sixty", "seventy",
            "eighty", "ninety", "[unk]");

    private static final int CHUNK = SAMPLE_RATE / 10;
    private static final int SILENCE_LIMIT = SAMPLE_RATE * 7;
    private static final int COMMAND_LIMIT = SAMPLE_RATE * 15;

    private static final Pattern WAKE_AT_START =
            Pattern.compile("^(?:hi|high|i|like) bro\\b\\s*");
    private static final Pattern TEXT = Pattern.compile("\"text\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern PARTIAL = Pattern.compile("\"partial\"\\s*:\\s*\"([^\"]*)\"");

    private static final Pattern SPK = Pattern.compile("\"spk\"\\s*:\\s*\\[([^\\]]*)\\]");
    private static final Pattern SPK_FRAMES = Pattern.compile("\"spk_frames\"\\s*:\\s*(\\d+)");

    private final Recognizer spotter;
    private final Recognizer full;
    private final Recognizer commands;
    private final StringBuilder hint = new StringBuilder();
    private final short[] recent = new short[SAMPLE_RATE * 6];
    private int recentLength;
    private int commandLength;
    private boolean awake;
    private boolean oneBreath;

    private static String grammar(String... phrases) {
        StringBuilder json = new StringBuilder("[");
        for (String phrase : phrases) {
            json.append(json.length() > 1 ? ",\"" : "\"").append(phrase).append('"');
        }
        return json.append(']').toString();
    }

    public VoiceSession(Model model, SpeakerModel speaker) throws IOException {
        spotter = new Recognizer(model, SAMPLE_RATE, GRAMMAR);
        full = speaker == null ? new Recognizer(model, SAMPLE_RATE)
                : new Recognizer(model, SAMPLE_RATE, speaker);
        commands = new Recognizer(model, SAMPLE_RATE, COMMAND_GRAMMAR);
    }

    /** Returns null while there is nothing to report. */
    public Event feed(short[] data, int length) {
        return awake ? listenForCommand(data, length) : listenForWakeWord(data, length);
    }

    /** Listen for another command without needing the wake word. */
    public void listenAgain() {
        wakeUp();
    }

    public void sleep() {
        awake = false;
        oneBreath = false;
        recentLength = 0;
        commandLength = 0;
        spotter.reset();
        full.reset();
        commands.reset();
        hint.setLength(0);
    }

    private Event listenForWakeWord(short[] data, int length) {
        remember(data, length);
        if (!spotter.acceptWaveForm(data, length)) {
            return null;
        }
        Event event = null;
        // contains, not startsWith: talk or TV just before "hi bro" lands in the same result.
        if (read(TEXT, spotter.getResult()).contains(WAKE_PREFIX)) {
            event = verify();
        }
        recentLength = 0;
        return event;
    }

    private Event verify() {
        String said = transcribeRecent(full);
        if (said.endsWith(" " + WAKE_PREFIX)) {
            return wakeUp();
        }
        for (String wake : ACCEPTED) {
            if (said.equals(wake)) {
                return wakeUp();
            }
            // "hi bro what time is it", said in one breath
            if (said.startsWith(wake + " ")) {
                return hearOneBreath();
            }
        }
        return null;
    }

    private Event wakeUp() {
        awake = true;
        oneBreath = false;
        commandLength = 0;
        full.reset();
        commands.reset();
        hint.setLength(0);
        return new Event(Type.WOKE, "", "");
    }

    // The sentence may still be going on, so replay what we have into the command
    // recognisers and carry on listening until the speaker pauses.
    private Event hearOneBreath() {
        int length = recentLength;
        wakeUp();
        oneBreath = true;
        for (int start = 0; start < length; start += CHUNK) {
            short[] piece = Arrays.copyOfRange(recent, start, Math.min(start + CHUNK, length));
            Event event = listenForCommand(piece, piece.length);
            if (event != null) {
                return event;
            }
        }
        return null;
    }

    private String transcribeRecent(Recognizer recognizer) {
        recognizer.reset();
        StringBuilder said = new StringBuilder();
        for (int start = 0; start < recentLength; start += CHUNK) {
            short[] piece = Arrays.copyOfRange(recent, start, Math.min(start + CHUNK, recentLength));
            if (recognizer.acceptWaveForm(piece, piece.length)) {
                said.append(' ').append(read(TEXT, recognizer.getResult()));
            }
        }
        said.append(' ').append(read(TEXT, recognizer.getFinalResult()));
        return tidy(said);
    }

    private static String tidy(CharSequence text) {
        return text.toString().trim().replaceAll("\\s+", " ");
    }

    private Event listenForCommand(short[] data, int length) {
        commandLength += length;
        if (commands.acceptWaveForm(data, length)) {
            hint.append(' ').append(read(TEXT, commands.getResult()));
        }
        boolean finished = full.acceptWaveForm(data, length);
        String json = finished ? full.getResult() : "";
        if (!finished && commandLength >= COMMAND_LIMIT) {
            json = full.getFinalResult();
        }
        String heard = read(TEXT, json);
        if (!isNoise(heard)) {
            hint.append(' ').append(read(TEXT, commands.getFinalResult()));
            String second = tidy(hint);
            if (oneBreath) {
                heard = WAKE_AT_START.matcher(heard).replaceFirst("");
                second = WAKE_AT_START.matcher(second).replaceFirst("");
                if (isNoise(heard)) {
                    return wakeUp(); // it was only "hi bro" after all
                }
            }
            sleep();
            Event event = new Event(Type.COMMAND, heard, second);
            addVoice(event, json);
            return event;
        }
        boolean quiet = commandLength >= SILENCE_LIMIT
                && isNoise(read(PARTIAL, full.getPartialResult()));
        if (quiet || commandLength >= COMMAND_LIMIT) {
            sleep();
            return new Event(Type.TIMEOUT, "", "");
        }
        return null;
    }

    private static void addVoice(Event event, String json) {
        String numbers = read(SPK, json);
        String frames = read(SPK_FRAMES, json);
        if (numbers.isEmpty() || frames.isEmpty()) {
            return;
        }
        String[] parts = numbers.split(",");
        float[] voice = new float[parts.length];
        for (int i = 0; i < parts.length; i++) {
            voice[i] = Float.parseFloat(parts[i].trim());
        }
        event.voice = voice;
        event.voiceFrames = Integer.parseInt(frames);
    }

    // The small model often turns a cough or a click into one of these.
    private static boolean isNoise(String text) {
        return text.isEmpty() || text.equals("the") || text.equals("huh") || text.equals("a");
    }

    private void remember(short[] data, int length) {
        int keep = Math.min(length, recent.length);
        int overflow = recentLength + keep - recent.length;
        if (overflow > 0) {
            System.arraycopy(recent, overflow, recent, 0, recentLength - overflow);
            recentLength -= overflow;
        }
        System.arraycopy(data, length - keep, recent, recentLength, keep);
        recentLength += keep;
    }

    private static String read(Pattern pattern, String json) {
        Matcher matcher = pattern.matcher(json);
        return matcher.find() ? matcher.group(1).trim() : "";
    }

    @Override
    public void close() {
        spotter.close();
        full.close();
        commands.close();
    }
}
