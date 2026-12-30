#!/usr/bin/env python3
"""Exercise Client delegate, single downlink and cancellation over SIP/RTP."""
import argparse
import json
from urllib.request import urlopen

from phone import Phone, sessions, wait_until


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--expanded", action="store_true")
    parser.add_argument("--through-switch", action="store_true")
    parser.add_argument("sip", type=int)
    parser.add_argument("http", type=int)
    parser.add_argument("fixture", type=int)
    args = parser.parse_args()
    sip = ("127.0.0.1", args.sip)
    http = f"http://127.0.0.1:{args.http}"

    def evidence():
        with urlopen(f"http://127.0.0.1:{args.fixture}/evidence", timeout=2) as response:
            return json.load(response)

    extension = "9900" if args.through_switch else "9903"
    with Phone(sip, extension) as left, Phone(sip, extension, codec="PCMA") as right:
        left.speak()
        right.speak()
        initial = left.hear(3, 950, 30)
        assert any(abs(tone - 550) <= 75 for tone in initial), initial
        assert sum(abs(tone - 950) <= 75 for tone in initial) >= 30, initial
        assert all(tone < 1800 for tone in initial), initial
        left.speak()
        changed = left.hear(2.9, 1550, 18)
        assert sum(abs(tone - 1550) <= 75 for tone in changed) >= 18, changed
        assert sum(abs(tone - 950) <= 75 for tone in changed) < 14, changed
        assert all(tone < 1800 for tone in changed), changed
        right_audio = right.hear(.65)
        assert any(abs(tone - 1250) <= 75 for tone in right_audio), right_audio
        assert all(abs(tone - 1550) > 75 for tone in right_audio), right_audio
        wait_until(lambda: evidence().get("agent_complete", 0) == 2, "expected two completed playbacks")
    wait_until(lambda: evidence().get("live_closed", 0) == 2 and not sessions(http), "expected call cleanup")
    result = evidence()
    assert not result.get("fixture_protocol_error") and not result.get("tts_active"), result
    assert result["luna"] == result["tts_done"] == result["agent_start"] == 3, result
    assert result["agent_interrupted"] == 1, result
    print("PASS: Client delegation with delayed transcript, deduplication, RTP handoff, cutover and two-call isolation")


if __name__ == "__main__":
    main()
