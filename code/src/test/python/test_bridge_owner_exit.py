"""Tests for host app exit classification and swipe-to-close watcher helpers in bridge.py."""
import importlib.machinery
import importlib.util
import os
import shutil
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
BRIDGE_PATH = os.path.abspath(os.path.join(HERE, '..', '..', 'main', 'assets', 'bridge.py'))


def load_bridge(home):
    os.environ['HOME'] = home
    spec = importlib.util.spec_from_loader(
        'bridge_owner_exit_under_test',
        importlib.machinery.SourceFileLoader('bridge_owner_exit_under_test', BRIDGE_PATH),
    )
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


SAMPLE_EXIT_INFO = """ACTIVITY MANAGER PROCESS EXIT INFO (dumpsys activity exit-info)
  package: com.jeep.antigravity.local
    Historical Process Exit for uid=10183
        ApplicationExitInfo #0:
          timestamp=2026-12-22 11:20:06.911 pid=111098 realUid=10183 user=0
          process=com.jeep.antigravity.local reason=10 (USER REQUESTED) subreason=21 (FORCE STOP) status=0
          importance=400 pss=304MB rss=434MB state=empty trace=null
          description=stop com.jeep.antigravity.local due to SwipeUpClean
        ApplicationExitInfo #1:
          timestamp=2026-12-21 13:46:25.430 pid=109490 realUid=10183 user=0
          process=com.jeep.antigravity.local reason=3 (LOW_MEMORY) subreason=0 (UNKNOWN) status=9
          importance=400 pss=184MB rss=0.00 state=empty trace=null
          description=null
        ApplicationExitInfo #2:
          timestamp=2026-12-21 13:41:51.422 pid=54520 realUid=10183 user=0
          process=com.jeep.antigravity.local reason=13 (OTHER KILLS BY SYSTEM) subreason=0 (UNKNOWN) status=0
          importance=400 pss=235MB rss=415MB state=empty trace=null
          description=[DA] umms_selfcheck {730 frozen-heavy}
        ApplicationExitInfo #3:
          timestamp=2026-12-21 11:58:22.276 pid=9942 realUid=10183 user=0
          process=com.jeep.antigravity.local reason=10 (USER REQUESTED) subreason=21 (FORCE STOP) status=0
          importance=125 pss=202MB rss=366MB state=empty trace=null
          description=stop com.jeep.antigravity.local due to OneKeyClean
        ApplicationExitInfo #4:
          timestamp=2026-12-21 10:00:00.000 pid=8888 realUid=10183 user=0
          process=com.jeep.antigravity.local reason=10 (USER REQUESTED) subreason=11 (PACKAGE UPDATED) status=0
          description=stop com.jeep.antigravity.local due to installPackageLI
        ApplicationExitInfo #5:
          timestamp=2026-12-21 09:00:00.000 pid=7777 realUid=10183 user=0
          process=com.jeep.antigravity.local reason=10 (USER REQUESTED) subreason=22 (REMOVE TASK) status=0
          description=remove task
"""


