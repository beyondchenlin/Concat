# SPDX-License-Identifier: AGPL-3.0-or-later
"""Standalone desktop controller for the optional BK CUT LAN relay."""
import os
from pathlib import Path
import secrets
import socket
import sys
import tempfile
import time
import tkinter as tk
from tkinter import ttk, messagebox

import qrcode
import lan
import relay

BG, CARD, FG, DIM, LIME = "#101014", "#24242b", "#fafafa", "#b8b8c4", "#c4fa00"
FONT = ("Microsoft YaHei UI", 10)


def addresses():
    result = []
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            try:
                address = str(lan.private_ip(info[4][0]))
                if address not in result:
                    result.append(address)
            except ValueError:
                continue
    except OSError:
        pass
    return result


def label(parent, text, color=FG, font=FONT):
    return tk.Label(parent, text=text, bg=BG, fg=color, font=font, anchor="w")


def button(parent, text, command, primary=False):
    return tk.Button(parent, text=text, command=command, font=FONT, bd=0,
                     bg=LIME if primary else CARD, fg=BG if primary else FG,
                     activebackground=FG, activeforeground=BG, padx=12, pady=5,
                     cursor="hand2", disabledforeground="#85858e")


def entry(parent, width):
    return tk.Entry(parent, width=width, bg=CARD, readonlybackground=CARD,
                    insertbackground=FG, fg=FG, font=("Consolas", 11), bd=5, relief="flat")


def display(field, text):
    field.configure(state="normal")
    field.delete(0, "end")
    field.insert(0, text)
    field.configure(state="readonly")


