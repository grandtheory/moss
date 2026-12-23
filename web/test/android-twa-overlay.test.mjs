import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import {
  mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync,
} from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const repo = join(here, '../..')
const script = join(repo, 'deploy/android-twa/apply-overlay.py')
const overlayJava = join(
  repo, 'deploy/android-twa/overlay/java/cn/grandtheory/moss/notifications')
const buildScript = readFileSync(join(repo, 'deploy/android-twa/build.sh'), 'utf8')

const MANIFEST = `<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="cn.grandtheory.moss">
    <uses-permission android:name="android.permission.INTERNET" />
    <application
        android:icon="@mipmap/ic_launcher"
        android:label="@string/app_name">
        <activity
            android:name="com.google.androidbrowserhelper.trusted.LauncherActivity"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
            </intent-filter>
        </activity>
    </application>
</manifest>
`

function fixture(projectId = 'cn.grandtheory.moss', extraApplication = '') {
  const root = mkdtempSync(join(tmpdir(), 'moss-twa-overlay-'))
  const project = join(root, 'project')
  mkdirSync(join(project, 'app/src/main'), { recursive: true })
  writeFileSync(join(project, 'twa-manifest.json'), JSON.stringify({
    packageId: projectId,
    host: 'moss.example.com',
    startUrl: '/',
  }))
  writeFileSync(
    join(project, 'app/src/main/AndroidManifest.xml'),
    extraApplication
      ? MANIFEST.replace(
        'android:label="@string/app_name">',
        `android:label="@string/app_name" ${extraApplication}>`)
      : MANIFEST)
  return { root, project }
}

test('build.sh injects the overlay before Bubblewrap builds', () => {
  assert.ok(buildScript.includes('python3 "$here/apply-overlay.py" "$project"'))
  const manifestCheck = buildScript.indexOf('twa-manifest.json')
  const overlay = buildScript.indexOf('apply-overlay.py', manifestCheck)
  const build = buildScript.indexOf('@bubblewrap/cli@1.28.1 build')
  assert.ok(manifestCheck >= 0 && overlay > manifestCheck && build > overlay)
})

test('build.sh enforces the red staging shell palette and icon', () => {
  assert.ok(buildScript.includes('#b3261e'))
  assert.ok(buildScript.includes('/icons/icon-512-staging.png'))
  assert.ok(buildScript.includes('预发红色与线上区分'))
  assert.ok(buildScript.includes('app/build.gradle'))
  assert.ok(buildScript.includes("applicationId: '{package_id}'"))
  assert.ok(buildScript.includes("hostName: '{parsed.netloc}'"))
  assert.ok(buildScript.includes("launchUrl: '/'"))
  assert.ok(buildScript.includes('manifest.webmanifest'))
  assert.ok(buildScript.includes('enableNotifications: false'))
})

