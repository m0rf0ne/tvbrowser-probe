# Testprotokoll Phase 0

Pro Testgerät eine Kopie ausfüllen und den JSON-Diagnosebericht beilegen.

**Gerät:** _______________ (Hersteller, Modell, RAM)
**Android-/Google-TV-Version:** _______  **WebView-Version (aus Bericht):** _______
**Widevine-Level (aus Bericht):** L1 / L3 / keins  **Datum / Tester:** _______

Ergebnis: ✅ funktioniert · ⚠️ teilweise / mit Workaround · ❌ funktioniert nicht

## Verbindung

| Test | Ergebnis | Notiz |
|------|----------|-------|
| QR-Code scannen, Fernbedienung verbindet sich | | |
| Latenz (oben rechts), typischer Wert in ms | | |
| Zeiger bewegt sich flüssig | | |
| Klick, Scrollen, Text in ein Suchfeld tippen | | |
| Text mit Umlauten (ä, ö, ü, ß) | | |
| WLAN am iPhone kurz aus und wieder an: Verbindung kommt automatisch zurück | | |
| TV-App schließen und neu öffnen: alter QR-Link schlägt fehl, neuer funktioniert | | |

## Video-Experimente (Shaka-Demo, hls.js, MDN)

| Test | per JavaScript | nativer Tap | Fehlermeldung im Protokoll |
|------|----------------|-------------|----------------------------|
| Wiedergabe starten | | | |
| Pause | | | |
| Vollbild | | | |
| Steuerung eines Videos im iframe (MDN) | | | |
| Maximieren (CSS) als Vollbild-Ersatz | | – | |
| Widevine-Stream (Shaka / dash.js) spielt | | | |

## DramaBox (DB-001 bis DB-010 aus dem SRS)

| ID | Test | Ergebnis | Notiz (User-Agent-Modus, Fehler) |
|----|------|----------|----------------------------------|
| DB-001 | Seite lädt (keine Umleitung auf App-Store/intent://) | | |
| DB-002a | Login per E-Mail | | |
| DB-002b | Login per Google/Facebook/Apple | | |
| DB-003 | Serie/Episode auswählen | | |
| DB-004 | Wiedergabe startet (welcher Weg: JS / Tap) | | |
| DB-005 | Vollbild (welcher Weg) | | |
| DB-006 | Pause über iPhone | | |
| DB-007 | Scrollen über iPhone | | |
| DB-008 | Nächste Episode | | |
| DB-009 | App schließen/öffnen → noch eingeloggt | | |
| DB-010 | Desktop-User-Agent: Verhalten anders? | | |
| – | Bezahlte Episoden im Web freischaltbar? | | |
| – | Stream-Typ laut Statuszeile (Datei / HLS / MSE / DRM) | | |

## Erkennung

| Test | Ergebnis |
|------|----------|
| httpbin.org/headers: enthält `X-Requested-With`? (mit/ohne Unterdrückung) | |
| Google-Login: `disallowed_useragent`? (Standard / ohne „wv“ / Desktop) | |

## Stabilität (schwaches Gerät)

| Test | Ergebnis |
|------|----------|
| 10 Minuten DramaBox/YouTube ohne App-Absturz | |
| „RENDERER BEENDET“ im Protokoll? Wie oft? Seite automatisch neu geladen? | |

## Entscheidung

- [ ] **Weiter mit WebView**: Kernablauf funktioniert auf ≥ 2 Geräten
- [ ] **Weiter mit Einschränkungen**: _______________
- [ ] **Engine-Strategie ändern / Referenzfall überdenken**: Begründung _______________
