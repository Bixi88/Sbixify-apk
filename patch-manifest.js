// Eseguito automaticamente da "npx cap sync" (vedi package.json, "capacitor:sync:after").
// Aggiunge ad AndroidManifest.xml quello che serve a Sbixify: traffico verso 127.0.0.1 (proxy audio
// locale), vibrazione, servizio di riproduzione in primo piano e permessi collegati (anche quello per installare
// da solo l'aggiornamento scaricato).
const fs = require('fs');

const p = 'android/app/src/main/AndroidManifest.xml';
if (!fs.existsSync(p)) process.exit(0);

let x = fs.readFileSync(p, 'utf8');
let changed = false;

if (!x.includes('usesCleartextTraffic')) {
  x = x.replace('<application', () => '<application android:usesCleartextTraffic="true"');
  changed = true;
}

const perms = ['VIBRATE', 'WAKE_LOCK', 'FOREGROUND_SERVICE', 'FOREGROUND_SERVICE_MEDIA_PLAYBACK', 'FOREGROUND_SERVICE_DATA_SYNC', 'POST_NOTIFICATIONS', 'REQUEST_IGNORE_BATTERY_OPTIMIZATIONS', 'REQUEST_INSTALL_PACKAGES', 'SYSTEM_ALERT_WINDOW'];
for (const perm of perms) {
  if (!x.includes('android.permission.' + perm + '"')) {
    x = x.replace('<application', () => '<uses-permission android:name="android.permission.' + perm + '" />\n    <application');
    changed = true;
  }
}

if (!x.includes('NativeHttpPlugin$MediaService')) {
  x = x.replace('</application>', () =>
    '    <service android:name="it.sbixify.app.NativeHttpPlugin$MediaService" android:exported="false" android:foregroundServiceType="mediaPlayback" />\n    </application>');
  changed = true;
}

if (!x.includes('NativeHttpPlugin$DownloadService')) {
  x = x.replace('</application>', () =>
    '    <service android:name="it.sbixify.app.NativeHttpPlugin$DownloadService" android:exported="false" android:foregroundServiceType="dataSync" />\n    </application>');
  changed = true;
}

// "Condividi" di Android: Sbixify compare tra le app di destinazione per il testo (es. link di una playlist Spotify)
if (!x.includes('android.intent.action.SEND')) {
  x = x.replace('</activity>', () =>
    '        <intent-filter>\n' +
    '            <action android:name="android.intent.action.SEND" />\n' +
    '            <category android:name="android.intent.category.DEFAULT" />\n' +
    '            <data android:mimeType="text/plain" />\n' +
    '        </intent-filter>\n' +
    '    </activity>');
  changed = true;
}

// Comandi vocali (Gemini / Assistente Google): "metti <brano> su Sbixify" arriva come intent
// MEDIA_PLAY_FROM_SEARCH con il testo cercato; l'app lo cerca e fa partire il primo risultato.
if (!x.includes('MEDIA_PLAY_FROM_SEARCH')) {
  x = x.replace('</activity>', () =>
    '        <intent-filter>\n' +
    '            <action android:name="android.media.action.MEDIA_PLAY_FROM_SEARCH" />\n' +
    '            <category android:name="android.intent.category.DEFAULT" />\n' +
    '        </intent-filter>\n' +
    '    </activity>');
  changed = true;
}

// Link sbixify://search/<testo> (Tasker, routine Samsung "Apri link"): cerca e fa partire il primo risultato
if (!x.includes('android:scheme="sbixify"')) {
  x = x.replace('</activity>', () =>
    '        <intent-filter>\n' +
    '            <action android:name="android.intent.action.VIEW" />\n' +
    '            <category android:name="android.intent.category.DEFAULT" />\n' +
    '            <category android:name="android.intent.category.BROWSABLE" />\n' +
    '            <data android:scheme="sbixify" />\n' +
    '        </intent-filter>\n' +
    '    </activity>');
  changed = true;
}

// App musicale riconoscibile dal sistema (elenco "Riproduci musica" delle routine Samsung, auto, assistenti)
if (!x.includes('BrowserStub')) {
  x = x.replace('</application>', () =>
    '    <service android:name="it.sbixify.app.BrowserStub" android:exported="true" android:foregroundServiceType="mediaPlayback">\n' +
    '        <intent-filter>\n' +
    '            <action android:name="android.media.browse.MediaBrowserService" />\n' +
    '        </intent-filter>\n' +
    '    </service>\n' +
    '    <receiver android:name="it.sbixify.app.MediaButtonReceiver" android:exported="true">\n' +
    '        <intent-filter>\n' +
    '            <action android:name="android.intent.action.MEDIA_BUTTON" />\n' +
    '        </intent-filter>\n' +
    '    </receiver>\n    </application>');
  changed = true;
}

if (!x.includes('UpdateReceiver')) {
  x = x.replace('</application>', () =>
    '    <receiver android:name="it.sbixify.app.UpdateReceiver" android:exported="false" />\n    </application>');
  changed = true;
}

if (changed) {
  fs.writeFileSync(p, x);
  console.log('AndroidManifest.xml aggiornato');
}
