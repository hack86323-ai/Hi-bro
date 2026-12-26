"""The assistant's brain: turns a spoken sentence into a reply and a phone action.

Only the standard library is used, so you can also try it on a computer:
    python brain.py
Add your own commands in `handle_command`.
"""

import collections
import datetime
import json
import re
import urllib.error
import urllib.parse
import urllib.request

DEFAULT_MODEL = "gemini-3.5-flash-lite"

UNITS = ["zero", "one", "two", "three", "four", "five", "six", "seven", "eight",
         "nine", "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen",
         "sixteen", "seventeen", "eighteen", "nineteen"]
TENS = {"twenty": 20, "thirty": 30, "forty": 40, "fifty": 50, "sixty": 60,
        "seventy": 70, "eighty": 80, "ninety": 90}

# How the speech model tends to write some app names.
APP_ALIASES = {
    "what's app": "whatsapp", "what's up": "whatsapp", "whats app": "whatsapp",
    "what's it": "whatsapp", "what sap": "whatsapp", "phone pay": "phonepe", "you tube": "youtube", "insta gram": "instagram",
    "g mail": "gmail", "google maps": "maps", "chat g p t": "chatgpt",
}

_history = collections.deque(maxlen=3)


def reply(say, action="none", **extra):
    return dict(say=say, action=action, **extra)


def unclear(say):
    """We know which command it was, but part of it was not heard properly."""
    return reply(say, understood=False)


def words_to_number(text):
    """'twenty five' -> 25, 'a hundred and ten' -> 110, '7' -> 7, else None."""
    words = [w for w in text.replace("-", " ").split() if w != "and"]
    if not words:
        return None
    if len(words) == 1 and words[0].isdigit():
        return int(words[0])
    total = 0
    last = None
    for word in words:
        if word in ("a", "an") and last is None:
            total, last = 1, "article"
        elif word == "hundred" and last in ("unit", "article"):
            total, last = total * 100, "hundred"
        elif word in TENS and last in (None, "hundred"):
            total, last = total + TENS[word], "tens"
        elif word in UNITS:
            value = UNITS.index(word)
            if last in (None, "hundred") or (last == "tens" and 0 < value < 10):
                total, last = total + value, "unit"
            else:
                return None
        else:
            return None
    return total


def parse_duration(text):
    """'one hour and thirty minutes' -> 5400 seconds, or None."""
    text = text.replace("half an hour", "thirty minutes")
    text = text.replace("half a minute", "thirty seconds")
    sizes = {"hour": 3600, "minute": 60, "second": 1}
    parts = re.split(r"\b(hour|minute|second)s?\b", text)
    if len(parts) < 3 or parts[-1].strip():
        return None
    seconds = 0
    for amount, unit in zip(parts[0:-1:2], parts[1::2]):
        number = words_to_number(re.sub(r"^and ", "", amount.strip()))
        if number is None:
            return None
        seconds += number * sizes[unit]
    return seconds or None


def parse_clock(text, now):
    """'six thirty p m' -> (18, 30). Without am/pm, picks the next such time."""
    text = re.sub(r"\b([ap]) ?\.? ?m\b\.?", r"\1m", text)
    half = None
    match = re.search(r"\b(am|in the morning)\b", text)
    if match:
        half = "am"
    elif re.search(r"\b(pm|in the evening|in the afternoon|at night|tonight)\b", text):
        half = "pm"
    text = re.sub(r"\b(am|pm|in the morning|in the evening|in the afternoon|at night|"
                  r"tonight|tomorrow|o'clock|o clock|o' clock)\b", "", text)
    words = text.replace(":", " ").split()
    if not words:
        return None

    offset = 0
    for phrase, minutes in (("half past", 30), ("quarter past", 15), ("quarter to", -15)):
        if " ".join(words[:2]) == phrase:
            offset, words = minutes, words[2:]
            break

    hour = words_to_number(words[0]) if words else None
    if hour is None or hour > 23:
        return None
    rest = words[1:]
    minute = 0
    if rest:
        if rest[0] in ("oh", "o") and len(rest) > 1:
            rest = rest[1:]
        minute = words_to_number(" ".join(rest))
        if minute is None or minute > 59:
            return None

    if offset < 0:
        hour, minute = hour - 1, 60 + offset
    elif offset:
        minute = offset

    if half == "pm" and hour < 12:
        hour += 12
    elif half == "am" and hour == 12:
        hour = 0
    elif half is None and 1 <= hour <= 12:
        def minutes_away(candidate):
            return (candidate * 60 + minute - now.hour * 60 - now.minute - 1) % 1440
        hour = min((hour % 12, hour % 12 + 12), key=minutes_away)
    return hour % 24, minute


