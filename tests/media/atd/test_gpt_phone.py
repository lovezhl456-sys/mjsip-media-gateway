"""合成时钟和 G.711 数据回归。运行方式为在 tests/media 下执行 python3.12 -B -m unittest atd.test_gpt_phone。"""
import audioop
import collections
import io
import json
import math
import struct
from pathlib import Path
import sys
import tempfile
import time
import unittest
from unittest.mock import patch
import wave

from phone import tone_frequency
from atd.phone_evidence import assess, relative, trace_line
from atd.phone_samples import manifest, sample
from atd_gpt_phone import Capture, ProbeLog, allowed_destination, main, policy_metadata


def speech(ms):
    return (b"\x00\x18"*4 + b"\x00\xe8"*4) * ms


def silence(ms):
    return bytes(ms*16)


def make_file(path, pcm, right=None):
    with wave.open(str(path), "wb") as audio:
        audio.setparams((1 if right is None else 2, 2, 8000, 0, "NONE", "not compressed"))
        if right is not None:
            pcm = audioop.add(audioop.tostereo(pcm, 2, 1, 0), audioop.tostereo(right, 2, 0, 1), 2)
        audio.writeframes(pcm)


def probes(rows, window=2000):
    events = []
    for ms, kind, owner in rows:
        event = trace_line(f"ATD_PROBE a1b2c3d4 {1_000_000_000 + ms*1_000_000} {kind} {owner} 1 2")
        events.append(event)
    return relative(events, 1_000_000_000, window)


EARLY = [(500, "commit_final", 1), (750, "release", 1), (821, "first_content", 1),
         (1120, "queue_cleared", 1), (1130, "cancel", 1)]
LATER = [(1350, "draft", 2), (1440, "commit_draft", 2), (1441, "draft_reuse", 2),
         (1620, "release", 2), (1650, "first_content", 2), (1690, "response_complete", 2)]


class MarkerToneTest(unittest.TestCase):
    def test_frequency_is_measured_over_the_audible_part_of_the_packet(self):
        for codec, encode in (("PCMA", audioop.lin2alaw), ("PCMU", audioop.lin2ulaw)):
            for hz in (350, 475, 725, 975, 1600, 2000, 2200, 3200):
                for left, right in ((20, 0), (0, 80), (0, 0)):
                    pcm = [100*(-1)**k for k in range(left)]
                    pcm += [int(9000*math.sin(k*math.tau*hz/8000)) for k in range(160-left-right)]
                    pcm += [0]*right
                    measured = tone_frequency(encode(struct.pack("<160h", *pcm), 2), codec)
                    self.assertLessEqual(abs(measured-hz), 60, (codec,hz,left,right,measured))

    def test_two_khz_tone_and_signed_silence_are_distinct(self):
        for codec, encode in (("PCMA", audioop.lin2alaw), ("PCMU", audioop.lin2ulaw)):
            signal = encode(b"\0\0\x10\x27\0\0\xf0\xd8" * 40, 2)
            self.assertEqual(len(set(signal)), 3)
            self.assertLessEqual(abs(2000 - tone_frequency(signal, codec)), 25)
            for quiet in (b"\0\0" * 160, b"\xff\xff\x01\0" * 80, b"\x10\x27" * 160):
                self.assertIsNone(tone_frequency(encode(quiet, 2), codec))


class PhoneSampleTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.folder = Path(directory.name)
        self.full = silence(200)+speech(280)+silence(520)+speech(300)
        make_file(self.folder/"call.wav", self.full)
        self.row = dict(id="case-1", wav="call.wav", cue_ms=1000, end_ms=1300, window_ms=2000)
        self.item = sample(self.row, self.folder)
        self.tx = [(k*20, self.item.encoded[k*160:(k+1)*160]) for k in range(self.item.frames)]

    def media(self, intervals, codec="PCMA"):
        encode = audioop.lin2alaw if codec == "PCMA" else audioop.lin2ulaw
        data = encode(speech(20), 2)
        times = [t for start, end in intervals for t in range(start, end, 20)]
        return [(t, (65534+i) % 65536, i*160, data) for i, t in enumerate(times)]

    def test_source_hash_and_timing_do_not_depend_on_the_codec_or_receiver(self):
        make_file(self.folder/"first.wav", speech(280))
        make_file(self.folder/"second.wav", speech(300))
        separate = dict(self.row, first_wav="first.wav", second_wav="second.wav",
                        first_at_ms=200, second_at_ms=1000)
        del separate["wav"]
        for codec in ("PCMA", "PCMU"):
            item = sample(separate, self.folder, codec)
            self.assertEqual(item.summary()["input"], self.item.summary()["input"])
            self.assertEqual(item.frames, 100)
            capture = Capture(item)
            queue = collections.deque()
            capture.sent(.8, bytes(160))
            capture.arm(queue)
            capture.sent(.98, bytes(160))
            self.assertEqual(len(queue), 100)
            for i, (_, frame, _) in enumerate(queue):
                capture.sent(1+i*.02, frame)
            self.assertEqual(capture.tx[50][0], 1000)
            self.assertEqual(b"".join(d for t, d in capture.tx), item.encoded)
            result, _ = assess(item, capture.tx, self.media([(820,1120),(1640,1900)],codec),
                               probes(EARLY+LATER+[(1900,"done",2)]))
            self.assertEqual(result["followup_start_ms"], 1000)
            self.assertEqual(result["voice"], 340)
            self.assertEqual(result["tail"], 120)
            self.assertTrue(result["overlap"])
            self.assertEqual(result["request_ms"], 50)
            self.assertEqual(result["content_ms"], 350)
            self.assertEqual(result["second_turn"]["commit_to_content_ms"], 210)
            self.assertEqual(result["issues"], [])
            self.assertTrue(result["done"])
            self.assertEqual(result["gaps"], 0)

    def test_derives_first_and_last_user_samples_from_real_pacing(self):
        sent = [(t + (30 if t >= 1000 else 0), data) for t, data in self.tx]
        result, _ = assess(self.item, sent, self.media([(840,1140),(1640,1900)]),
                           probes(EARLY+LATER+[(1930, "done", 2)]))
        self.assertEqual(result["cue_sent_ms"], 1030)
        self.assertEqual(result["followup_end_ms"], 1330)
        self.assertEqual((result["voice"],result["voice_actual_ms"]), (340,310))
        self.assertEqual((result["tail"],result["tail_actual_ms"]), (140,110))

    def test_old_voice_after_question_is_not_counted_as_new_answer(self):
        result, _ = assess(self.item, self.tx, self.media([(840,1120),(1390,1510),(1640,1900)]),
                           probes(EARLY+LATER))
        self.assertEqual(result["old_end_ms"], 1510)
        self.assertEqual(result["voice"], 340)
        self.assertFalse(result["done"])
        self.assertEqual(result["playback"], "truncated")

    def test_extension_never_changes_formal_latency_or_playback_status(self):
        received = self.media([(820,1120),(1640,2500)])
        events = probes(EARLY+LATER+[(2510,"done",2)])
        before, _ = assess(self.item, self.tx, received, events)
        after, wav = assess(self.item, self.tx, received, events, 6000)
        for name in ("voice","tail","first_turn","second_turn","overlap","received","playback","done","gaps"):
            self.assertEqual(before[name], after[name])
        self.assertFalse(after["done"])
        self.assertTrue(after["done_extended"])
        self.assertEqual(after["extended"]["done_at_ms"], 2510)
        self.assertEqual(after["received"][-1][-1], 2000)
        with wave.open(io.BytesIO(wav)) as audio:
            self.assertEqual(audio.getnframes(), 64000)
            self.assertEqual(audio.getnchannels(), 2)
            pcm = audio.readframes(64000)
            self.assertGreater(audioop.rms(audioop.tomono(pcm, 2, 1, 0), 2), 100)
            self.assertGreater(audioop.rms(audioop.tomono(pcm, 2, 0, 1), 2), 100)

    def test_late_answer_cannot_hide_missing_followup_at_cutoff(self):
        events = probes(EARLY+LATER[:3]+[(2080,"release",2),(2100,"first_content",2),(2500,"done",2)])
        result, _ = assess(self.item, self.tx, self.media([(820,1100),(2100,2460)]), events, 6000)
        self.assertIsNone(result["voice"])
        self.assertIsNone(result["content_ms"])
        self.assertIn("missing_followup_voice",result["issues"])
        self.assertTrue(result["done_extended"])

    def test_unanswered_first_turn_cannot_be_mislabelled_as_a_barge_in(self):
        for initial in ([],[(500,"commit_final",1)]):
            result, _ = assess(self.item, self.tx, self.media([(1640,1900)]), probes(initial+LATER))
            self.assertIsNone(result["old_end_ms"])
            self.assertIsNone(result["tail"])
            self.assertEqual(result["voice"], 340)
            self.assertIn("missing_first_voice",result["issues"])
            self.assertFalse(result["overlap"])

    def test_first_question_committed_after_barge_in_is_not_a_second_answer(self):
        events = probes([(300, "turn_start", 1), (1300, "commit_final", 1), (1350, "release", 1)])
        result, _ = assess(self.item, self.tx, self.media([(1410,1600)]), events)
        self.assertIsNone(result["voice"])
        self.assertEqual(result["initial"], 1)
        self.assertIn("missing_followup_commit",result["issues"])

    def test_failure_notice_remains_in_wav_without_being_counted_as_a_spoken_answer(self):
        events = probes(EARLY+LATER[:3]+[(1520,"notice_requested",2),(1580,"notice_first_sent",2)])
        result, _ = assess(self.item, self.tx, self.media([(820,1120),(1600,1820)]), events)
        self.assertIsNone(result["voice"])
        self.assertEqual(result["old_end_ms"],1120)
        self.assertEqual(result["received"][-1],[1600,1820])
        self.assertIn("engine_failure", result["issues"])

    def test_actual_pause_at_interruption_is_not_real_overlap(self):
        result, _ = assess(self.item, self.tx, self.media([(820,960),(1050,1120),(1650,1870)]),
                           probes(EARLY+LATER))
        self.assertFalse(result["overlap"])
        self.assertTrue(result["overlap_merged"])
        self.assertIn("no_actual_overlap",result["issues"])

    def test_rejects_duplicate_trials_invalid_timestamps_and_truncated_source(self):
        path = self.folder/"manifest.jsonl"
        path.write_text((json.dumps(self.row)+"\n")*2)
        with self.assertRaises(ValueError):
            manifest(path)
        for bad in (dict(id="../bad"),dict(window_ms=1300),dict(codec="bad"),dict(cue_ms=True),
                    dict(cue_ms=0),dict(cue_ms=980,end_ms=1020,window_ms=1100)):
            with self.assertRaises(ValueError):
                sample(dict(self.row, **bad), self.folder)
        make_file(self.folder/"stereo.wav", self.full, speech(1300))
        self.assertEqual(sample(dict(self.row,wav="stereo.wav"), self.folder).raw,self.item.raw)
        with self.assertRaises(ValueError):
            allowed_destination(Path(__file__).resolve().parent)

    def test_probe_cursor_filters_older_calls_partial_lines_and_unrelated_log_data(self):
        path = self.folder/"fixture.log"
        path.write_text("ATD_PROBE 78542345 100 ready 0 0 0\n")
        sink = ProbeLog(path)
        with path.open("a") as target:
            target.write("ordinary log row\nATD_PROBE 12345678 110 ready 0")
        self.assertFalse(sink.ready())
        with path.open("a") as target:
            target.write(" 0 0\nATD_PROBE 78542345 130 failed 0 0 0\n")
            target.write("ATD_TIMING 12345678 170 synthesis 2 860 890 run_us=24000 queue_us=120\n")
        self.assertTrue(sink.ready())
        self.assertEqual(len(sink.read()),2)
        self.assertEqual(sink.read()[-1]["fields"]["run_us"],24000)
        self.assertIsNone(trace_line("ATD_PROBE 12345678 140 done 1 0 0 extra"))
        path.write_text("-Dmjsip.atd.replyHead=true -Dtest.omit=example")
        self.assertEqual(policy_metadata(path)["args"],["-Dmjsip.atd.replyHead=true"])

    def test_entry_with_fake_phone_produces_distinct_formal_and_extended_records(self):
        path = self.folder/"cases.jsonl"
        log = self.folder/"fixture.log"
        out = self.folder/"result"
        path.write_text(json.dumps(self.row)+"\n")
        log.write_text("")
        origin = time.monotonic_ns()+40_000_000
        args = ["atd_gpt_phone.py", "--arm", "test", "--sip-port", "18121", "--http-port", "18122",
                "--manifest", str(path), "--log", str(log), "--out", str(out), "--extend-ms", "6000"]

        def collect(capture, _phone):
            capture.first_ns = origin
            capture.tx = self.tx
            capture.rx = self.media([(820,1120),(1640,2500)])
            capture.finished = True
            with log.open("a") as target:
                for ms, kind, owner in EARLY + LATER + [(2510, "done", 2)]:
                    target.write(f"ATD_PROBE abc12345 {origin+ms*1_000_000} {kind} {owner} 0 0\n")

        def connect():
            log.write_text(f"ATD_PROBE abc12345 {time.monotonic_ns()} ready 0 0 0\n")
            return phone.return_value

        def fake_local(_port, route):
            if route == "/health":
                return dict(protocol="atd-detector/1", ok=True, sessions=0, draining=False)
            return [] if route == "/v1/sessions" else 200

        with patch.object(sys, "argv", args), patch("atd_gpt_phone.local", side_effect=fake_local), \
                patch("atd_gpt_phone.Phone") as phone, patch.object(Capture,"collect",collect), \
                patch("builtins.print"):
            phone.return_value.__enter__.side_effect = connect
            phone.return_value.__exit__.return_value = False
            self.assertEqual(main(), 0)
            phone.assert_called_once()
        report = json.loads((out/"results.jsonl").read_text())
        self.assertEqual(report, json.loads((out/"case-1-test-PCMA.json").read_text()))
        self.assertTrue(report["done_extended"])
        self.assertFalse(report["done"])
        self.assertTrue(report["released"])
        self.assertFalse(report["failures"])
        self.assertTrue((out/report["wav"]).exists())


if __name__ == "__main__":
    unittest.main()
