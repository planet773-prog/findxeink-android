# FindXeink Android

Inoffizielle, native Android-App für FindXeink-E-Ink-Displays (Bluetooth LE), z. B. FindXeink F15 und baugleiche, umgelabelte Geräte (MeRealer u. a.).

Das BLE-Protokoll und die Bildaufbereitung sind eine Kotlin-Portierung der Browser-App
[Web FindXeink F15](https://github.com/DatDraggy/web-findXeink-f15) (MIT). Danke an deren Autoren für das Reverse Engineering.

> Nicht verbunden mit FindXeink, FINDN LTD oder Lenze Technology.

## Download

Das fertige APK liegt unter **[Releases](../../releases)**. Ein Build jedes Commits findet sich auch unter *Actions → Build APK → Artifacts*.

Installation: APK auf dem Handy öffnen und „Installation aus unbekannten Quellen“ erlauben. Das APK ist mit einem Debug-Schlüssel signiert, der bei jedem CI-Build neu sein kann; bei einem Update muss die alte Version deshalb eventuell zuerst deinstalliert werden.

## Funktionen

- Suchen und Verbinden (Filter auf Hersteller-ID 0x1A46 / Dienst 0x1644, optional alle Geräte)
- Displaygrösse und Farbtiefe automatisch aus dem Advertising
- MTU-Aushandlung (247) und daraus abgeleitete Paketgrösse, Rückfall auf 10-Byte-Pakete
- **Foto**: Ausschnitt (Füllen/Einpassen/Strecken), Zoom, Verschieben, Drehen, Helligkeit/Kontrast/Sättigung, Dithering (Floyd-Steinberg, Atkinson, Ordered, keins); Teilen aus der Galerie
- **Text**: automatische Schriftgrösse, Farbe und Hintergrund in den 4 Displayfarben
- **QR-Code**: wahlweise als Hauptbild oder als Kontaktbildschirm (C1/C2, Doppelklick am Display)
- Protokoll-Log für die Fehlersuche

## Wenn das Display nicht gefunden wird

1. **Standort einschalten.** Viele Android-Geräte liefern ohne Standort keine BLE-Treffer – ohne Fehlermeldung.
2. Offizielle App schliessen: Das Display akzeptiert nur eine Verbindung.
3. Falls das Display in den Android-Bluetooth-Einstellungen gekoppelt ist: Kopplung entfernen.
4. Taste am Display drücken, um es aufzuwecken, dann „Suchen“.
5. Notfalls „Alle Bluetooth-Geräte anzeigen“ aktivieren.

## Status

Getestete Basis: Protokoll-Unit-Tests mit echten Gerätemitschnitten aus dem Upstream-Projekt. Die Android-App selbst ist noch nicht auf allen Modellen getestet; Rückmeldungen mit Log bitte als Issue.

## Bauen

```
gradle :app:assembleRelease
```
(Gradle 8.11, JDK 17, Android SDK 35). Der GitHub-Actions-Workflow baut bei jedem Push und veröffentlicht das APK als Release `v<versionName>` (für eine neue Version `versionName` in `app/build.gradle.kts` erhöhen).