test('overlay script is idempotent and patches manifest, config and sources', () => {
  const { root, project } = fixture()
  try {
    execFileSync('python3', [script, project], { encoding: 'utf8' })
    const manifestPath = join(project, 'app/src/main/AndroidManifest.xml')
    const first = readFileSync(manifestPath, 'utf8')
    execFileSync('python3', [script, project], { encoding: 'utf8' })
    const second = readFileSync(manifestPath, 'utf8')
    assert.equal(second, first)

    assert.match(second, /android\.permission\.POST_NOTIFICATIONS/)
    assert.match(second, /android\.permission\.FOREGROUND_SERVICE"/)
    assert.match(second, /android\.permission\.FOREGROUND_SERVICE_SPECIAL_USE/)
    assert.match(second, /android\.permission\.WAKE_LOCK/)
    assert.match(second, /android\.permission\.ACCESS_NETWORK_STATE/)
    assert.match(second, /android\.permission\.ACCESS_WIFI_STATE/)
    assert.match(second, /android\.permission\.CHANGE_WIFI_STATE/)
    assert.equal(second.match(/android\.permission\.INTERNET/g).length, 1)
    assert.match(second, /android:name="cn\.grandtheory\.moss\.notifications\.MossNotificationApplication"/)
    assert.match(second, /android:name="cn\.grandtheory\.moss\.notifications\.NotificationRelayService"/)
    assert.match(second, /android:foregroundServiceType="specialUse"/)
    assert.match(second, /android:stopWithTask="false"/)
    assert.match(second, /android:name="android\.app\.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"/)
    assert.match(second, /android:name="cn\.grandtheory\.moss\.notifications\.NotificationPairingActivity"/)
    assert.match(second, /android:exported="true"/)
    assert.match(second, /android:theme="@android:style\/Theme\.Translucent\.NoTitleBar"/)
    assert.match(second, /android:excludeFromRecents="true"/)
    assert.match(second, /android:scheme="mossnotify"/)
    assert.match(second, /android:host="notifications"/)
    assert.equal((second.match(/MossNotificationApplication/g) ?? []).length, 1)
    assert.equal((second.match(/NotificationRelayService/g) ?? []).length, 1)
    assert.equal((second.match(/NotificationPairingActivity/g) ?? []).length, 1)
    assert.equal((second.match(/android\.intent\.action\.VIEW/g) ?? []).length, 1)

    const config = readFileSync(
      join(project, 'app/src/main/res/values/moss_notification_config.xml'), 'utf8')
    assert.ok(config.includes('https://moss.example.com/'))
    assert.ok(readFileSync(join(
      project, 'app/src/main/res/drawable/ic_moss_notification.xml'), 'utf8')
      .includes('<vector'))

    const copied = [
      'MossNotificationApplication.java',
      'NotificationApiClient.java',
      'NotificationPairingActivity.java',
      'NotificationRelayService.java',
      'NotificationStorage.java',
      'NotificationTargets.java',
      'SseStreamClient.java',
    ]
    for (const name of copied) {
      const target = readFileSync(join(
        project, 'app/src/main/java/cn/grandtheory/moss/notifications', name), 'utf8')
      const source = readFileSync(join(overlayJava, name), 'utf8')
      assert.equal(target, source)
      // 覆盖 overlay 不能依赖固定包名的 R 类，否则 staging 包名会编译失败。
      assert.ok(!/(?<!android\.)\bR\./.test(target), `${name} must not reference a fixed R class`)
      // minSdk 24：不能用 API 33 才有的 URLEncoder.encode(String, Charset)。
      assert.ok(!/URLEncoder\.encode\(/.test(target), `${name} must use API 24 safe encoding`)
    }
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('overlay script rejects conflicting application classes and missing anchors', () => {
  const conflict = fixture(
    'cn.grandtheory.moss', 'android:name="com.example.OtherApplication"')
  try {
    assert.throws(() => execFileSync(
      'python3', [script, conflict.project], { encoding: 'utf8', stdio: 'pipe' }))
  } finally {
    rmSync(conflict.root, { recursive: true, force: true })
  }

  const bubblewrapDefault = fixture('cn.grandtheory.moss', 'android:name="Application"')
  try {
    execFileSync('python3', [script, bubblewrapDefault.project], { encoding: 'utf8' })
    const patched = readFileSync(
      join(bubblewrapDefault.project, 'app/src/main/AndroidManifest.xml'), 'utf8')
    assert.match(patched,
      /android:name="cn\.grandtheory\.moss\.notifications\.MossNotificationApplication"/)
  } finally {
    rmSync(bubblewrapDefault.root, { recursive: true, force: true })
  }

  const missing = fixture()
  try {
    writeFileSync(
      join(missing.project, 'app/src/main/AndroidManifest.xml'),
      '<manifest xmlns:android="http://schemas.android.com/apk/res/android"/>')
    assert.throws(() => execFileSync(
      'python3', [script, missing.project], { encoding: 'utf8', stdio: 'pipe' }))
  } finally {
    rmSync(missing.root, { recursive: true, force: true })
  }
})
