"""压测拨号器需要同时为 RTP 和相邻的 RTCP 留出端口。"""
import socket
import unittest
from unittest.mock import Mock, patch

from phone import Phone
from sip_live_load import LoadPhone


class PortPairTest(unittest.TestCase):
    def test_last_port_is_replaced_before_invite_and_old_socket_closed(self):
        phone = LoadPhone.__new__(LoadPhone)
        previous = Mock()
        previous.getsockname.return_value = ("127.0.0.1", 65535)
        phone.rtp = previous
        with patch.object(Phone, "invite", return_value="accepted") as send:
            self.assertEqual(phone.invite(), "accepted")
        try:
            previous.close.assert_called_once()
            send.assert_called_once()
            self.assertIsInstance(phone.rtp, socket.socket)
            self.assertLess(phone.rtp.getsockname()[1], 65535)
        finally:
            phone.rtp.close()