class OwnerExitTest(unittest.TestCase):
    def setUp(self):
        self._old_home = os.environ.get('HOME')
        self.home = tempfile.mkdtemp(prefix='agy_owner_exit_')
        self.b = load_bridge(self.home)

    def tearDown(self):
        if self._old_home is None:
            os.environ.pop('HOME', None)
        else:
            os.environ['HOME'] = self._old_home
        shutil.rmtree(self.home, ignore_errors=True)

    def test_classify_exit_reasons(self):
        self.assertEqual(self.b._classify_app_exit(SAMPLE_EXIT_INFO, 111098)[0], 'stop')
        self.assertIn('SwipeUpClean', self.b._classify_app_exit(SAMPLE_EXIT_INFO, 111098)[1])
        self.assertEqual(self.b._classify_app_exit(SAMPLE_EXIT_INFO, 9942)[0], 'stop')
        self.assertEqual(self.b._classify_app_exit(SAMPLE_EXIT_INFO, 7777)[0], 'stop')

        self.assertEqual(self.b._classify_app_exit(SAMPLE_EXIT_INFO, 109490)[0], 'keep')
        self.assertEqual(self.b._classify_app_exit(SAMPLE_EXIT_INFO, 54520)[0], 'keep')
        self.assertEqual(self.b._classify_app_exit(SAMPLE_EXIT_INFO, 8888)[0], 'keep')

        # Prefix PID must not falsely match a longer PID.
        self.assertEqual(self.b._classify_app_exit(SAMPLE_EXIT_INFO, 1110)[0], 'unknown')
        self.assertEqual(self.b._classify_app_exit('', 111098)[0], 'unknown')

    def test_app_has_recent_task_boundaries(self):
        recents_local = """ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents)
  * Recent #0: Task{c30fe0a #303 type=standard A=10183:com.jeep.antigravity.local}
    intent={cmp=com.jeep.antigravity.local/com.jeep.antigravity.MainActivity}
"""
        self.assertTrue(self.b._app_has_recent_task(recents_local, 'com.jeep.antigravity.local'))
        self.assertFalse(self.b._app_has_recent_task(recents_local, 'com.jeep.antigravity'))

        recents_empty = """ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents)
  * Recent #0: Task{abc #1 type=home A=10144:com.miui.home}
"""
        self.assertFalse(self.b._app_has_recent_task(recents_empty, 'com.jeep.antigravity.local'))
        self.assertIsNone(self.b._app_has_recent_task('', 'com.jeep.antigravity.local'))

    def test_cleanup_own_state_files_respects_pid_owner(self):
        os.makedirs(self.b.STATE_DIR, exist_ok=True)
        sock = os.path.join(self.b.STATE_DIR, 'test.sock')
        with open(sock, 'w') as f:
            f.write('')
        with open(self.b.PID_FILE, 'w') as f:
            f.write(str(os.getpid() + 999))
        self.b._cleanup_own_state_files(sock)
        self.assertTrue(os.path.exists(sock))
        self.assertTrue(os.path.exists(self.b.PID_FILE))

        with open(self.b.PID_FILE, 'w') as f:
            f.write(str(os.getpid()))
        self.b._cleanup_own_state_files(sock)
        self.assertFalse(os.path.exists(sock))
        self.assertFalse(os.path.exists(self.b.PID_FILE))

    def test_shutdown_flag_and_owner_check(self):
        self.b._owner_pid = 222
        self.b._owner_pkg = 'com.jeep.antigravity.local'
        self.b._shutting_down = False
        called = []

        def fake_hook(reason, expected_owner_pid=None):
            with self.b._owner_lock:
                if expected_owner_pid is not None and self.b._owner_pid != expected_owner_pid:
                    return False
                self.b._shutting_down = True
            called.append((reason, expected_owner_pid))
            return True

        self.b._shutdown_hook = fake_hook
        self.assertFalse(self.b._request_shutdown('stale owner', expected_owner_pid=111))
        self.assertFalse(self.b._shutting_down)
        self.assertEqual(called, [])
        self.assertTrue(self.b._request_shutdown('active owner', expected_owner_pid=222))
        self.assertTrue(self.b._shutting_down)
        self.assertEqual(called, [('active owner', 222)])

    def test_collect_mount_ns_pids_filters_safely(self):
        import tempfile
        with tempfile.TemporaryDirectory() as proc_root:
            def mk(pid, ns):
                ns_dir = os.path.join(proc_root, str(pid), 'ns')
                os.makedirs(ns_dir, exist_ok=True)
                os.symlink(ns, os.path.join(ns_dir, 'mnt'))

            mk(1, 'mnt:[100]')
            mk(10, 'mnt:[100]')   # host process: excluded
            mk(20, 'mnt:[200]')   # self: excluded
            mk(30, 'mnt:[200]')   # straggler in same chroot ns
            mk(40, 'mnt:[300]')   # another namespace (e.g. terminal): excluded

            # Refuses when target == host
            self.assertEqual(self.b._collect_mount_ns_pids('mnt:[100]', 'mnt:[100]', {20}, proc_root=proc_root), [])
            # Collects only stragglers in the chroot mount ns
            self.assertEqual(self.b._collect_mount_ns_pids('mnt:[200]', 'mnt:[100]', {20}, proc_root=proc_root), [30])


if __name__ == '__main__':
    unittest.main()
