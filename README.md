# ZylinderScan

Android-App, die aus einem ARCore-Schwenk um die Kante einer geöffneten Tür die beiden Längen eines Schließzylinders misst. Gemessen wird jeweils von der Mitte des Stulpschraubenkopfs entlang der Zylinderachse bis zur Außenfläche der Rosette oder des Schilds. Knäufe zählen nicht mit. Der Schraubenkopf dient als Nullpunkt und als Maßstab. Die App benötigt ein Gerät mit ARCore ([Googles Geräteliste](https://developers.google.com/ar/devices)). Die Depth API ist optional: Sie hilft nur beim Zielen, die angetippte Schraube im Raum zu verorten (höchstens 20 s je Besuch des Kamerabildschirms, während der Suche nach einem Tippen immer), und ist während der Aufnahme aus. Die Messung nutzt die Kamerabilder. Die App wählt das größte Kamerabild bis 2,1 Megapixel und meldet, wenn das Gerät weniger als 1280×720 liefert.

## APK bauen

Projekt in Android Studio öffnen und mit JDK 17 und Android SDK 35 synchronisieren. Alternativ mit Gradle im Projektordner bauen.

```sh
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Messung

1. Tür öffnen und während der Aufnahme stillhalten.
2. ZylinderScan starten, Kamerazugriff erlauben und bei Bedarf Google Play-Dienste für AR einrichten.
3. Schraubenkopfdurchmesser im Chip unten links prüfen (`⌀ 9,2 mm`, antippen zum Ändern). Der Wert legt den Maßstab fest und darf nicht leer sein.
4. Von vorn auf den Stulp schauen (25–35 cm) und im Kamerabild auf die Stulpschraube direkt unter dem Riegel tippen. Die App sucht im Umkreis von 60 Bildpunkten um den Tipp nach dem runden Kopf (`ScrewFinder.snap`) und legt den Tippstrahl durch seine Mitte; findet sie keinen, gilt der Tipp selbst. Erst danach ist der Auslöser aktiv. Dann nach links gehen, bis die linke Rosette im Bild ist, den runden Auslöser tippen und langsam über den Stulp bis zur rechten Rosette schwenken. Ein erneutes Tippen vor der Aufnahme setzt die Schraube neu. Seit 0.2-b12 wird der Tipp nur gespeichert (scan.json `screw_tap`, Tippbild `tap/`); die Auswertung sucht die Schraube weiterhin selbst.
5. Die Scan-Führung zeigt einen Ring auf der angetippten Schraube (im Code weiterhin „lock“) und einen Punkt in der Bildmitte, die Pille immer genau einen Hinweis (mindestens 0,6 s lang): „Noch 10 cm tiefer“ oder „Noch 10 cm höher“ (auf 5 cm gerundet), wenn die Kamera entlang der Schwerkraft mehr als max(4 cm, Abstand · tan 15°) über oder unter der Schraube ist (bei 30 cm etwa 8 cm), „Näher ran“ oder „Etwas weiter weg“ außerhalb von 25–35 cm, „Schraube in die Mitte“, wenn die Schraube das mittlere halbe Bild verlässt, sonst „Gut so“. Nach dem Tippen trianguliert die App die Schraube (`LockTriangulator`): Sie sucht den Bildausschnitt um den Tippunkt in den folgenden Kamerabildern entlang des Tippstrahls wieder, die Pille zeigt dabei „Handy leicht bewegen“. Die Schraube steht fest, sobald drei Treffer aus bewegter Kamera auf 1,5 cm übereinstimmen. ARCore-Tiefe, Ebenen, Featurepunkte und Punktwolke werden nur noch protokolliert (scan.json `lock.tries_log`), denn ARCore nennt seine Tiefe erst ab 50 cm genau und auf glatten Flächen ungenau. Nach 6 s ohne Übereinstimmung setzt die App die Schraube 30 cm entlang des Strahls. Dann ist der Ring gestrichelt, und Höhen- und Abstandshinweise entfallen. Grenzwerte stehen in `ScanGuide`.
6. Die Draufsicht über dem Auslöser füllt sich mit dem Schwenkwinkel aus der ARCore-Pose (keine Bilderkennung): Ziel sind 140°, die Schritte Seite links, Stulp und Seite rechts wechseln nach je einem Drittel. Dreht man länger als 0,5 s schneller als 25°/s, zeigt die Pille „Langsamer schwenken“.
7. Die Aufnahme endet von selbst, sobald der Schwenk vollständig ist und mindestens 40 Bilder vorliegen, spätestens nach 15 s. Ist der Schwenk dann noch nicht vollständig, wird ab 85 % trotzdem ausgewertet, darunter nur der Teilscan gespeichert. Der Auslöser stoppt jederzeit (Teilscan ohne Messung).
8. Danach erscheint die Maßzeichnung mit beiden Längen, zum Beispiel links `30,4` und rechts `35,2`. Links und rechts gelten mit Blick auf den Stulp. **Seiten tauschen** vertauscht nur die Beschriftung Innen und Außen. `Gesamt` ist die Summe der angezeigten, gerundeten Werte.
9. **Kontrollbild** zeigt das ausgewertete Bild mit Schraubenkopf gelb, linker Rosette grün (L) und rechter magenta (R). Das Teilen-Symbol exportiert die ZIP-Datei.

Jeder Scan landet im **Verlauf** (Symbol neben dem Auslöser) im privaten App-Speicher (`files/scans/<id>/`), auch Teilscans und Scans ohne Messung. Der Verlauf zeigt Datum, beide Längen und den belegten Speicher; einzelne Scans lassen sich mit 5 s Rückgängig löschen, **Alle löschen** fragt nach. Geteilt wird über einen eigenen, nur lesenden ContentProvider (`dev.zylinderscan.scans`) mit befristeter Leseberechtigung.

Bilder werden nach Schwenkwinkel statt nach Zeit gespeichert: ein neues Bild erst nach 3° Drehung seit dem letzten gespeicherten Bild (in beide Richtungen) und frühestens nach 150 ms, nur bei aktivem Tracking, höchstens 60 Bilder.

In Debug-Builds zeigt ein Demo-Modus alle Zustände mit Beispieldaten, ohne ARCore:

```sh
adb shell am start -n dev.zylinderscan/.ScanActivity --ez demo true --es demo_state result
```

Zustände: `preparing`, `ready`, `editing`, `help`, `recording`, `fast`, `more`, `analysing`, `result`, `failure`, `partial`, `control`, Verlauf `history`, `history-empty`, `history-undo`, `history-clear`, `history-entry` und Scan-Führung `guide-tap`, `guide-search`, `guide-high`, `guide-far`, `guide-ok`, `guide-edge`, `guide-estimated`. Ohne `demo_state` startet die Demo bereit; ein Tippen ins Bild setzt die Schraube, der Auslöser spielt danach einen ganzen Scan durch. Der Demo-Verlauf liegt nur im Speicher.

## Datenformat (Version 2)

`scan.json` enthält `version` (2), Gerätebezeichnung, `screw_head_diameter_mm`, `depth_enabled` (immer `false`, `depth_frames` 0), Bildgröße (`image_width`, `image_height`), Bildanzahl, `complete`, `frame_files`, `gray_frames`, `lock` und `screw_tap`. `complete` zeigt, ob der Schwenk vollständig war und ausgewertet wurde. `lock` enthält den angetippten Punkt (seit 0.2-b12 die Schraube, davor das Schloss) in Ankerkoordinaten (`point_in_anchor_m`) , `method` (`depth`, `depth_image`, `plane`, `feature_point`, `point_cloud` oder `assumed`), die Suchdauer `wait_ms`, die Versuche `tries` (Bilder) und `depth_images` (Bilder mit Tiefenbild während der Suche). `screw_tap` (seit 0.2-b12) beschreibt den Schraubentipp: `view_tap` (Bildschirm, 0–1), `image_tap_px` (Tippbild), `snap` (`u`, `v`, `r_px`, `coverage` des gefundenen Kopfs oder `null`), `snap_window_px`, `snap_ms`, `pose` (`tap_anchor` oder `raw`), `raw_camera_to_anchor_translation_m`/`raw_camera_to_anchor_rotation_xyzw` (Kamerapose aus der Weltpose beim Tippen) und `ms_before_start`. Das Tippbild selbst liegt in `tap/gray.png` und `tap/frame.json` (Format wie unten; die Pose folgt einem ARCore-Anker an der Tippkamera). Debug-Builds schreiben zusätzlich `debug_frame_times_ms` (p50/p95 je Messgröße, `writer_busy_skips`, `gray_png_total`). Ein Scan enthält höchstens 60 Bilder. Für jedes Bild enthält `frames/<n>/` folgende Dateien.

- `gray.png` (seit 0.2-b4) speichert die Helligkeit (Y-Ebene) des Kamerabilds in nativer Orientierung verlustfrei als 8-Bit-Graustufen-PNG (seit 0.2-b12 mit Paeth-Filter und reiner Huffman-Kodierung, etwa 0,4 MB je Bild). Die Auswertung nutzt diese Pixel; die PNGs entstehen nach der Aufnahme parallel zur Auswertung. Bilder, die die Auswertung aus Speichermangel nicht behält, bekommen ihr `gray.png` sofort bei der Aufnahme.
- `color.jpg` gibt es nur in Scans bis 0.2-b11 (Farbbild, von der App nie gelesen). Scans vor 0.2-b4 ohne `gray.png` werden aus `color.jpg` gelesen.
- `frame.json` enthält Zeitstempel in Nanosekunden, Intrinsik des Kamerabildes und die Pose im lokalen Ankerkoordinatensystem. Die Translation ist in Metern und das Quaternion ist als `[x,y,z,w]` gespeichert. Es gilt die ARCore-Kamerakonvention mit Blickrichtung entlang −Z. `gravity_up_in_anchor` ist die Richtung „oben“ (ARCore-Welt +Y) im Ankerkoordinatensystem zu diesem Bild. Soweit das Gerät sie meldet, folgen `lens_focus_distance_diopters` (1/m), `exposure_time_ns`, `af_mode` und `af_state`.
- `depth.u16le` und `confidence.u8` gibt es nur in Scans von 0.2 und früher (Z-Tiefe in Millimetern als vorzeichenlose 16-Bit-Werte und Konfidenz, zeilenweise ohne Padding; `image_px_at_depth_basis` bildet die normierten Tiefenkoordinaten `(0,0)`, `(1,0)` und `(0,1)` auf Punkte im Kamerabild ab).

`analysis.json` gibt es nur bei vollständigen Scans. Es enthält `ok`, `failure`, `leftMm`, `rightMm` (Maßstab des Schraubenkopfs), `arcoreLeftMm`, `arcoreRightMm` (ARCore-Maßstab), `scale`, `axis`, `circles` (`screw`, `leftFace`, `rightFace` mit `center`, `normal` und `radius` in Ankerkoordinaten und Metern), `overviewFrame` (Bildnummer `<n>` des Übersichtsbilds) und `diagnostics`. Nicht bestimmte Werte sind `null`.

## Tests mit JDK 17

Komponentenprüfung der Pixelfunktionen:

```sh
check_dir=$(mktemp -d)
javac -d "$check_dir" app/src/main/java/dev/zylinderscan/ScanPixels.java tests/ScanPixelsTest.java
java -ea -cp "$check_dir" dev.zylinderscan.ScanPixelsTest
```

Schwenkführung (`SweepTracker`) mit synthetischen Kameraposen, Scan-Führung (`ScanGuide`: Hinweisreihenfolge, 0,6 s Haltezeit, Tippstrahl, Punktwolke), Graustufen-PNG (`PngGray`, Rundlauf über ImageIO und ZIP) und Frame-Zeiten-Statistik, ohne Rendering:

```sh
check_dir=$(mktemp -d)
javac -d "$check_dir" -sourcepath app/src/main/java -cp tests tests/*.java
for t in SweepTrackerTest ScanGuideTest PngGrayTest FrameTimesTest; do java -ea -cp "$check_dir" dev.zylinderscan.$t; done
```

Auswertung mit synthetischen Daten und mit einer echten Scan-ZIP. `-sourcepath` übersetzt die benötigten Klassen ohne Android-Abhängigkeiten mit.

```sh
check_dir=$(mktemp -d)
javac -d "$check_dir" -sourcepath app/src/main/java -cp tests tests/*.java
java -ea -cp "$check_dir" dev.zylinderscan.AnalyzerSyntheticTest
java -ea -cp "$check_dir" dev.zylinderscan.LockTriangulatorTest   # Tipp-Triangulation bei kleiner Handbewegung
java -ea -cp "$check_dir" dev.zylinderscan.ScrewSnapTest         # Schraubensuche um den Tipp, Tippbild in der ZIP
java -cp "$check_dir" dev.zylinderscan.AnalyzeZip ZylinderScan-1234567890.zip
```
