#!/usr/bin/env python3
"""Check GPT-Live session lifecycle through real SIP and RTP."""
import argparse
import json
from time import monotonic
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from phone import Phone, sessions, wait_until


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--expanded", action="store_true")
    parser.add_argument("--through-switch", action="store_true")
    parser.add_argument("sip", type=int)
    parser.add_argument("http", type=int)
    parser.add_argument("fixture", type=int)
    args = parser.parse_args()
    target = ("127.0.0.1", args.sip)
    fixture = f"http://127.0.0.1:{args.fixture}"
    http = f"http://127.0.0.1:{args.http}"

    def scenario(name):
        with urlopen(Request(f"{fixture}/scenario/{name}", method="POST"), timeout=2):
            pass

    def evidence():
        with urlopen(f"{fixture}/evidence", timeout=2) as response:
            return json.load(response)

    with Phone(target, "9900") as left, Phone(target, "9900", codec="PCMA") as right:
        wait_until(lambda: len(sessions(http)) == 2, "expected two independent gateway calls")
        active = sessions(http)
        left.speak()
        right.speak()
        for session_id in active:
            request = Request(f"{http}/v1/sessions/{session_id}/interrupt", method="POST")
            try:
                with urlopen(request, timeout=2):
                    raise AssertionError("Live accepted an unsupported external interrupt")
            except HTTPError as error:
                with error:
                    assert error.code == 409, error.code
                    assert json.load(error) == {"error": "live_interrupt_unsupported"}
        assert all(session["generation"] == 1 for session in sessions(http).values())
        left_tones = left.hear(1.4)
        right_tones = right.hear(1.4)
        assert len(left_tones) >= 8 and len(right_tones) >= 8, (left_tones, right_tones)
        assert all(abs(tone - 800) <= 75 for tone in left_tones), left_tones
        assert all(abs(tone - 1100) <= 75 for tone in right_tones), right_tones
    wait_until(lambda: evidence()["closed"] == 2 and not sessions(http), "both calls should finalize and release")
    assert evidence()["audio_calls"] == 2, evidence()
    print("PASS: Live returns 409 for external interrupts, preserves both PCMU/PCMA calls and finalizes normally")

    if not args.through_switch:
        previous = evidence()["silent_frames"]
        with Phone(target, "9900", send_media=False):
            wait_until(lambda: evidence()["silent_frames"] >= previous + 12,
                       "Live must receive silence at 24 kHz even without incoming RTP")
        wait_until(lambda: evidence()["closed"] == 3 and not sessions(http), "silent call must also finalize")
        print("PASS: fixed-rate silence while caller sends no RTP")

    scenario("disconnect")
    with Phone(target, "9900") as caller:
        caller.accept_remote_hangup()
    wait_until(lambda: not sessions(http), "unexpected cloud close must release the call")
    print("PASS: unexpected cloud disconnect propagated as SIP BYE")

    if not args.through_switch:
        scenario("reject")
        with Phone(target, "9900", answer_status=503):
            pass
        wait_until(lambda: not sessions(http), "rejected startup must release the call")
        print("PASS: Live startup rejection surfaced as SIP 503")
        if args.expanded:
            scenario("timeout")
            started = monotonic()
            with Phone(target, "9900", answer_status=503, response_timeout=14):
                pass
            assert 9 <= monotonic() - started < 14
            wait_until(lambda: not sessions(http), "timed-out startup must release the call")
            print("PASS: startup timeout surfaced as SIP 503 and released the call")


if __name__ == "__main__":
    main()
