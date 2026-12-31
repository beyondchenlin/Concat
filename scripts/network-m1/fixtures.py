# SPDX-License-Identifier: AGPL-3.0-or-later
"""Isolated loopback fixtures, never run as the desktop service. No content logging."""
import datetime
import hashlib
import json
import pathlib
import ssl
import sys
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

window = pathlib.Path(sys.argv[1]).read_bytes()
assert len(window) == 176000
def sha(b):
    return hashlib.sha256(b).hexdigest().upper()

def context(port):
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "Emulator Test")])
    now = datetime.datetime.now(datetime.timezone.utc)
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
            .public_key(key.public_key()).serial_number(port)
            .not_valid_before(now-datetime.timedelta(days=1))
            .not_valid_after(now+datetime.timedelta(days=2)).sign(key, hashes.SHA256()))
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    with tempfile.TemporaryDirectory() as tmp:
        file = pathlib.Path(tmp)/'fixture.pem'
        file.write_bytes(cert.public_bytes(serialization.Encoding.PEM)+key.private_bytes(
            serialization.Encoding.PEM,serialization.PrivateFormat.PKCS8,serialization.NoEncryption()))
        ctx.load_cert_chain(file)
    return ctx

class Fixture(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def send(self, status, obj, short=False, hold=False):
        data = obj if isinstance(obj,bytes) else json.dumps(obj).encode()
        self.send_response(status)
        self.send_header('Content-Type','application/json')
        if status==302:
            self.send_header('Location','https://10.0.2.2:17501/forbidden')
        if not short:
            self.send_header('Content-Length',str(len(data)))
        self.end_headers()
        if hold:
            self.wfile.write(data[:4096])
            self.wfile.flush()
            time.sleep(40)
            return
        self.wfile.write(data[:10] if short else data)

    def do_POST(self):
        s = self.server
        port = s.server_port
        url = urlparse(self.path)
        body = self.rfile.read(int(self.headers.get('Content-Length',0)))
        if url.path=='/v1/info':
            return self.send(200,dict(version=1,name="Same Desktop"))
        if url.path=='/v1/pair':
            s.owner=json.loads(body)['digest']
            return self.send(200,dict(nonce='fixture'))
        auth=sha(self.headers.get('Authorization','')[7:].encode())
        if auth!=s.owner:
            print(port,'unexpected credential',flush=True)
            return self.send(401,{})
        if url.path=='/v1/capabilities':
            return self.send(200,dict(version=1,execution='desktop-local',tts=False,asr=True,voices=[]))
        if url.path=='/v1/jobs':
            args=parse_qs(url.query)
            rid=args['request'][0]
            if body[44:]!=window or rid in s.seen:
                print(port,'FAIL wrong window or duplicate POST',flush=True)
                return self.send(409,{})
            s.seen.add(rid)
            s.gets=s.acks=0
            payload=dict(text='service-'+str(port))
            if args['kind'][0]=='captions':
                timing='estimate' if port==17506 else 'original'
                payload['segments']=[dict(start=.4,end=1.2,text='窗外',timing=timing),
                                     dict(start=2.0,end=4.4,text='阳光',timing=timing)]
            if port==17509:
                payload['padding']='x'*8192
            s.data=json.dumps(payload).encode()
            manifest=dict(id=1, mime='application/json', bytes=len(s.data),sha256=sha(s.data))
            if port==17505:
                manifest['sha256']='0'*64
            if port==17508:
                manifest['bytes']=2**32+len(s.data)
            s.ticket=dict(jobId='00000000-0000-0000-0000-000000000001',requestId=rid,model='tiny',
                          kind=args['kind'][0],language='zh',state='ready',result=manifest)
            print(port,'single POST, selected window verified',flush=True)
            return self.send(200,s.ticket)
        if url.path.startswith('/v1/requests/') and url.path.endswith(s.ticket['requestId']):
            return self.send(200,s.ticket)
        if url.path.endswith('/results/1'):
            s.gets+=1
            print(port,'GET',s.gets,flush=True)
            if port==17507:
                return self.send(302,{})
            return self.send(200,s.data,port==17503 and s.gets==1,port==17509 and s.gets==1)
        if url.path.endswith('/ack'):
            s.acks+=1
            print(port,'ACK',s.acks,flush=True)
            if port==17504 and s.acks==1:
                self.close_connection=True
                return
            return self.send(200,{})
        print(port,'FAIL unexpected route',flush=True)
        return self.send(404,{})

    do_GET=do_POST

servers=[]
for port in range(17501,17510):
    server=ThreadingHTTPServer(('127.0.0.1',port),Fixture)
    server.owner=None
    server.seen=set()
    server.socket=context(port).wrap_socket(server.socket,server_side=True)
    servers.append(server)
    threading.Thread(target=server.serve_forever,daemon=True).start()
print("Ready",flush=True)
while not pathlib.Path(sys.argv[2]).exists():
    time.sleep(.5)
for server in servers:
    server.shutdown()
    server.server_close()
