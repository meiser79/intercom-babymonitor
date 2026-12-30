#!/usr/bin/env python3
"""Exercise the plugin against the SDK without a device."""
import os
import sys
from pathlib import Path
import subprocess
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from android_sdk import android_platform

root = Path(__file__).resolve().parents[1]
java_home = os.environ.get('JAVA_HOME')
def tool(name):
    return str(Path(java_home) / 'bin' / name) if java_home else name
# The SDK's overlay classes use Android views. The tests never draw one,
# so the platform's stub classes are enough to compile and load them.
sdk_root = Path(os.environ.get('ANDROID_HOME', os.environ.get('ANDROID_SDK_ROOT', str(Path.home() / 'android-sdk'))))
try:
    platform = str(android_platform(sdk_root))
except ValueError as error:
    raise SystemExit(str(error)) from error
sources = [*sorted((root / 'sdk/src').rglob('*.java')), *sorted((root / 'src').rglob('*.java')), *sorted((root / 'tests').rglob('*.java'))]
with tempfile.TemporaryDirectory(prefix='kiosk-plugin-test-') as directory:
    subprocess.run([tool('javac'), '-encoding', 'UTF-8', '--release', '8', '-cp', platform, '-d', directory, *map(str, sources)], check=True)
    # A self-signed certificate for the tests of the plugin set to Encrypt.
    keystore = str(Path(directory) / 'test.p12')
    subprocess.run([tool('keytool'), '-genkeypair', '-alias', 'room', '-keyalg', 'RSA', '-keysize', '2048', '-storetype', 'PKCS12',
                    '-keystore', keystore, '-storepass', 'changeit', '-dname', 'CN=Intercom Baby Monitor', '-validity', '2'],
                   check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    for test in ['me.meiser79.babymonitor.VoxGateTest', 'me.meiser79.babymonitor.LoudnessTest', 'me.meiser79.babymonitor.G722Test', 'me.meiser79.babymonitor.TokensTest', 'me.meiser79.babymonitor.RoomsTest', 'me.meiser79.babymonitor.ServerTest', 'me.meiser79.babymonitor.ReceiverTest', 'me.meiser79.babymonitor.TextsTest']:
        subprocess.run([tool('java'), '-ea', '-Dbabymonitor.keystore=' + keystore, '-cp', os.pathsep.join([directory, platform]), test], check=True, cwd=root)

subprocess.run([sys.executable, str(root / 'tools/test_android_sdk.py')], check=True)

subprocess.run([sys.executable, str(root / 'tools/test_plugin_manifest.py')], check=True)

subprocess.run([sys.executable, str(root / "tools/test_plugin_assets.py")], check=True)
