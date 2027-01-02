# SPDX-License-Identifier: AGPL-3.0-or-later
import http.client
import importlib.util
import json
from pathlib import Path
import ssl
import tempfile
import unittest

import lan
import relay


class LocalSync(unittest.TestCase):
    def test_allow_only_private_v4(self):
        for host in ("127.0.0.1", "172.32.0.1", "0.0.0.0", "169.254.1.1", "example.org", "::1"):
            with self.assertRaises(ValueError):
                lan.private_ip(host)
        for host in ("10.0.0.1", "192.168.1.2", "172.31.0.3"):
            self.assertEqual(str(lan.private_ip(host)), host)

    @unittest.skipUnless(importlib.util.find_spec("cryptography"), "optional LAN dependencies")
    def test_tls_and_session_restart(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            relay.initialize(root)
            context, pin = lan.identity(root, "192.168.1.2")
            der = (root / "relay.der").read_bytes()
            self.assertEqual(pin, relay.sha(der).upper())
            self.assertEqual(lan.identity(root, "192.168.1.2")[1], pin)
            desktop = relay.issue(root, ".local-desktop")
            phone = "f" * 64
            invite = relay.new_pairing(root, "https://192.168.1.2:17423", "phone")
            with relay.connect(root, True) as db:
                relay.claim_pairing(db, relay.encode(dict(code=invite["code"], digest=relay.sha(phone.encode()))))
                code = relay.pending_device(db)["check"]
            relay.approve_local(root, "phone", code, ["copies"])
            relay.new_pairing(root, invite["gateway"], "another")
            server = lan.serve("127.0.0.1", context, relay.relay(root), port=0)
            def status(token, path=""):
                client = http.client.HTTPSConnection("127.0.0.1", server.server_port,
                    timeout=4, context=ssl.create_default_context(cadata=der))
                try:
                    client.request("GET", "/cloud/v1/projects" + path,
                                   headers={"Authorization": "Bearer " + token})
                    response = client.getresponse()
                    if response.status == 200:
                        json.loads(response.read())
                    return response.status
                finally:
                    client.close()
            try:
                self.assertEqual(status(desktop), 200)
                self.assertEqual(status(phone, "/library/copies"), 200)
                self.assertEqual(status(phone, "/library/materials"), 403)
                lan.reset_session(root)
                self.assertEqual(status(desktop), 401)
                self.assertEqual(status(phone), 200)
                with relay.connect(root) as db:
                    self.assertIsNone(db.execute("SELECT 1 FROM pairing").fetchone())
            finally:
                lan.stop_local(root, [server], None)
            self.assertNotEqual(lan.identity(root, "192.168.1.3")[1], pin)