def parse_digits(text):
    """'nine eight double seven' -> '9877', or None if it is not a number."""
    digits, repeat = "", 1
    for word in text.split():
        if word in ("double", "triple"):
            repeat = 2 if word == "double" else 3
            continue
        if word in ("oh", "o"):
            value = "0"
        elif word in UNITS[:10]:
            value = str(UNITS.index(word))
        elif word.isdigit():
            value = word
        else:
            return None
        digits += value * repeat
        repeat = 1
    return digits or None


def say_time(hour, minute):
    return "{}:{:02d} {}".format(hour % 12 or 12, minute, "AM" if hour < 12 else "PM")


def normalise(text):
    text = " ".join(text.lower().split())
    text = re.sub(r"^(?:(?:hi bro|hey|bro|please|can you|could you|will you) )+", "", text)
    return re.sub(r"(?: (?:please|bro|for me))+$", "", text)


def handle_command(text, now):
    """Return a reply for a built-in command, or None to ask the AI."""
    def full(pattern):
        return re.fullmatch(pattern, text)

    # ----- controlling the assistant itself -----
    if full(r"(stop listening|turn off|switch off|shut down|turn yourself off|go offline)"):
        return reply("Okay, turning the microphone off.", "shutdown")
    if full(r"(stop|cancel|never ?mind|nothing|go to sleep|no thanks?)"):
        return reply("Okay.")

    # ----- quick answers -----
    if full(r"(what time is it|what's the time|what is the time|tell me the time|the time)( now)?"):
        return reply("It's " + say_time(now.hour, now.minute) + ".")
    if full(r"(what's|what is|tell me)( the| today's)? (date|day)( today| is it)?|what day is (it|today)"):
        return reply(now.strftime("It's %A, %d %B %Y."))
    if full(r"(what's|what is|check)?( the| my)? ?battery( level| status| percentage)?"):
        return reply("Checking.", "battery")
    if full(r"(hello|hi|how are you|what's up)"):
        return reply("I'm good, bro. What can I do for you?")
    if full(r"who are you|what is your name|what's your name"):
        return reply("I'm Hi Bro, your voice assistant.")
    if full(r"what can you do|help"):
        return reply("I can tell the time, open apps, set alarms and timers, control the torch, "
                     "dial numbers, search, play videos, and answer questions.")

    # ----- phone controls -----
    torch = r"(?:torch|flashlight|flash light)"
    match = (full(r"(?:turn|switch) (on|off) (?:the |my )?" + torch)
             or full(r"(?:turn |switch )?(?:the |my )?" + torch + r" (on|off)")
             or full(r"(?:turn|switch) (?:the |my )?" + torch + r" (on|off)"))
    if match:
        on = match.group(1) == "on"
        return reply("Torch on." if on else "Torch off.", "torch", on=on)

    match = (full(r"(?:set |start |put )?(?:a |an )?timer (?:for |of )?(.+)")
             or full(r"(?:set |start |put )(?:a |an )?(.+?) timer"))
    if match:
        spoken = match.group(1)
        # "a five minute timer" -> "five minute"
        seconds = parse_duration(spoken)
        if seconds is None or seconds > 86400:
            return unclear("How long? Say, set a timer for five minutes.")
        return reply("Timer started for " + spoken + ".", "timer", seconds=seconds)

    match = full(r"(?:(?:set|put) (?:a |an |the )?alarm|wake me(?: up)?|alarm) (?:for |at )?(.+)")
    if match:
        clock = parse_clock(match.group(1), now)
        if clock is None:
            return unclear("What time? Say, set an alarm for six thirty a m.")
        hour, minute = clock
        return reply("Alarm set for " + say_time(hour, minute) + ".", "alarm",
                     hour=hour, minute=minute)

    match = full(r"(?:call|dial|phone) (.+)")
    if match:
        number = parse_digits(match.group(1))
        if number and len(number) >= 3:
            return reply("Opening the dialer with " + " ".join(number) + ".", "dial", number=number)
        return unclear("I can only dial numbers for now. Say call, then the digits.")

    if full(r"(?:open|launch|start) (?:the |my )?camera|take a (?:photo|picture|selfie)"):
        return reply("Opening the camera.", "camera")

    # ----- internet -----
    match = full(r"(?:navigate|take me|directions|give me directions) to (.+)")
    if match:
        return reply("Showing the way to " + match.group(1) + ".", "open_url",
                     url="https://www.google.com/maps/dir/?api=1&destination="
                         + urllib.parse.quote_plus(match.group(1)))
    match = full(r"(?:search|google)(?: google)?(?: for)? (.+)")
    if match:
        return reply("Searching for " + match.group(1) + ".", "open_url",
                     url="https://www.google.com/search?q="
                         + urllib.parse.quote_plus(match.group(1)))
    match = full(r"play (.+?)(?: on (?:youtube|you tube))?")
    if match:
        return reply("Here is " + match.group(1) + " on YouTube.", "open_url",
                     url="https://www.youtube.com/results?search_query="
                         + urllib.parse.quote_plus(match.group(1)))

    match = full(r"(?:open|launch|start) (?:the |my )?(.+)")
    if match:
        spoken = match.group(1)
        short = re.sub(r" app$", "", spoken)
        name = APP_ALIASES.get(spoken) or APP_ALIASES.get(short, short)
        return reply("Opening " + name + ".", "open_app", app=name)

    return None


