# TV Browser Probe – Phase-0-Machbarkeitstest

Ein kleiner Prototyp für **Android TV / Google TV**. Er prüft auf echter Hardware, ob die riskantesten Annahmen aus dem SRS halten, bevor in die vollständige Oberfläche investiert wird.

Das iPhone steuert den TV über eine **Webseite, die die TV-App selbst ausliefert**. Man scannt den QR-Code am TV, und Safari öffnet die Fernbedienung. Für den Test ist also noch keine iOS-App und kein Apple-Developer-Konto nötig.

## Was getestet wird (Bezug zum Premortem)

| # | Hypothese | Wie man sie prüft |
|---|-----------|-------------------|
| H1 | Befehle vom iPhone müssen als **native Eingabe** ankommen. JS-Aufrufe wie `play()` oder `requestFullscreen()` werden ohne echte Nutzergeste blockiert. | Fernbedienung → „Video · Experimente“: „Play/Pause per JavaScript“ mit „Tap aufs Video (nativ)“ vergleichen, ebenso „Vollbild per JS“ mit „Tap + Vollbild“ |
| H2 | Vollbild funktioniert nur, wenn `onShowCustomView` umgesetzt ist. | Vollbild im Player auslösen. Im Protokoll steht „Vollbild aktiv (onShowCustomView)“ |
| H3 | Player in **iframes** lassen sich erkennen und steuern. | MDN-Kachel öffnen. Die Statuszeile der Fernbedienung zeigt „im iframe“, und die Steuerung wirkt |
| H4 | DramaBox lädt in der WebView, ohne dass die Seite auf die App umleitet. | DramaBox öffnen und das Protokoll auf „intent:// blockiert“ oder HTTP 403 prüfen. Dann den User-Agent umstellen |
| H5 | Google-Login in der WebView ist gesperrt. | Kachel „Google-Login“: Erscheint `disallowed_useragent`? |
| H6 | Widevine/DRM ist verfügbar, und das Level ist bekannt. | Auf der Startseite „Bericht erstellen“ antippen. Relevant sind `widevine.securityLevel` und die `eme`-Einträge |
| H7 | Renderer-Abstürze auf schwacher Hardware führen nicht zum App-Absturz. | Schwere Seiten auf einem 2-GB-Gerät öffnen. Im Protokoll erscheint „RENDERER BEENDET“, danach lädt die Seite neu |
| H8 | Erkennung und Verbindung funktionieren im echten Heim-WLAN. | Den QR-Code scannen. Ein WLAN-Abbruch wird automatisch überbrückt (Status oben). Die Latenz steht oben rechts |

**Abbruchkriterium:** Wenn auf zwei Testgeräten keine DramaBox-Episode per iPhone gestartet und im Vollbild angezeigt werden kann, auch nicht über den nativen Weg, wird die Engine-Strategie geändert, bevor Phase 1 beginnt.

## Installation auf dem Fernseher

Das fertige APK: `dist/tvbrowser-probe-debug.apk`

**Variante A – adb (empfohlen):**
1. Am TV: Einstellungen → System → Info → 7× auf „Android TV OS-Build“ klicken. Dann unter Entwickleroptionen „USB-/Netzwerk-Debugging“ aktivieren.
2. Am Rechner:
   ```
   adb connect <TV-IP>:5555
   adb install dist/tvbrowser-probe-debug.apk
   ```
**Variante B – ohne Rechner:** Das APK über eine Sideload-App (z. B. „Downloader“ oder „Send Files to TV“) auf den TV bringen. Dafür „Unbekannte Apps installieren“ für diese App erlauben.

Danach „TV Browser Probe“ im Launcher starten.

## Benutzung

1. Die App zeigt rechts einen QR-Code. iPhone im **gleichen WLAN** → Kamera → QR-Code scannen → Link in Safari öffnen.
2. Am iPhone steuern:
   - Touchpad: Zeiger bewegen, Tippen = Klick, zwei Finger = scrollen
   - URL senden, Text tippen
   - Video-Experimente
3. Mit der TV-Fernbedienung: Pfeile = Zeiger, OK = Klick, **OK lang** = QR-Panel, Zurück = zurück.
4. Zu jedem Testgerät einen **Diagnosebericht** erstellen („Speichern“ legt eine JSON-Datei auf dem iPhone ab) und `TESTPROTOKOLL.md` ausfüllen.

Debugging: Bei aktivem adb lässt sich die WebView am Rechner in Chrome unter `chrome://inspect` untersuchen.

## Selbst bauen

```
./gradlew assembleDebug        # benötigt JDK 17+ und das Android SDK (Platform 35)
```
Alternativ baut der GitHub-Actions-Workflow (`.github/workflows/build.yml`) das APK bei jedem Push.

## Bewusste Grenzen dieses Prototyps (nicht für Produktion)

- **Kein TLS:** Die Verbindung läuft per Klartext-HTTP im LAN. Geschützt ist sie nur durch ein zufälliges Token im QR-Code, das bei jedem App-Start neu erzeugt wird. Für das Produkt gilt: selbstsigniertes Zertifikat und Pinning über den Fingerprint im QR-Code (siehe Premortem, Punkt 4).
- **Die JS-Bridge `tvbBridge` ist für alle Seiten sichtbar.** Eine Webseite könnte also Nachrichten an die App schicken. Das reicht für einen Test, im Produkt muss es abgesichert werden.
- Das Unterdrücken des X-Requested-With-Headers nutzt eine API, die in androidx.webkit als intern markiert ist. Sie kann auf neueren WebView-Versionen fehlen.
- Die Client Hints (`Sec-CH-UA-Platform: Android`) werden nicht angepasst. Der Desktop-User-Agent ist deshalb nicht vollständig getarnt.
- Bonjour (`_tvbrowser._tcp`) wird schon veröffentlicht, aber noch von keiner iOS-App genutzt.
