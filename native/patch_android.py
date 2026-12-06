#!/usr/bin/env python3
"""Prepara el proyecto Android generado por `npx cap add android`:
copia el código nativo de iDroid, declara permisos y servicio, agrega ExoPlayer (Media3),
fija la firma de la APK y pone los íconos. Se ejecuta desde la raíz del repositorio."""
import os
import re
import shutil
import sys

ROOT = os.getcwd()
APP_ID = "com.jakkgg.idroid"
MEDIA3 = "1.5.1"

ANDROID = os.path.join(ROOT, "android")
APP = os.path.join(ANDROID, "app")
MANIFEST = os.path.join(APP, "src", "main", "AndroidManifest.xml")
RES = os.path.join(APP, "src", "main", "res")
JAVA_DIR = os.path.join(APP, "src", "main", "java", *APP_ID.split("."))


def read(p):
    with open(p, encoding="utf-8") as f:
        return f.read()


def write(p, s):
    with open(p, "w", encoding="utf-8") as f:
        f.write(s)


def step(msg):
    print("==>", msg)


# 1) Código nativo -----------------------------------------------------------
step("Copiando código Java")
os.makedirs(JAVA_DIR, exist_ok=True)
for name in ("MainActivity.java", "IDroidPlayerPlugin.java", "MusicService.java"):
    shutil.copy(os.path.join(ROOT, "native", "java", name), os.path.join(JAVA_DIR, name))

# 2) AndroidManifest ---------------------------------------------------------
step("Parcheando AndroidManifest.xml")
m = read(MANIFEST)

perms = [
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.WAKE_LOCK",
]
add_perms = "".join(
    '    <uses-permission android:name="%s" />\n' % p for p in perms if p not in m
)
if add_perms:
    m = m.replace("<application", add_perms + "\n    <application", 1)

service = """
        <service
            android:name="%s.MusicService"
            android:exported="true"
            android:foregroundServiceType="mediaPlayback">
            <intent-filter>
                <action android:name="androidx.media3.session.MediaSessionService" />
            </intent-filter>
        </service>
""" % APP_ID
if "MusicService" not in m:
    m = m.replace("</application>", service + "    </application>", 1)

# Pantalla vertical
if "screenOrientation" not in m:
    m = re.sub(r"<activity\b", '<activity android:screenOrientation="portrait"', m, count=1)

write(MANIFEST, m)

# 3) build.gradle de la app --------------------------------------------------
step("Parcheando build.gradle")
gradle_path = None
kts = False
for cand, is_kts in (("build.gradle", False), ("build.gradle.kts", True)):
    p = os.path.join(APP, cand)
    if os.path.exists(p):
        gradle_path, kts = p, is_kts
        break
if gradle_path is None:
    sys.exit("No encontré android/app/build.gradle")

g = read(gradle_path)

deps = [
    "androidx.media3:media3-exoplayer:%s" % MEDIA3,
    "androidx.media3:media3-session:%s" % MEDIA3,
]
dep_lines = "".join(
    ('    implementation("%s")\n' if kts else '    implementation "%s"\n') % d
    for d in deps
    if d not in g
)
if dep_lines:
    g, n = re.subn(r"dependencies\s*\{\n", "dependencies {\n" + dep_lines, g, count=1)
    if n == 0:
        sys.exit("No encontré el bloque dependencies")

# Firma fija: así cada APK nueva se instala encima de la anterior sin desinstalar
if "idroid.keystore" not in g:
    if kts:
        signing = (
            '    signingConfigs {\n'
            '        getByName("debug") {\n'
            '            storeFile = file("../../native/idroid.keystore")\n'
            '            storePassword = "idroid123"\n'
            '            keyAlias = "idroid"\n'
            '            keyPassword = "idroid123"\n'
            '        }\n'
            '    }\n'
        )
    else:
        signing = (
            '    signingConfigs {\n'
            '        debug {\n'
            '            storeFile file("../../native/idroid.keystore")\n'
            '            storePassword "idroid123"\n'
            '            keyAlias "idroid"\n'
            '            keyPassword "idroid123"\n'
            '        }\n'
            '    }\n'
        )
    g, n = re.subn(r"android\s*\{\n", "android {\n" + signing, g, count=1)
    if n == 0:
        sys.exit("No encontré el bloque android")

# versionCode creciente (número de ejecución del workflow)
run = os.environ.get("GITHUB_RUN_NUMBER", "1")
g = re.sub(r"versionCode(\s*=?\s*)\d+", lambda mm: "versionCode%s%s" % (mm.group(1), run), g, count=1)
write(gradle_path, g)

# 4) Íconos del launcher -----------------------------------------------------
step("Copiando íconos")
src_res = os.path.join(ROOT, "native", "res")
if os.path.isdir(src_res):
    shutil.copytree(src_res, RES, dirs_exist_ok=True)
    # Sin el ícono adaptable de plantilla, Android usa los PNG propios
    shutil.rmtree(os.path.join(RES, "mipmap-anydpi-v26"), ignore_errors=True)
    shutil.rmtree(os.path.join(RES, "mipmap-anydpi-v33"), ignore_errors=True)

step("Listo")
