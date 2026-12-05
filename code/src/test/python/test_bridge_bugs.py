"""Regression tests for bridge.py bug fixes."""
import importlib.util
import os
import tempfile
import unittest

ASSETS = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..', 'main', 'assets'))


def _load(name):
    path = os.path.join(ASSETS, name)
    spec = importlib.util.spec_from_file_location(name.replace('.', '_').replace('-', '_') + '_bugs', path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


bridge = _load('bridge.py')


class BridgeBugFixTest(unittest.TestCase):
    def test_error_mark_ignores_emoji_and_midstream_text(self):
        self.assertFalse(bridge.is_error_text('⚠️ 仅发现 2 个小细节\n1. sshd'))
        self.assertFalse(bridge.is_error_text('\n⚠️ warning'))
        self.assertTrue(bridge.is_error_text('\n⚠ FAILED_PRECONDITION (code 400): bad'))

    def test_chat_update_emoji_and_deferred_error_chunk(self):
        events = []
        orig_emit = bridge.hub.emit
        bridge.hub.emit = lambda key, kind, data: events.append((key, kind, data))
        try:
            chat = bridge.Chat('c1', 's1')
            chat.running = True
            chat.prompts = [1]
            chat.begin_turn()

            # Normal text followed by emoji chunk must stay normal text, no error
            chat.update({'sessionUpdate': 'agent_message_chunk', 'content': {'type': 'text', 'text': '### '}})
            chat.update({'sessionUpdate': 'agent_message_chunk', 'content': {'type': 'text', 'text': '⚠️ 仅发现 2 个小细节\n1. sshd'}})
            self.assertEqual(chat.last_error, '')
            self.assertIsNone(chat.pending_error)
            self.assertIn('### ⚠️ 仅发现 2 个小细节', chat.transcript.messages[-1]['blocks'][0]['text'])

            # Plain U+26A0 + space followed by more text in same turn flushes as normal text
            chat2 = bridge.Chat('c2', 's2')
            chat2.running = True
            chat2.prompts = [1]
            chat2.begin_turn()
            chat2.update({'sessionUpdate': 'agent_message_chunk', 'content': {'type': 'text', 'text': '⚠ 注意：'}})
            self.assertIsNotNone(chat2.pending_error)
            chat2.update({'sessionUpdate': 'agent_message_chunk', 'content': {'type': 'text', 'text': '继续正文'}})
            self.assertIsNone(chat2.pending_error)
            self.assertEqual(chat2.last_error, '')
            self.assertEqual(chat2.transcript.messages[-1]['blocks'][0]['text'], '⚠ 注意：继续正文')

            # Standalone real agy error chunk stays in last_error
            chat3 = bridge.Chat('c3', 's3')
            chat3.running = True
            chat3.prompts = [1]
            chat3.begin_turn()
            chat3.update({'sessionUpdate': 'agent_message_chunk', 'content': {'type': 'text', 'text': '\n⚠ FAILED_PRECONDITION (code 400): nope\n'}})
            self.assertEqual(chat3.last_error, 'FAILED_PRECONDITION (code 400): nope')
            self.assertIsNotNone(chat3.pending_error)
        finally:
            bridge.hub.emit = orig_emit

    def test_transcript_replay_error_and_empty_tool_update(self):
        t = bridge.Transcript()
        t.apply({'sessionUpdate': 'user_message_chunk', 'content': {'type': 'text', 'text': 'hi'}})
        t.apply({'sessionUpdate': 'agent_message_chunk', 'content': {'type': 'text', 'text': '### '}})
        t.apply({'sessionUpdate': 'agent_message_chunk', 'content': {'type': 'text', 'text': '⚠️ 仅发现 2 个小细节'}})
        t.apply({'sessionUpdate': 'tool_call', 'toolCallId': 't1', 'kind': 'execute', 'title': 'ls -la', 'rawInput': {'CommandLine': 'ls -la'}})
        t.apply({'sessionUpdate': 'tool_call_update', 'toolCallId': 't1', 'title': '', 'rawInput': {}, 'status': 'completed'})
        t.flush_pending_error(as_error=True)

        blocks = t.messages[-1]['blocks']
        self.assertEqual(blocks[0]['text'], '### ⚠️ 仅发现 2 个小细节')
        self.assertEqual(blocks[1]['input'].get('command'), 'ls -la')

        # Standalone error chunk on replay becomes 请求失败 when turn ends
        t2 = bridge.Transcript()
        t2.apply({'sessionUpdate': 'user_message_chunk', 'content': {'type': 'text', 'text': 'fail'}})
        t2.apply({'sessionUpdate': 'agent_message_chunk', 'content': {'type': 'text', 'text': '\n⚠ Rate limited\n'}})
        t2.flush_pending_error(as_error=True)
        self.assertEqual(t2.messages[-1]['blocks'][0]['text'], '请求失败：Rate limited')

    def test_inserted_message_fails_cleanly_when_not_inserting(self):
        events = []
        orig_emit = bridge.hub.emit
        bridge.hub.emit = lambda key, kind, data: events.append((key, kind, data))
        try:
            chat = bridge.Chat('c-ins', 's-ins')
            chat.running = False
            chat.send('late insert', message_uuid='uuid-123')
            lifecycle = [d for _k, k, d in events if k == 'cc' and d.get('type') == 'command_lifecycle']
            self.assertEqual(len(lifecycle), 1)
            self.assertEqual(lifecycle[0]['command_uuid'], 'uuid-123')
            self.assertEqual(lifecycle[0]['state'], 'failed')
        finally:
            bridge.hub.emit = orig_emit

    def test_net_proxy_start_is_idempotent_and_ipv6_no_proxy(self):
        self.assertTrue(bridge._no_proxy_match('::1', '127.0.0.1,localhost,::1'))
        self.assertTrue(bridge._no_proxy_match('::1', '[::1]:8080'))
        self.assertTrue(bridge._no_proxy_match('example.com', 'example.com:8080'))
        proxy = bridge.NetProxy()
        try:
            u1 = proxy.start()
            u2 = proxy.start()  # previously deadlocked on non-reentrant Lock
            self.assertTrue(u1.startswith('http://127.0.0.1:'))
            self.assertEqual(u1, u2)
        finally:
            proxy.stop()


if __name__ == '__main__':
    unittest.main()