class Panel:
    def __init__(self, window, root):
        self.window, self.root = window, root
        self.servers, self.service = [], None
        self.invite = None
        window.title("BK CUT   ·   局域网同步")
        window.configure(bg=BG, padx=22, pady=18)
        window.protocol("WM_DELETE_WINDOW", self.close)
        label(window, "BK CUT    /    局域网同步", LIME, (FONT[0], 16, "bold")).pack(anchor="w")
        top = tk.Frame(window, bg=BG)
        top.pack(fill="x", pady=10)
        label(top, "本机网卡   ").pack(side="left")
        options = addresses()
        self.address = ttk.Combobox(top, values=options, width=19, font=FONT)
        if options:
            self.address.current(0)
        self.address.pack(side="left")
        self.start = button(top, "开启同步", self.toggle, True)
        self.start.pack(side="left", padx=10)
        self.discover = tk.BooleanVar(value=True)
        self.broadcast = self.option(top, "允许附近设备发现", self.discover)
        self.info = label(window, "请选择与手机同一网络的 IPv4 地址。关闭窗口会停止服务。", DIM)
        self.info.pack(anchor="w")

        body = tk.Frame(window, bg=BG)
        body.pack(fill="x", pady=14)
        self.qr = tk.Canvas(body, bg=CARD, width=292, height=292, highlightthickness=0)
        self.qr.pack(side="left")
        right = tk.Frame(body, bg=BG)
        right.pack(side="left", padx=(18, 0))
        self.new = button(right, "生成手机配对码", self.generate, True)
        self.new.pack(anchor="w")
        self.status = label(right, "", DIM)
        self.status.pack(anchor="w", pady=(6, 0))
        self.code = entry(right, 26)
        self.code.pack(anchor="w", pady=(4, 10))
        label(right, "手机确认申请后，输入手机上的 12 位核对码").pack(anchor="w")
        self.match = entry(right, 18)
        self.match.pack(anchor="w", pady=5)
        label(right, "默认允许读写全部个人工程。可额外授权", DIM).pack(anchor="w")
        grants = tk.Frame(right, bg=BG)
        grants.pack(anchor="w")
        self.grants = {}
        for kind, name in (("copies", "文案"), ("bgm", "BGM"), ("materials", "素材")):
            self.grants[kind] = tk.BooleanVar()
            self.option(grants, name, self.grants[kind])
        self.approve = button(right, "核对并允许", self.confirm)
        self.approve.pack(anchor="w", pady=(5, 0))

        bottom = tk.Frame(window, bg=BG)
        bottom.pack(fill="x")
        self.desktop = button(bottom, "生成本次电脑设备码", self.issue)
        self.desktop.pack(side="left")
        self.token = entry(bottom, 30)
        self.token.configure(show="•")
        self.token.pack(side="left", padx=8)
        self.visible = tk.BooleanVar()
        self.option(bottom, "显示", self.visible,
                    lambda: self.token.configure(show="" if self.visible.get() else "•"))
        label(window, "在电脑云同步中选「本机局域网中转」，显示并全选复制设备码。仅本次开启有效。", DIM).pack(anchor="w", pady=6)
        row = tk.Frame(window, bg=BG)
        row.pack(fill="x")
        label(row, "已授权手机    ").pack(side="left")
        self.devices = ttk.Combobox(row, state="readonly", width=23, font=FONT)
        self.devices.pack(side="left")
        self.revoke = button(row, "撤销所选授权", self.remove)
        self.revoke.pack(side="left", padx=10)
        self.reset()
        self.tick()

    def option(self, parent, text, variable, command=None):
        widget = tk.Checkbutton(parent, text=text, variable=variable, font=FONT, command=command,
                                fg=FG, bg=BG, selectcolor=CARD, activebackground=BG, activeforeground=LIME)
        widget.pack(side="left")
        return widget

    def toggle(self):
        if self.servers:
            self.stop()
            return
        try:
            ip = str(lan.private_ip(self.address.get().strip()))
            self.servers, self.pin = lan.start_local(self.root, ip)
        except (ValueError, OSError, relay.sqlite3.Error):
            messagebox.showerror("无法开启", "检查本机内网地址、数据目录及端口 17423 是否可用。")
            return
        note = "仅扫码或手填"
        if self.discover.get():
            try:
                self.service = lan.advertise(ip)
                note = "可在局域网发现"
            except Exception:
                note = "广播失败，可扫码"
        self.online(ip, note)

    def online(self, ip, note):
        self.origin = f"https://{ip}:{lan.PORT}"
        self.start.configure(text="停止同步")
        self.address.configure(state="disabled")
        self.broadcast.configure(state="disabled")
        self.info.configure(text=f"{self.origin}    ·    证书 {self.pin[:12]}    ·    {note}", fg=LIME)
        self.new.configure(state="normal")
        self.desktop.configure(state="normal")
        self.refresh()

    def refresh(self):
        with relay.connect(self.root) as db:
            names = [r[0] for r in db.execute(
                "SELECT label FROM device WHERE principal='paired-projects' ORDER BY rowid DESC")]
        self.devices.configure(values=names)
        self.devices.set(names[0] if names else "")
        self.revoke.configure(state="normal" if names else "disabled")

    def clear(self, message):
        self.invite = None
        self.qr.delete("all")
        self.qr.configure(bg=CARD)
        self.qr.create_text(146, 146, fill=DIM, font=FONT, text=message)
        self.match.delete(0, "end")
        self.status.configure(text="配对码有效期为 5 分钟")
        self.approve.configure(state="disabled")
        display(self.code, "")
        for grant in self.grants.values():
            grant.set(False)

    def reset(self):
        self.clear("开启后生成二维码")
        self.start.configure(text="开启同步")
        self.address.configure(state="normal")
        self.broadcast.configure(state="normal")
        for widget in (self.new, self.desktop, self.revoke):
            widget.configure(state="disabled")
        self.visible.set(False)
        self.token.configure(show="•")
        display(self.token, "")
        self.devices.configure(values=[])
        self.devices.set("")

    def issue(self):
        relay.revoke(self.root, ".local-desktop")
        display(self.token, relay.issue(self.root, ".local-desktop"))
        self.desktop.configure(state="disabled")

    def generate(self):
        self.clear("")
        name = "phone-" + secrets.token_hex(4)
        payload = relay.new_pairing(self.root, self.origin, name)
        payload.update(kind="bkcut-lan-sync", pin=self.pin)
        self.invite = name
        self.deadline = time.time() + 300
        display(self.code, payload["code"])
        matrix = qrcode.QRCode(border=4)
        matrix.add_data(relay.encode(payload))
        cells = matrix.get_matrix()
        size = 292 // len(cells)
        offset = (292 - size * len(cells)) // 2
        self.qr.configure(bg="white")
        for i, line in enumerate(cells):
            for j, bit in enumerate(line):
                if bit:
                    x, y = offset + j * size, offset + i * size
                    self.qr.create_rectangle(x, y, x + size, y + size, fill="black", outline="")

    def tick(self):
        if self.invite:
            left = int(self.deadline - time.time())
            # The Windows editor can also decide this invitation.
            with relay.connect(self.root) as db:
                approved = db.execute("SELECT 1 FROM device WHERE label=? AND principal='paired-projects'",
                                      (self.invite,)).fetchone()
                active = db.execute("SELECT 1 FROM pairing WHERE label=? AND expires>?",
                                    (self.invite, int(time.time()))).fetchone()
                pending = relay.pending_device(db)
            if approved:
                self.clear("已授权，请回到手机完成连接")
                self.refresh()
            elif left <= 0 or not active:
                self.clear("配对码已失效，请重新生成")
            else:
                ready = pending and pending["label"] == self.invite
                phase = "等待核对" if ready else "等待扫码"
                self.status.configure(text=f"{self.invite} · {phase} {left}s")
                self.approve.configure(state="normal" if ready else "disabled")
        self.window.after(900, self.tick)

    def confirm(self):
        try:
            relay.approve_local(self.root, self.invite, self.match.get().strip().lower(),
                                [k for k, v in self.grants.items() if v.get()])
        except relay.Refusal:
            messagebox.showerror("未授权", "请核对手机上的 12 位码，过期请重新扫码。")
            return
        self.clear("已授权，请回到手机完成连接")
        self.refresh()

    def remove(self):
        device = self.devices.get()
        if device and messagebox.askyesno("撤销授权", f"立即停止 {device} 的后续访问？"):
            relay.revoke(self.root, device)
            self.refresh()

    def stop(self):
        try:
            lan.stop_local(self.root, self.servers, self.service)
        finally:
            self.servers, self.service = [], None
            self.reset()
            self.info.configure(text="已停止。手机授权保留，临时电脑设备码已失效。", fg=DIM)

    def close(self):
        if self.servers:
            self.stop()
        self.window.destroy()


