"""Offline tests for the CHZZK OAuth and Socket.IO boundary."""
import io
import json
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import Mock, patch

import chzzk


class ChatTests(unittest.TestCase):
    def test_chat_filters_and_limits(self):
        event = {'channelId': 'room', 'senderChannelId': 'user', 'content': '안녕', 'profile': {'nickname': '시청자'}}
        self.assertEqual(chzzk.viewer(json.dumps(event), 'room'), {'name': '시청자', 'text': '안녕'})
        self.assertIsNone(chzzk.viewer(event, 'other'))
        self.assertIsNone(chzzk.viewer(dict(event, senderChannelId='room'), 'room'))
        self.assertIsNone(chzzk.viewer(dict(event, userRoleCode='streamer'), 'room'))
        self.assertIsNone(chzzk.viewer('broken', 'room'))
        self.assertIsNone(chzzk.viewer(dict(event, content=' '), 'room'))
        limited = chzzk.viewer(dict(event, content='a' * 400), 'room')
        self.assertEqual(limited, {'name': '시청자', 'text': 'a' * 300})

    def test_rotates_pair_before_retry(self):
        auth = {'clientId': 'id', 'clientSecret': 'secret', 'refreshToken': 'old', 'accessToken': 'old', 'expiresAt': 10**12}
        tokens = {'accessToken': 'access', 'refreshToken': 'refresh', 'expiresIn': '86400'}
        denied = Mock(status_code=401)
        success = Mock(status_code=200)
        success.json.return_value = {'code': 200, 'content': {'url': 'session'}}
        with tempfile.TemporaryDirectory() as tmp, patch.object(chzzk, 'STORE', Path(tmp) / 'token'), \
                patch.object(chzzk.requests, 'post') as post, \
                patch.object(chzzk.requests, 'request', side_effect=[denied, success]) as request:
            post.return_value.json.return_value = {'content': tokens}
            self.assertEqual(chzzk.api(auth, 'auth'), {'url': 'session'})
            self.assertEqual(post.call_args.kwargs['json']['refreshToken'], 'old')
            self.assertEqual(request.call_args.kwargs['headers']['Authorization'], 'Bearer access')
            self.assertEqual(json.loads(chzzk.STORE.read_text())['refreshToken'], 'refresh')
            self.assertEqual(chzzk.STORE.stat().st_mode & 0o777, 0o600)

    def test_session_subscribes_and_emits_only_viewer_data(self):
        client = chzzk.socketio.Client(reconnection=False)
        output = io.StringIO()
        events = iter([{'type': 'connected', 'data': {'sessionKey': 'key'}},
                       {'type': 'subscribed', 'data': {'eventType': 'CHAT', 'channelId': 'room'}}])

        def receive(timeout):
            event = next(events, None)
            if event:
                return event
            client.handlers['/']['CHAT']({'channelId': 'room', 'content': '안녕', 'senderChannelId': 'user'})
            return {'type': 'disconnect'}

        with patch.object(chzzk.socketio, 'Client', return_value=client), patch.object(client, 'connect'), \
                patch.object(chzzk, 'Queue') as queue, patch.object(chzzk, 'api') as api, redirect_stdout(output):
            queue.return_value.get.side_effect = receive
            api.return_value = {'url': 'https://example.invalid/?auth=secret'}
            chzzk.listen({})
            api.assert_called_with({}, 'events/subscribe/chat', sessionKey='key')
        self.assertEqual(json.loads(output.getvalue()), {'name': '시청자', 'text': '안녕'})


if __name__ == '__main__':
    unittest.main()
