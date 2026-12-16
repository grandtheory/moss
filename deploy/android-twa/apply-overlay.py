#!/usr/bin/env python3
"""Inject the v35 native notification overlay into a Bubblewrap TWA project.

Usage: python3 apply-overlay.py <project-dir>

Idempotent: re-running updates attributes without duplicating permissions,
components, intent filters, properties or copied resources. Fails loudly when
manifest anchors are missing or conflict with another Application class.
"""
import argparse
import json
import shutil
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from urllib.parse import urlparse

ANDROID_NS = "http://schemas.android.com/apk/res/android"
ET.register_namespace("android", ANDROID_NS)
A = f"{{{ANDROID_NS}}}"

APPLICATION_CLASS = "cn.grandtheory.moss.notifications.MossNotificationApplication"
RELAY_SERVICE = "cn.grandtheory.moss.notifications.NotificationRelayService"
PAIRING_ACTIVITY = "cn.grandtheory.moss.notifications.NotificationPairingActivity"
FGS_SUBTYPE_PROPERTY = "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
FGS_SUBTYPE_VALUE = "Moss Android session completion notifications"
PERMISSIONS = (
    "android.permission.INTERNET",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
    "android.permission.WAKE_LOCK",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.ACCESS_WIFI_STATE",
    "android.permission.CHANGE_WIFI_STATE",
)


def android(name):
    return A + name


def fail(message):
    raise SystemExit(f"apply-overlay: {message}")


def load_host(project):
    manifest_path = project / "twa-manifest.json"
    if not manifest_path.is_file():
        fail(f"missing {manifest_path}")
    try:
        data = json.loads(manifest_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        fail(f"cannot read {manifest_path}: {error}")
    host = str(data.get("host") or "").strip()
    package_id = str(data.get("packageId") or "").strip()
    if not host:
        fail("twa-manifest.json has no host")
    if not package_id:
        fail("twa-manifest.json has no packageId")
    parsed = urlparse(f"https://{host}/")
    if parsed.netloc != host or parsed.port is not None:
        fail(f"invalid host in twa-manifest.json: {host!r}")
    return host


def copy_overlay_sources(script_dir, project):
    overlay = script_dir / "overlay"
    source_java = overlay / "java" / "cn" / "grandtheory" / "moss" / "notifications"
    if not source_java.is_dir():
        fail(f"missing overlay Java sources: {source_java}")
    target_java = (project / "app" / "src" / "main" / "java"
                   / "cn" / "grandtheory" / "moss" / "notifications")
    target_java.mkdir(parents=True, exist_ok=True)
    copied = []
    for source in sorted(source_java.glob("*.java")):
        destination = target_java / source.name
        if not destination.exists() or destination.read_bytes() != source.read_bytes():
            shutil.copyfile(source, destination)
        copied.append(source.name)
    if not copied:
        fail("overlay Java directory is empty")

    source_res = overlay / "res"
    target_res = project / "app" / "src" / "main" / "res"
    for source in sorted(source_res.rglob("*")):
        if not source.is_file():
            continue
        relative = source.relative_to(source_res)
        destination = target_res / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        if not destination.exists() or destination.read_bytes() != source.read_bytes():
            shutil.copyfile(source, destination)


def write_config(project, host):
    values = project / "app" / "src" / "main" / "res" / "values"
    values.mkdir(parents=True, exist_ok=True)
    path = values / "moss_notification_config.xml"
    content = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        "<resources>\n"
        f'    <string name="moss_notify_base_url" translatable="false">'
        f"https://{host}/</string>\n"
        "</resources>\n"
    )
    if not path.exists() or path.read_text(encoding="utf-8") != content:
        path.write_text(content, encoding="utf-8")


def ensure_permissions(manifest):
    existing = {
        node.get(android("name"))
        for node in manifest.findall("uses-permission")
    }
    missing = [name for name in PERMISSIONS if name not in existing]
    if not missing:
        return
    application_index = list(manifest).index(manifest.find("application"))
    for offset, name in enumerate(missing):
        node = ET.Element("uses-permission")
        node.set(android("name"), name)
        manifest.insert(application_index + offset, node)


def ensure_property(service):
    for node in service.findall("property"):
        if node.get(android("name")) == FGS_SUBTYPE_PROPERTY:
            node.set(android("value"), FGS_SUBTYPE_VALUE)
            return
    node = ET.SubElement(service, "property")
    node.set(android("name"), FGS_SUBTYPE_PROPERTY)
    node.set(android("value"), FGS_SUBTYPE_VALUE)


