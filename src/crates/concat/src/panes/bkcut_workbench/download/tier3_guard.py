# SPDX-License-Identifier: AGPL-3.0-or-later
"""Entry point embedded in concat, executed by the pinned isolated runtime."""
import ipaddress
import os
import sys
import urllib.request
from urllib.parse import urlsplit

SITES = {
    'IG': ('instagram', ('instagram.com', 'instagr.am', 'cdninstagram.com', 'fbcdn.net')),
    'DY': ('douyin', ('douyin.com', 'iesdouyin.com', 'douyinvod.com', 'zjcdn.com',
                      'bytevcloudcdn.com', 'bytecdn.cn', 'amemv.com', 'aweme.snssdk.com')),
    'XHS': ('xiaohongshu', ('xiaohongshu.com', 'xhslink.com', 'xhslink.cn',
                           'xhscdn.com', 'rednotecdn.com')),
}


def check_url(site, raw):
    url = urlsplit(raw)
    host = url.hostname or ''
    if (url.scheme != 'https' or url.username is not None or url.port not in (None, 443)
            or not host.isascii() or '\\' in url.netloc
            or not (any(host == d or host.endswith('.' + d) for d in SITES[site][1])
                    or site == 'XHS' and host in ('rednote.com', 'www.rednote.com'))):
        raise PermissionError('destination denied')


def check_endpoint(proxy, endpoint):
    host, port = endpoint[:2]
    ip = ipaddress.ip_address(host)
    if proxy:
        if not ip.is_loopback or (ip, port) != proxy:
            raise PermissionError('proxy bypass denied')
    elif port != 443 or not ip.is_global or ip.is_multicast or ip.is_reserved:
        raise PermissionError('non-public endpoint denied')


def main(site, proxy_url, args):
    sys.path.insert(0, os.path.abspath('yt-dlp'))
    import yt_dlp
    proxy = urlsplit(proxy_url)
    endpoint = (ipaddress.ip_address(proxy.hostname), proxy.port) if proxy_url else None

    def audit(event, params):
        if event == 'socket.connect':
            check_endpoint(endpoint, params[1])

    # Only urllib is shipped. RedirectHandler re-enters OpenerDirector.open
    # on every redirect, including requests made by the media downloader.
    original = urllib.request.OpenerDirector.open

    def guarded_open(opener, req, *a, **kw):
        check_url(site, req if isinstance(req, str) else req.full_url)
        return original(opener, req, *a, **kw)

    urllib.request.OpenerDirector.open = guarded_open
    sys.addaudithook(audit)
    yt_dlp.main(['--ies', '^' + SITES[site][0] + '$', '--proxy', proxy_url, *args])


if __name__ == '__main__':
    main(sys.argv[1], sys.argv[2], sys.argv[3:])
