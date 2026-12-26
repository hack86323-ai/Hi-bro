import datetime
import io
import json
import pathlib
import sys
import unittest
import urllib.error
from unittest import mock

sys.path.insert(0, str(pathlib.Path(__file__).parent.parent / "app/src/main/python"))
import brain  # noqa: E402

NOW = datetime.datetime(2026, 12, 26, 18, 0)


def ask(text, hint="", **kwargs):
    return json.loads(brain.handle(text, hint, now=NOW, **kwargs))


class Numbers(unittest.TestCase):
    def test_words(self):
        for spoken, number in [("zero", 0), ("twenty five", 25), ("a", 1), ("7", 7),
                               ("one hundred and ten", 110), ("a hundred", 100)]:
            self.assertEqual(brain.words_to_number(spoken), number, spoken)
        for spoken in ["", "banana", "five five", "twenty twelve"]:
            self.assertIsNone(brain.words_to_number(spoken), spoken)

    def test_durations(self):
        for spoken, seconds in [("five minutes", 300), ("a minute", 60), ("ninety seconds", 90),
                                ("one hour and thirty minutes", 5400),
                                ("half an hour", 1800), ("two hours", 7200)]:
            self.assertEqual(brain.parse_duration(spoken), seconds, spoken)
        for spoken in ["banana", "five", "five minutes please now"]:
            self.assertIsNone(brain.parse_duration(spoken), spoken)

    def test_clock(self):
        cases = {
            "six thirty a m": (6, 30), "six thirty am": (6, 30), "six p m": (18, 0),
            "twelve a m": (0, 0), "twelve p m": (12, 0), "seven o clock in the morning": (7, 0),
            "nine at night": (21, 0), "half past five p m": (17, 30),
            "quarter to seven a m": (6, 45), "six oh five a m": (6, 5),
            "eighteen forty five": (18, 45),
            # no am/pm: the next time it comes round (now is 18:00)
            "seven": (19, 0), "five": (5, 0), "six": (6, 0),
        }
        for spoken, clock in cases.items():
            self.assertEqual(brain.parse_clock(spoken, NOW), clock, spoken)
        for spoken in ["", "banana", "six seventy", "thirty"]:
            self.assertIsNone(brain.parse_clock(spoken, NOW), spoken)

    def test_digits(self):
        self.assertEqual(brain.parse_digits("nine eight double seven six"), "98776")
        self.assertEqual(brain.parse_digits("triple one oh two"), "11102")
        self.assertIsNone(brain.parse_digits("mom"))


class Commands(unittest.TestCase):
    def check(self, text, action, **expected):
        result = ask(text)
        self.assertEqual(result["action"], action, (text, result))
        for key, value in expected.items():
            self.assertEqual(result[key], value, (text, result))

    def test_actions(self):
        self.check("turn on the torch", "torch", on=True)
        self.check("flashlight off", "torch", on=False)
        self.check("set a timer for five minutes", "timer", seconds=300)
        self.check("set a ten minute timer", "timer", seconds=600)
        self.check("wake me up at six a m", "alarm", hour=6, minute=0)
        self.check("please open you tube", "open_app", app="youtube")
        self.check("open what's app", "open_app", app="whatsapp")
        self.check("open phone pay", "open_app", app="phonepe")
        self.check("open the maps app", "open_app", app="maps")
        self.check("open camera", "camera")
        self.check("call nine eight double seven six", "dial", number="98776")
        self.check("what is the battery level", "battery")
        self.check("stop listening", "shutdown")
        self.check("turn off", "shutdown")

    def test_replies(self):
        self.assertEqual(ask("what time is it")["say"], "It's 6:00 PM.")
        self.assertIn("Saturday, 26 December", ask("what's the date")["say"])

    def test_urls(self):
        self.assertTrue(ask("search for cricket score")["url"].endswith("q=cricket+score"))
        self.assertIn("youtube.com", ask("play old hindi songs")["url"])
        self.assertIn("destination=the+airport", ask("navigate to the airport")["url"])

    def test_second_opinion(self):
        self.assertEqual(ask("oh been worse up", "open what's app")["app"], "whatsapp")
        self.assertEqual(ask("tyler for five minutes",
                             "set a timer for five minutes")["seconds"], 300)
        # a half-heard second opinion must not beat a good transcription
        self.assertEqual(ask("set an alarm for six thirty am",
                             "set an alarm for six thirty m")["action"], "alarm")
        # questions must not be turned into commands
        self.assertIsNone(brain.choose("turn off the music", "turn off [unk]", NOW)[1])
        self.assertIsNone(brain.choose("what time is it in london",
                                       "what time is it [unk]", NOW)[1])


class Ai(unittest.TestCase):
    def setUp(self):
        brain._history.clear()

    def test_without_key(self):
        self.assertIn("API key", ask("tell me a joke")["say"])

    def test_answer_is_cleaned_and_remembered(self):
        body = {"candidates": [{"content": {"parts": [
            {"text": "thinking", "thought": True}, {"text": "**Paris** is the capital."}]}}]}

        def fake(request, timeout):
            self.assertIn("gemini-3.5-flash-lite:generateContent", request.full_url)
            self.assertEqual(request.get_header("X-goog-api-key"), "k")
            return io.BytesIO(json.dumps(body).encode())

        with mock.patch("urllib.request.urlopen", fake):
            result = ask("what is the capital of france", api_key="k")
        self.assertEqual(result["say"], "Paris is the capital.")
        self.assertEqual(len(brain._history), 1)

    def test_errors_become_sentences(self):
        for code, words in [(429, "limit"), (403, "API key"), (404, "model"), (500, "problem")]:
            error = urllib.error.HTTPError("u", code, "x", {}, None)
            with mock.patch("urllib.request.urlopen", side_effect=error):
                self.assertIn(words, ask("why", api_key="k")["say"])
        with mock.patch("urllib.request.urlopen", side_effect=urllib.error.URLError("x")):
            self.assertIn("internet", ask("why", api_key="k")["say"])


if __name__ == "__main__":
    unittest.main()