def smoke(window, root):
    import zeroconf, ifaddr
    window.withdraw()
    relay.initialize(root)
    panel = Panel(window, root)
    _, panel.pin = lan.identity(root, "192.168.1.2")
    panel.online("192.168.1.2", "测试")
    panel.issue()
    panel.generate()
    window.update_idletasks()
    assert len(panel.qr.find_all()) > 100 and len(panel.token.get()) == 64
    with relay.connect(root, True) as db:
        relay.claim_pairing(db, relay.encode(dict(code=panel.code.get(), digest=relay.sha(b"fixture"))))
        panel.match.insert(0, relay.pending_device(db)["check"])
    panel.grants["copies"].set(True)
    panel.confirm()
    assert panel.devices.get().startswith("phone-")
    for approved in (False, True):
        panel.generate()
        name = panel.invite
        with relay.connect(root, True) as db:
            relay.claim_pairing(db, relay.encode(dict(code=panel.code.get(), digest=relay.sha(b"fixture2"))))
            relay.decide_pairing(db, dict(request=relay.pending_device(db)["request"], approve=approved))
        panel.tick()
        assert not panel.invite and (panel.devices.get() == name) == approved
        if approved:
            relay.revoke(root, name)
    lan.reset_session(root)
    with relay.connect(root) as db:
        assert db.execute("SELECT kind FROM library_grant").fetchall() == [("copies",)]
        assert db.execute("SELECT count(*) FROM device").fetchone() == (1,)
    panel.close()


if __name__ == "__main__":
    os.umask(0o077)
    window = tk.Tk()
    if "--smoke" in sys.argv:
        with tempfile.TemporaryDirectory() as path:
            smoke(window, Path(path))
    else:
        Panel(window, Path(os.getenv("LOCALAPPDATA", Path.home())) / "BK-CUT-LAN")
        window.mainloop()
