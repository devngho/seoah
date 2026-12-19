# /// script
# requires-python = ">=3.11"
# dependencies = ["python-socketio==4.6.1", "python-engineio==3.14.2", "websocket-client>=1.8,<2", "requests>=2.32,<3"]
# ///
"""CHZZK Open API user session. stdout is exclusively JSON lines for Seoah."""
import fcntl
import getpass
import json
import os
import secrets
import sys
import tempfile
import time
import webbrowser
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from queue import Empty, Queue
from urllib.parse import parse_qs, urlencode, urlsplit

import requests
import socketio  # pyright: ignore[reportMissingImports]  # Provided by uv script dependencies above.

BASE = 'https://openapi.chzzk.naver.com'
REDIRECT = 'http://127.0.0.1:18941/callback'
STORE = Path.home() / '.config/seoah/chzzk.json'


def log(message):
    print(f'[CHZZK] {message}', file=sys.stderr, flush=True)


class LoginRequired(Exception):
    pass


def exchange(auth, **grant):
    response = requests.post(BASE + '/auth/v1/token', json={
        'clientId': auth['clientId'], 'clientSecret': auth['clientSecret'], **grant,
    }, timeout=15)
    if response.status_code in (400, 401, 403):
        raise LoginRequired
    response.raise_for_status()
    payload = response.json()
    data = payload.get('content') or payload
    if not data.get('refreshToken') or not data.get('accessToken'):
        raise LoginRequired
    auth.update(accessToken=data['accessToken'], refreshToken=data['refreshToken'],
                expiresAt=time.time() + int(data['expiresIn']))
    # Refresh tokens rotate. Replace the pair atomically in a private file.
    with tempfile.NamedTemporaryFile('w', dir=STORE.parent, delete=False) as tmp:
        json.dump(auth, tmp)
    os.replace(tmp.name, STORE)


def login():
    auth = {'clientId': input('Client ID: ').strip(), 'clientSecret': getpass.getpass('Client secret: ').strip()}
    state = secrets.token_urlsafe(32)
    url = 'https://chzzk.naver.com/account-interlock?' + urlencode({
        'clientId': auth['clientId'], 'redirectUri': REDIRECT, 'state': state,
    })

    codes = []

    class Callback(BaseHTTPRequestHandler):
        def log_message(self, format, *args):
            pass  # Never log authorization codes.

        def do_GET(self):
            request = urlsplit(self.path)
            params = parse_qs(request.query)
            if request.path != '/callback' or params.get('state') != [state] or not params.get('code'):
                self.send_error(400)
                return
            codes.append(params['code'][0])
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b'Return to the Seoah terminal to check login status.')

    with HTTPServer(('127.0.0.1', 18941), Callback) as server:
        server.timeout = 1
        log(f'Open in browser: {url}')
        webbrowser.open(url)
        deadline = time.monotonic() + 180
        while not codes:
            if time.monotonic() > deadline:
                raise LoginRequired
            server.handle_request()
        exchange(auth, grantType='authorization_code', code=codes[0], state=state)
    log('Login saved.')


def api(auth, path, **params):
    for attempt in range(2):
        if attempt or time.time() >= auth['expiresAt'] - 120:
            exchange(auth, grantType='refresh_token', refreshToken=auth['refreshToken'])
        response = requests.request('POST' if params else 'GET', BASE + '/open/v1/sessions/' + path,
                                    headers={'Authorization': 'Bearer ' + auth['accessToken'],
                                             'Content-Type': 'application/json'}, params=params, timeout=12)
        if response.status_code == 401:
            continue
        if response.status_code == 403:
            raise LoginRequired
        response.raise_for_status()
        if not response.content:
            return None
        body = response.json()
        if body.get('code', 200) != 200:
            raise ValueError('API error')
        return body.get('content')
    raise LoginRequired


def unpack(raw):
    try:
        data = json.loads(raw) if isinstance(raw, str) else raw
        return data if isinstance(data, dict) else {}
    except ValueError:
        return {}


def viewer(raw, channel):
    data = unpack(raw)
    if not channel or data.get('channelId') != channel or data.get('senderChannelId') == channel:
        return None
    if data.get('userRoleCode') == 'streamer':
        return None
    text = data.get('content')
    name = unpack(data.get('profile')).get('nickname')
    if not isinstance(text, str) or not text.strip():
        return None
    return {'name': name[:40] if isinstance(name, str) else '시청자', 'text': text.strip()[:300]}


def listen(auth):
    session = api(auth, 'auth')
    if not isinstance(session, dict):
        raise ValueError('Missing session')
    url = session['url']
    if urlsplit(url).scheme not in ('https', 'wss'):
        raise ValueError('Expected TLS')
    client = socketio.Client(reconnection=False, request_timeout=10)
    system = Queue()
    channel = None
    client.on('SYSTEM', lambda raw: system.put(unpack(raw)))
    client.on('disconnect', lambda: system.put({'type': 'disconnect'}))

    @client.on('CHAT')
    def chat(raw):
        item = viewer(raw, channel)
        if item:
            print(json.dumps(item), flush=True)

    try:
        client.connect(url, transports=['websocket'])
        while True:
            event = system.get(timeout=15 if channel is None else None)
            kind = event.get('type')
            data = unpack(event.get('data'))
            if kind == 'connected':
                api(auth, 'events/subscribe/chat', sessionKey=data['sessionKey'])
            elif kind == 'subscribed' and data.get('eventType') == 'CHAT':
                channel = data['channelId']
                log('CHAT subscribed')
            elif kind == 'revoked':
                raise LoginRequired
            elif kind in ('disconnect', 'unsubscribed'):
                return
    finally:
        channel = None
        if client.connected:
            client.disconnect()


def main():
    STORE.parent.mkdir(parents=True, mode=0o700, exist_ok=True)
    with STORE.with_suffix('.lock').open('w') as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            sys.exit('CHZZK is already running. Stop the bridge before logging in.')
        if sys.argv[1:] == ['login']:
            login()
            return
        if not STORE.is_file():
            raise LoginRequired
        try:
            auth = json.loads(STORE.read_text())
        except (OSError, ValueError) as exc:
            raise LoginRequired from exc
        delay = 2
        while True:
            started = time.monotonic()
            try:
                listen(auth)
            except LoginRequired:
                raise
            except (requests.RequestException, socketio.exceptions.SocketIOError, Empty, ValueError, KeyError, OSError) as exc:
                # Exceptions may contain the signed socket URL or sessionKey.
                log(type(exc).__name__)
            delay = 2 if time.monotonic() - started > 60 else min(delay * 2, 60)
            log(f'Reconnecting in {delay}s')
            time.sleep(delay)


if __name__ == '__main__':
    try:
        main()
    except LoginRequired:
        sys.exit('CHZZK: check chat read permission and run uv run broadcast/chzzk.py login')
    except Exception as error:
        sys.exit('CHZZK: ' + type(error).__name__)