def ensure_relay_service(application):
    matches = [
        node for node in application.findall("service")
        if node.get(android("name")) == RELAY_SERVICE
    ]
    if len(matches) > 1:
        fail("duplicate NotificationRelayService entries in AndroidManifest.xml")
    service = matches[0] if matches else ET.SubElement(application, "service")
    service.set(android("name"), RELAY_SERVICE)
    service.set(android("exported"), "false")
    service.set(android("stopWithTask"), "false")
    service.set(android("foregroundServiceType"), "specialUse")
    ensure_property(service)


def ensure_pairing_activity(application):
    matches = [
        node for node in application.findall("activity")
        if node.get(android("name")) == PAIRING_ACTIVITY
    ]
    if len(matches) > 1:
        fail("duplicate NotificationPairingActivity entries in AndroidManifest.xml")
    activity = matches[0] if matches else ET.SubElement(application, "activity")
    activity.set(android("name"), PAIRING_ACTIVITY)
    activity.set(android("exported"), "true")
    activity.set(android("theme"), "@android:style/Theme.Translucent.NoTitleBar")
    activity.set(android("excludeFromRecents"), "true")
    activity.set(android("launchMode"), "singleTop")

    filters = activity.findall("intent-filter")
    matching = []
    for intent_filter in filters:
        has_view = any(
            action.get(android("name")) == "android.intent.action.VIEW"
            for action in intent_filter.findall("action"))
        has_scheme = any(
            data.get(android("scheme")) == "mossnotify"
            and data.get(android("host")) == "notifications"
            for data in intent_filter.findall("data"))
        if has_view and has_scheme:
            matching.append(intent_filter)
    if len(matching) > 1:
        fail("duplicate mossnotify intent filters in AndroidManifest.xml")
    if not matching:
        intent_filter = ET.SubElement(activity, "intent-filter")
        action = ET.SubElement(intent_filter, "action")
        action.set(android("name"), "android.intent.action.VIEW")
        for category_name in ("android.intent.category.DEFAULT",
                              "android.intent.category.BROWSABLE"):
            category = ET.SubElement(intent_filter, "category")
            category.set(android("name"), category_name)
        data = ET.SubElement(intent_filter, "data")
        data.set(android("scheme"), "mossnotify")
        data.set(android("host"), "notifications")


def patch_manifest(project):
    path = project / "app" / "src" / "main" / "AndroidManifest.xml"
    if not path.is_file():
        fail(f"missing {path}")
    try:
        tree = ET.parse(path)
    except (OSError, ET.ParseError) as error:
        fail(f"cannot parse {path}: {error}")
    manifest = tree.getroot()
    if manifest.tag != "manifest":
        fail("AndroidManifest.xml root must be <manifest>")
    application = manifest.find("application")
    if application is None:
        fail("AndroidManifest.xml has no <application> anchor")
    existing_name = application.get(android("name"))
    package_name = (manifest.get("package") or "").strip()
    bubblewrap_defaults = {"Application"}
    if package_name:
        bubblewrap_defaults.add(f"{package_name}.Application")
    if existing_name not in (None, "", APPLICATION_CLASS, *bubblewrap_defaults):
        fail(
            "AndroidManifest.xml already declares a different application class: "
            f"{existing_name!r}; refusing to overwrite")
    ensure_permissions(manifest)
    application.set(android("name"), APPLICATION_CLASS)
    ensure_relay_service(application)
    ensure_pairing_activity(application)
    ET.indent(tree, space="    ")
    tree.write(path, encoding="utf-8", xml_declaration=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("project", nargs="?", help="Bubblewrap project directory")
    parser.add_argument("--project", dest="project_option",
                        help="Bubblewrap project directory (alternative form)")
    args = parser.parse_args()
    raw_project = args.project_option or args.project
    if not raw_project:
        parser.error("project directory is required")
    project = Path(raw_project).resolve()
    if not project.is_dir():
        fail(f"project directory not found: {project}")
    script_dir = Path(__file__).resolve().parent
    host = load_host(project)
    copy_overlay_sources(script_dir, project)
    write_config(project, host)
    patch_manifest(project)
    print(f"apply-overlay: injected notification overlay into {project} ({host})")


if __name__ == "__main__":
    try:
        main()
    except SystemExit:
        raise
    except Exception as error:  # noqa: BLE001 - CLI must fail loudly with a clear line
        fail(str(error))
