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
        label(right, "扫码确认后，手机可读写全部个人工程").pack(anchor="w")
        label(right, "仅限本人使用。需要同步其他内容时，出码前勾选", DIM).pack(anchor="w")
        grants = tk.Frame(right, bg=BG)
        grants.pack(anchor="w")
        self.grants = {}
        self.options = []
        for kind, name in (("copies", "文案"), ("bgm", "BGM"), ("materials", "素材")):
            self.grants[kind] = tk.BooleanVar()
            self.options.append(self.option(grants, name, self.grants[kind]))
        buttons = tk.Frame(right, bg=BG)
        buttons.pack(anchor="w", pady=(10, 0))
        self.new = button(buttons, "生成手机配对码", self.generate, True)
        self.new.pack(side="left")
        self.cancel = button(buttons, "取消配对码", self.cancel_invite)
        self.cancel.pack(side="left", padx=8)
        self.status = label(right, "", DIM)
        self.status.pack(anchor="w", pady=(6, 0))
        self.code = entry(right, 26)
        self.code.pack(anchor="w", pady=(4, 10))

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
        self.new.configure(text="生成手机配对码")
        self.cancel.configure(state="disabled")
        for widget in self.options:
            widget.configure(state="normal")
        self.status.configure(text="配对码有效期为 5 分钟")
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

    def cancel_invite(self):
        with relay.connect(self.root, True) as db:
            removed = db.execute("DELETE FROM pairing WHERE label=? AND expires>?",
                                 (self.invite, int(time.time()))).rowcount
            paired = db.execute("SELECT 1 FROM device WHERE label=? AND principal='paired-projects'",
                                (self.invite,)).fetchone()
        if paired:
            self.clear("手机已配对，断开请撤销授权")
        else:
            self.clear("已取消配对码" if removed else "配对码已失效")
        self.refresh()
        return bool(removed and not paired)

    def generate(self):
        kinds = [k for k, v in self.grants.items() if v.get()]
        if self.invite:
            # A phone can redeem the code before the next UI poll. Do not
            # silently issue another grant or hide the newly paired device.
            if not self.cancel_invite():
                return
            for kind in kinds:
                self.grants[kind].set(True)
        name = "phone-" + secrets.token_hex(4)
        payload = relay.new_pairing(self.root, self.origin, name, preauthorized=kinds)
        self.qr.delete("all")
        self.new.configure(text="重新生成")
        self.cancel.configure(state="normal")
        self.status.configure(text="请用手机扫码并确认 · 5 分钟内有效")
        for widget in self.options:
            widget.configure(state="disabled")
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
            with relay.connect(self.root) as db:
                approved = db.execute("SELECT 1 FROM device WHERE label=? AND principal='paired-projects'",
                                      (self.invite,)).fetchone()
                active = db.execute("SELECT 1 FROM pairing WHERE label=? AND expires>?",
                                    (self.invite, int(time.time()))).fetchone()
            if approved:
                self.clear("手机已配对")
                self.refresh()
            elif left <= 0 or not active:
                self.clear("配对码已失效，请重新生成")
            else:
                self.status.configure(text=f"请用手机扫码并确认 · 剩余 {left // 60}:{left % 60:02d}")
        self.window.after(900, self.tick)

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
    panel.cancel_invite()
    assert not panel.invite and panel.qr.itemcget(panel.qr.find_all()[0], "text") == "已取消配对码"
    panel.generate()
    with relay.connect(root, True) as db:
        db.execute("UPDATE pairing SET expires=0")
    panel.cancel_invite()
    assert panel.qr.itemcget(panel.qr.find_all()[0], "text") == "配对码已失效"
    panel.grants["copies"].set(True)
    panel.generate()
    first = panel.code.get()
    panel.generate()
    assert panel.code.get() != first and panel.grants["copies"].get()
    window.update_idletasks()
    assert len(panel.qr.find_all()) > 100 and len(panel.token.get()) == 64
    with relay.connect(root, True) as db:
        assert relay.claim_pairing(db, relay.encode(dict(code=panel.code.get(), digest=relay.sha(b"fixture")))) == {"pending": False}
    # The phone can claim before the next poll and just as the operator clicks cancel.
    panel.cancel_invite()
    assert "手机已配对" in panel.qr.itemcget(panel.qr.find_all()[0], "text")
    assert not panel.invite and panel.devices.get().startswith("phone-")
    panel.generate()
    label = panel.invite
    with relay.connect(root, True) as db:
        relay.claim_pairing(db, relay.encode(dict(code=panel.code.get(), digest=relay.sha(b"fixture2"))))
    panel.generate()
    assert not panel.invite and panel.devices.get() == label
    with relay.connect(root) as db:
        assert db.execute("SELECT 1 FROM pairing").fetchone() is None
    relay.revoke(root, label)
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
