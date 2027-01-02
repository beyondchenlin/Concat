# SPDX-License-Identifier: AGPL-3.0-or-later
"""Opt-in local project relay. The generation gateway and its grants are unrelated."""
import argparse
import datetime
import ipaddress
import os
from pathlib import Path
import ssl
import threading
from socketserver import ThreadingMixIn
from wsgiref.simple_server import WSGIRequestHandler, WSGIServer, make_server

import relay

PORT = 17423


def private_ip(value):
    ip = ipaddress.IPv4Address(value)
    if not any(ip in ipaddress.ip_network(s) for s in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")):
        raise ValueError("Select the computer's private Wi-Fi or Ethernet IPv4 address")
    return ip


def identity(root, address):
    from cryptography import x509
    from cryptography.hazmat.primitives import serialization as ser, hashes
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import NameOID, ExtendedKeyUsageOID
    names = [x509.IPAddress(private_ip(address)), x509.IPAddress(ipaddress.IPv4Address("127.0.0.1"))]
    key_path, cert_path = root/"relay.key", root/"relay.pem"
    now = datetime.datetime.now(datetime.timezone.utc)
    if key_path.exists():
        key = ser.load_pem_private_key(key_path.read_bytes(), password=None)
    else:
        key = ec.generate_private_key(ec.SECP256R1())
        with key_path.open("xb") as f:
            f.write(key.private_bytes(ser.Encoding.PEM,ser.PrivateFormat.PKCS8,ser.NoEncryption()))
    cert = x509.load_pem_x509_certificate(cert_path.read_bytes()) if cert_path.exists() else None
    if (not cert or cert.not_valid_after_utc <= now + datetime.timedelta(days=1) or
            names[0] not in cert.extensions.get_extension_for_class(x509.SubjectAlternativeName).value):
        name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "BK CUT Local Sync")])
        cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
                .public_key(key.public_key()).serial_number(x509.random_serial_number())
                .not_valid_before(now - datetime.timedelta(minutes=5)).not_valid_after(now + datetime.timedelta(days=365))
                .add_extension(x509.SubjectAlternativeName(names),critical=False)
                .add_extension(x509.BasicConstraints(ca=False,path_length=None),critical=True)
                .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]),critical=False)
                .sign(key,hashes.SHA256()))
        cert_path.write_bytes(cert.public_bytes(ser.Encoding.PEM))
    der = cert.public_bytes(ser.Encoding.DER)
    (root/"relay.der").write_bytes(der)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(cert_path,key_path)
    return context, relay.sha(der).upper()


class Server(ThreadingMixIn, WSGIServer):
    daemon_threads = True

    def get_request(self):
        sock, address = super().get_request()
        sock.settimeout(30)
        return sock, address

    def verify_request(self, request, address):
        try:
            return address[0] == "127.0.0.1" or bool(private_ip(address[0]))
        except ValueError:
            return False


class Handler(WSGIRequestHandler):
    def handle(self):
        try:
            super().handle()
        except (ssl.SSLError, ConnectionError, TimeoutError):
            # First-contact certificate discovery closes before any HTTP request.
            self.close_connection = True

    def log_message(self, *args):
        pass

    def address_string(self):
        return self.client_address[0]


def start_tls(server, context):
    server.socket = context.wrap_socket(server.socket,server_side=True,do_handshake_on_connect=False)
    threading.Thread(target=server.serve_forever,daemon=True).start()
    return server


def serve(host, context, app, port=PORT):
    return start_tls(make_server(host, port, app, Server, Handler), context)


def start_local(root, address):
    """Reserve both interfaces before rotating a certificate or a session."""
    address = str(private_ip(address))
    app = relay.relay(root)
    bound, started = [], []
    try:
        for host in ("127.0.0.1", address):
            bound.append(make_server(host, PORT, app, Server, Handler))
        relay.initialize(root)
        context, pin = identity(root, address)
        reset_session(root)
        for server in bound:
            started.append(start_tls(server, context))
        return started, pin
    except Exception:
        for server in started:
            server.shutdown()
        for server in bound:
            server.server_close()
        raise


def reset_session(root):
    relay.revoke(root, ".local-desktop")
    with relay.connect(root, True) as db:
        db.execute("DELETE FROM pairing")


def stop_local(root, servers, service):
    try:
        for server in servers:
            server.shutdown()
        reset_session(root)
    finally:
        for server in servers:
            server.server_close()
        if service:
            service.close()


def advertise(address):
    from zeroconf import ServiceInfo, Zeroconf
    import socket
    service = "_bkcut-sync._tcp.local."
    z = Zeroconf(interfaces=[address])
    try:
        z.register_service(ServiceInfo(service,"BK CUT "+address.replace(".","-")+"."+service,
                                       addresses=[socket.inet_aton(address)],port=PORT,
                                       server="bkcut-"+address.replace(".","-")+".local."))
    except Exception:
        z.close()
        raise
    return z


def main():
    import qrcode
    parser = argparse.ArgumentParser()
    parser.add_argument("address",type=private_ip)
    parser.add_argument("--directory",type=Path,default=Path(os.getenv("LOCALAPPDATA",Path.home()))/"BK-CUT-LAN")
    parser.add_argument("--no-discovery",action="store_true")
    args=parser.parse_args()
    address=str(args.address)
    root=args.directory
    os.umask(0o077)
    servers,pin=start_local(root,address)
    service=None
    try:
        if not args.no_discovery:
            try:
                service=advertise(address)
            except Exception:
                print("Discovery unavailable. QR pairing is still available.")
        print("BK CUT 局域网同步",address,PORT," · 证书",pin[:12])
        print("保持窗口打开。在 Windows 云同步选择本机中转。")
        print("输入 desktop 获取本次电脑设备码，pair 手机名 出码，approve 手机名 允许，revoke 手机名 撤销，quit 退出。")
        while True:
            cmd=input("> ").strip().split()
            try:
                if cmd==["quit"]:
                    break
                if cmd==["desktop"]:
                    relay.revoke(root,".local-desktop")
                    print(relay.issue(root,".local-desktop"))
                elif len(cmd)==2 and cmd[0]=="pair":
                    payload=relay.new_pairing(root,f"https://{address}:{PORT}",cmd[1])
                    payload.update(kind="bkcut-lan-sync",pin=pin)
                    qr=qrcode.QRCode(border=4)
                    qr.add_data(relay.encode(payload))
                    qr.print_ascii(invert=True)
                    print("5 分钟内扫码或选择附近电脑并输入",payload["code"],"· 证书",pin[:12])
                elif len(cmd)==2 and cmd[0]=="approve":
                    code=input("全部个人工程读写。输入手机上的 12 位核对码：").strip().lower()
                    kinds=input("额外授权哪些私人库？可输入 copies bgm materials，留空仅工程：").split()
                    relay.approve_local(root,cmd[1],code,kinds)
                    print("已批准")
                elif len(cmd)==2 and cmd[0]=="revoke":
                    print("已撤销" if relay.revoke(root,cmd[1]) else "无此授权")
                else:
                    print("desktop | pair phone | approve phone | revoke phone | quit")
            except (relay.Refusal,ValueError):
                print("未完成，请检查设备名、核对码、有效期及授权范围。")
    finally:
        stop_local(root,servers,service)


if __name__=="__main__":
    main()
