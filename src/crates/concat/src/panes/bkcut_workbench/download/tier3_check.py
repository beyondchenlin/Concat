# SPDX-License-Identifier: AGPL-3.0-or-later
# Executed after tier3_guard.py in the isolated runtime, without network I/O.
import sys
sys.path.insert(0, os.path.abspath('yt-dlp'))
import yt_dlp
for site, (ie, domains) in SITES.items():
    with yt_dlp.YoutubeDL({'allowed_extractors': ['^' + ie + '$'], 'quiet': True}) as y:
        assert [x.lower() for x in y._ies] == [ie]
    check_url(site, 'https://www.' + domains[0] + '/')
    for url in ['http://' + domains[0], 'https://127.0.0.1/', 'https://a.' + domains[0] + '.invalid',
                'https://u@' + domains[0], 'https://' + domains[0] + ':444/', 'file:///etc/example']:
        try:
            check_url(site, url)
        except PermissionError:
            continue
        raise AssertionError(url)
for proxy, address in [(None, ('127.0.0.1', 443)), (None, ('::1', 443)), (None, ('192.168.1.10', 443)),
                       ((ipaddress.ip_address('127.0.0.1'), 1080), ('127.0.0.1', 1081))]:
    try:
        check_endpoint(proxy, address)
    except PermissionError:
        continue
    raise AssertionError(address)
check_endpoint((ipaddress.ip_address('127.0.0.1'), 1080), ('127.0.0.1', 1080))
print('ok')