def ask_ai(question, api_key, model, now):
    """Ask Gemini. Returns a sentence that is safe to read aloud."""
    if not api_key:
        return ("I don't know that one yet. Add a free Gemini API key in the app, "
                "and I can answer questions.")
    contents = []
    for asked, answered in _history:
        contents.append({"role": "user", "parts": [{"text": asked}]})
        contents.append({"role": "model", "parts": [{"text": answered}]})
    contents.append({"role": "user", "parts": [{"text": question}]})
    instruction = (
        "You are Hi Bro, a friendly voice assistant on an Android phone. Your answer is "
        "read aloud: reply in one to three short sentences, with no markdown, lists, links "
        "or emojis. The question comes from speech recognition and may contain mistakes. "
        "The local date and time is " + now.strftime("%A %d %B %Y, %H:%M") + ".")
    body = {"system_instruction": {"parts": [{"text": instruction}]}, "contents": contents}
    request = urllib.request.Request(
        "https://generativelanguage.googleapis.com/v1beta/models/"
        + urllib.parse.quote(model) + ":generateContent",
        data=json.dumps(body).encode("utf-8"),
        headers={"Content-Type": "application/json", "x-goog-api-key": api_key})
    try:
        with urllib.request.urlopen(request, timeout=20) as response:
            data = json.load(response)
        parts = data["candidates"][0]["content"]["parts"]
        answer = " ".join(p["text"] for p in parts if "text" in p and not p.get("thought"))
    except urllib.error.HTTPError as error:
        if error.code == 429:
            return "The free limit is used up for now. Try again later."
        if error.code == 404:
            return "That AI model was not found. Check the model name in the app."
        if error.code in (400, 401, 403):
            return "The AI service rejected the request. Check your API key in the app."
        return "The AI service has a problem right now."
    except (OSError, ValueError):
        return "I can't reach the internet right now."
    except (KeyError, IndexError, TypeError):
        return "I didn't get an answer for that."
    answer = " ".join(re.sub(r"[*_#`]", "", answer).split())
    if not answer:
        return "I didn't get an answer for that."
    _history.append((question, answer))
    return answer


def choose(text, hint, now):
    """Pick between free transcription and the command-words-only one."""
    command = normalise(text)
    result = handle_command(command, now)
    limited = normalise(hint)
    if limited and "[unk]" not in limited:
        second = handle_command(limited, now)
        if second is not None and (second.get("understood", True) or result is None):
            return limited, second
    return command, result


def handle(text, hint="", api_key="", model="", now=None):
    """Entry point used by the Android app. Returns a JSON string."""
    now = now or datetime.datetime.now()
    command, result = choose(text, hint, now)
    if result is None:
        result = reply(ask_ai(command, api_key.strip(), model.strip() or DEFAULT_MODEL, now))
    result.pop("understood", None)
    result["heard"] = command
    return json.dumps(result)


if __name__ == "__main__":
    import os
    while True:
        try:
            line = input("you> ")
        except (EOFError, KeyboardInterrupt):
            break
        print(handle(line, api_key=os.environ.get("GEMINI_API_KEY", "")))
