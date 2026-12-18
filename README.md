# ZylinderScan

Android-App, die aus einem ARCore-Schwenk um die Kante einer geöffneten Tür die beiden Längen eines Schließzylinders misst. Gemessen wird jeweils von der Mitte des Stulpschraubenkopfs entlang der Zylinderachse bis zur Außenfläche der Rosette oder des Schilds. Knäufe zählen nicht mit. Der Schraubenkopf dient als Nullpunkt und als Maßstab. Die App benötigt ein Gerät mit ARCore ([Googles Geräteliste](https://developers.google.com/ar/devices)). Die Depth API ist optional: Sie hilft nur beim Zielen, die angetippte Schraube im Raum zu verorten (höchstens 20 s je Besuch des Kamerabildschirms, während der Suche nach einem Tippen immer), und ist während der Aufnahme aus. Die Messung nutzt die Kamerabilder. Die App wählt das größte Kamerabild bis 2,1 Megapixel und meldet, wenn das Gerät weniger als 1280×720 liefert.

## APK bauen

Projekt in Android Studio öffnen und mit JDK 17 und Android SDK 35 synchronisieren. Alternativ mit Gradle im Projektordner bauen.

```sh
./gradlew :app:assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

Seit 0.2-b15 ist die Test-APK der Release-Build (nicht debuggable, mit dem Debug-Schlüssel signiert, installiert sich also über ältere Debug-APKs). Grund: Eine echte Auswertung (61 Bilder) brauchte in der debuggable b14 auf dem Pixel 7a etwa 36 s; im Emulator rechnete dieselbe Auswertung debuggable 86–110 s, nicht debuggable 6,5–7,6 s, mit gleichem Ergebnis. `assembleDebug` bleibt für den Demo-Modus.

## Messung

1. Tür öffnen und während der Aufnahme stillhalten.
2. ZylinderScan starten, Kamerazugriff erlauben und bei Bedarf Google Play-Dienste für AR einrichten.
3. Schraubenkopfdurchmesser im Chip unten links prüfen (`⌀ 9,2 mm`, antippen zum Ändern). Der Wert legt den Maßstab fest und darf nicht leer sein.
4. Von vorn auf den Stulp schauen (23–40 cm) und im Kamerabild auf die Stulpschraube direkt unter dem Riegel tippen. Die App sucht im Umkreis von 60 Bildpunkten um den Tipp nach dem runden Kopf (`ScrewFinder.snap`) und legt den Tippstrahl durch seine Mitte; findet sie keinen, gilt der Tipp selbst. Seit 0.2-b14 startet der Tipp die Aufnahme selbst, sobald die Schraube mit gemessenem Abstand steht (vorher folgte noch der Auslöser, den Tester für einen Fotoauslöser hielten); beim gestrichelten Ring (Abstand nur angenommen) wartet die App weiter auf den Auslöser. Dann, mit dem Punkt im Ring, langsam nach links um die Tür herum gehen, bis die linke Rosette fast von vorn zu sehen ist, danach nach rechts über die Schraube, bis die rechte Rosette fast von vorn zu sehen ist (seit 0.2-b13; die Reihenfolge ist frei). Hoch- und Querformat gehen beide (`fullSensor`); die Bilder bleiben in Sensororientierung, die Auswertung hängt nicht von der Haltung ab. Der Auslöser stoppt die Aufnahme; danach startet ein neuer Tipp auf die Schraube die nächste. Seit 0.2-b15 verwirft ein Tipp auf einen Schraubenkopf während der Aufnahme sie, solange keine Seite 25 % ihres Schwenks erreicht hat, und setzt die Schraube neu (nichts wird gespeichert); die neue Aufnahme behält die Blickrichtung des ersten Tipps als Nullpunkt. Ein Tipp ohne Schraubenkopf darunter oder später im Schwenk wird ignoriert. Seit 0.2-b12 wird der Tipp gespeichert (scan.json `screw_tap`, Tippbild `tap/`); die Auswertung sucht die Schraube weiterhin selbst. Seit 0.2-b13 setzt die App den Ring sofort, wenn sie den Kopf gefunden hat: Abstand = fx · Kopfdurchmesser / (2 · Radius in Bildpunkten) (`ScanGuide.screwDistance`, Methode `screw_size`); sonst trianguliert sie wie unten. Seit 0.2-b15 wird der Abstand mit (1 + cos ε)/2 verkürzt, ε = Winkel des Tippstrahls zur Waagerechten: Von oben oder unten ist der Kopf eine Ellipse, der gefundene Kreis zu klein, der Ring lag zu tief (Tipp 36° von oben: 8 % zu weit, korrigiert −2,3 %; 16° von oben: 1,5 %, korrigiert −0,4 %, je gegen die über den Scan triangulierte Schraube).
5. Die Scan-Führung zeigt einen Ring auf der angetippten Schraube (im Code weiterhin „lock“) und einen Punkt in der Bildmitte, die Pille immer genau einen Hinweis (mindestens 0,6 s lang): „Noch 10 cm tiefer“ oder „Noch 10 cm höher“ (auf 5 cm gerundet), wenn die Kamera entlang der Schwerkraft mehr als max(6 cm, Abstand · tan 22°) über oder unter der Schraube ist (bei 30 cm etwa 12 cm), „Näher ran“ oder „Etwas weiter weg“ außerhalb von 23–40 cm (seit 0.2-b14, vorher 4 cm/15° und 25–35 cm: ein Tester bekam bei 23–36 cm und 4–9 cm über der Schraube in 19 von 60 Bildern einen Hinweis; synthetisch mit Posenrauschen bei 0,34–0,42 m bis 0,76 mm Fehler, bei 0,17–0,23 m bis 1,23 mm), „Schraube in die Mitte“, wenn die Schraube das mittlere halbe Bild verlässt, sonst „Gut so“. Nach dem Tippen trianguliert die App die Schraube (`LockTriangulator`): Sie sucht den Bildausschnitt um den Tippunkt in den folgenden Kamerabildern entlang des Tippstrahls wieder, die Pille zeigt dabei „Handy leicht bewegen“. Die Schraube steht fest, sobald drei Treffer aus bewegter Kamera auf 1,5 cm übereinstimmen. ARCore-Tiefe, Ebenen, Featurepunkte und Punktwolke werden nur noch protokolliert (scan.json `lock.tries_log`), denn ARCore nennt seine Tiefe erst ab 50 cm genau und auf glatten Flächen ungenau. Nach 6 s ohne Übereinstimmung setzt die App die Schraube 30 cm entlang des Strahls. Dann ist der Ring gestrichelt, und Höhen- und Abstandshinweise entfallen. Grenzwerte stehen in `ScanGuide`.
6. Die Draufsicht über dem Auslöser (im Querformat links unten) füllt sich je Seite mit dem Schwenkwinkel aus der ARCore-Pose (keine Bilderkennung, `SweepTracker`): Nullpunkt ist die Blickrichtung beim Schraubentipp, Ziel sind 70° nach jeder Seite (seit 0.2-b19, vorher 60°: die zweite Seite endete genau am Ziel und deckte die Rosette schlechter ab; synthetisch mit Posenrauschen bei 1920 px: bis 1,35 mm Fehler bei 40°, bis 0,65 mm bei 50°, bis 0,60 mm bei 60°, bis 0,55 mm bei 70°). Ein Pfeil zeigt die Seite, die noch fehlt, die Pille sagt „Langsam nach links herum“ bzw. „Jetzt nach rechts herum“. Dreht man länger als 0,5 s schneller als 25°/s, zeigt die Pille „Langsamer schwenken“. Seit 0.2-b13 greift auch der Neigungshinweis (seit 0.2-b14 ab 25° von oben oder unten).
7. Die Aufnahme endet von selbst, sobald beide Seiten vollständig sind und mindestens 30 Bilder vorliegen, spätestens nach 45 s. Hat dann eine Seite weniger als 50°, nennt die Meldung die fehlende Seite. Seit 0.2-b17 stoppt der Auslöser erst nach Rückfrage (`StopGuard`): Haben beide Seiten mindestens 50°, stoppt er sofort; sonst zeigt der erste Tipp 3 s lang „Noch nicht fertig – weiter nach links/rechts schwenken · erneut tippen beendet“, und erst ein zweiter Tipp in dieser Zeit stoppt. Seit 0.2-b17 wird jede Aufnahme ausgewertet, auch ein Teilscan.
8. Danach erscheint die Maßzeichnung mit beiden Längen in Millimetern mit zwei Nachkommastellen (34,694 → `34,69`; seit 0.2-b19, in 0.2-b17/b18 ganze Millimeter, davor eine Nachkommastelle). Die vollen Werte stehen in `analysis.json`. Links und rechts gelten mit Blick auf den Stulp. **Seiten tauschen** vertauscht nur die Beschriftung Innen und Außen. `Gesamt` ist die Summe der angezeigten Werte. Hat die Auswertung Zweifel (eine Rosette nur unsicher erkannt, Beschläge nicht parallel, Stufe am Beschlag, Schraubenmaßstab unplausibel, Teilscan), zeigt sie die Werte trotzdem, mit dem Stempel **Unsicher** und dem Grund; eine Seite ohne jeden Kandidaten zeigt `–`.
9. **Kontrollbild** zeigt das ausgewertete Bild mit Schraubenkopf gelb, linker Rosette grün (L) und rechter magenta (R). Das Teilen-Symbol exportiert die ZIP-Datei.

Jeder Scan landet im **Verlauf** (Symbol neben dem Auslöser) im privaten App-Speicher (`files/scans/<id>/`), auch Teilscans und Scans ohne Messung. Der Verlauf zeigt Datum, beide Längen und den belegten Speicher; einzelne Scans lassen sich mit 5 s Rückgängig löschen, **Alle löschen** fragt nach. Geteilt wird über einen eigenen, nur lesenden ContentProvider (`dev.zylinderscan.scans`) mit befristeter Leseberechtigung.

Bilder werden nach Schwenkwinkel statt nach Zeit gespeichert: seit 0.2-b13 höchstens ein Bild je 2°-Winkelbereich (Hin- und Rückweg teilen sich die Bereiche) und frühestens nach 150 ms, nur bei aktivem Tracking. Seit 0.2-b14 hat jede Seite ihr eigenes Budget von 32 Bereichen bis 64° (`FrameBudget`, höchstens 64 Bilder); vorher galten 60 Bilder insgesamt, und ein Testscan mit Schwenk bis −72° links bekam rechts nur Bilder bis +48°.

In Debug-Builds zeigt ein Demo-Modus alle Zustände mit Beispieldaten, ohne ARCore:

```sh
adb shell am start -n dev.zylinderscan/.ScanActivity --ez demo true --es demo_state result
```

Zustände: `preparing`, `ready`, `editing`, `help`, `recording`, `fast`, `more`, `analysing`, `result`, `failure`, `partial`, `control`, Verlauf `history`, `history-empty`, `history-undo`, `history-clear`, `history-entry` und Scan-Führung `guide-tap`, `guide-search`, `guide-high`, `guide-far`, `guide-ok`, `guide-edge`, `guide-estimated`. Ohne `demo_state` startet die Demo bereit; ein Tippen ins Bild setzt die Schraube und spielt einen ganzen Scan durch. Der Demo-Verlauf liegt nur im Speicher.

## Datenformat (Version 2)

`scan.json` enthält `version` (2), Gerätebezeichnung, `screw_head_diameter_mm`, `depth_enabled` (immer `false`, `depth_frames` 0), Bildgröße (`image_width`, `image_height`), Bildanzahl, `complete`, `frame_files`, `gray_frames`, `lock` und `screw_tap`. `complete` zeigt, ob der Schwenk vollständig war. Seit 0.2-b17 kommen `app_version` und `capture` hinzu: `stop` (`sweep_complete`, `time_limit`, `shutter`, `paused`, `camera_error` oder `export_error`), `duration_ms` sowie `left_deg` und `right_deg` (weitester Schwenk je Seite). `lock` enthält den angetippten Punkt (seit 0.2-b12 die Schraube, davor das Schloss) in Ankerkoordinaten (`point_in_anchor_m`) , `method` (`depth`, `depth_image`, `plane`, `feature_point`, `point_cloud` oder `assumed`), die Suchdauer `wait_ms`, die Versuche `tries` (Bilder) und `depth_images` (Bilder mit Tiefenbild während der Suche). `screw_tap` (seit 0.2-b12) beschreibt den Schraubentipp: `view_tap` (Bildschirm, 0–1), `image_tap_px` (Tippbild), `snap` (`u`, `v`, `r_px`, `coverage` des gefundenen Kopfs oder `null`), `snap_window_px`, `snap_ms`, `pose` (`tap_anchor` oder `raw`), `raw_camera_to_anchor_translation_m`/`raw_camera_to_anchor_rotation_xyzw` (Kamerapose aus der Weltpose beim Tippen) und `ms_before_start`. Das Tippbild selbst liegt in `tap/gray.png` und `tap/frame.json` (Format wie unten; die Pose folgt einem ARCore-Anker an der Tippkamera). `analysis_ms` (seit 0.2-b15, auch in `analysis.json`) ist die Rechenzeit der Auswertung, `null` ohne Auswertung. Seit 0.2-b15 schreibt jeder Build zusätzlich `debug_frame_times_ms` (p50/p95 je Messgröße, `writer_busy_skips`, `gray_png_total`). Ein Scan enthält höchstens 64 Bilder. Für jedes Bild enthält `frames/<n>/` folgende Dateien.

- `gray.png` (seit 0.2-b4) speichert die Helligkeit (Y-Ebene) des Kamerabilds in nativer Orientierung verlustfrei als 8-Bit-Graustufen-PNG (seit 0.2-b12 mit Paeth-Filter und reiner Huffman-Kodierung, etwa 0,4–0,7 MB je Bild bei 1920×1080, je nach Motiv). Die Auswertung nutzt diese Pixel; die PNGs entstehen nach der Aufnahme parallel zur Auswertung. Bilder, die die Auswertung aus Speichermangel nicht behält, bekommen ihr `gray.png` sofort bei der Aufnahme.
- `color.jpg` gibt es nur in Scans bis 0.2-b11 (Farbbild, von der App nie gelesen). Scans vor 0.2-b4 ohne `gray.png` werden aus `color.jpg` gelesen.
- `frame.json` enthält Zeitstempel in Nanosekunden, Intrinsik des Kamerabildes und die Pose im lokalen Ankerkoordinatensystem. Die Translation ist in Metern und das Quaternion ist als `[x,y,z,w]` gespeichert. Es gilt die ARCore-Kamerakonvention mit Blickrichtung entlang −Z. `gravity_up_in_anchor` ist die Richtung „oben“ (ARCore-Welt +Y) im Ankerkoordinatensystem zu diesem Bild. Soweit das Gerät sie meldet, folgen `lens_focus_distance_diopters` (1/m), `exposure_time_ns`, `af_mode` und `af_state`.
- `depth.u16le` und `confidence.u8` gibt es nur in Scans von 0.2 und früher (Z-Tiefe in Millimetern als vorzeichenlose 16-Bit-Werte und Konfidenz, zeilenweise ohne Padding; `image_px_at_depth_basis` bildet die normierten Tiefenkoordinaten `(0,0)`, `(1,0)` und `(0,1)` auf Punkte im Kamerabild ab).

`analysis.json` gibt es seit 0.2-b17 bei jedem Scan mit Bildern (davor nur bei vollständigen). Es enthält `ok` (`false`, sobald die Auswertung Zweifel hat; `failure` nennt sie, `leftMm`/`rightMm` enthalten trotzdem jeden berechneten Wert), `failure`, `leftMm`, `rightMm` (Maßstab des Schraubenkopfs), `arcoreLeftMm`, `arcoreRightMm` (ARCore-Maßstab), `scale`, `axis`, `circles` (`screw`, `leftFace`, `rightFace` mit `center`, `normal` und `radius` in Ankerkoordinaten und Metern), `overviewFrame` (Bildnummer `<n>` des Übersichtsbilds) und `diagnostics`. Nicht bestimmte Werte sind `null`.

Prüfungen der Auswertung (`CylinderAnalyzer`, seit 0.2-b13): Ein Rosettenkreis zählt nur, wenn er mindestens 40 % des Umfangs abdeckt, seine Kreisabweichung höchstens 1 Bildpunkt (bezogen auf fx = 986, bei größeren Bildern entsprechend mehr) beträgt und sein Rand mindestens doppelt so kontrastreich ist wie die Fläche 2 und 3,5 mm daneben (`rimContrast`; echte Ränder 2,4–10, Fehltreffer 1,0–1,7). Der Ersatz über die Beschlagplatte braucht mindestens 150 Randpunkte aus 6 Bildern. Seit 0.2-b18 gilt der ARCore-Maßstab (nach der Posenverfeinerung); der Schraubenkopf prüft ihn nur noch: Liegt sein gemessener Durchmesser nicht zwischen dem 0,90- und 1,10-Fachen des eingegebenen, gilt das Ergebnis als unsicher. Nullpunkt ist die angetippte Stulpschraube (Mitte höchstens 8 mm neben dem Tippstrahl). Bis 0.2-b17 setzte der Kopf der Nullpunktschraube den Maßstab. Fehlt eine Seite, nennt die Meldung sie („weiter nach links“ bzw. „rechts“). Seit 0.2-b14 prüft die Auswertung, ob 6 bis 20 mm weiter außen ein zweiter Rand gleicher Größe liegt (Randkontrast ab 1,6): Dann sitzt der Kreis auf dem Fuß eines gestuften Beschlags (Schutzrosette mit Kappe), und diese Seite bekommt keinen Wert. Im Testscan lag der Kreis rechts am Fuß (16,6 mm statt der Außenfläche), der Sockelrand 14 mm weiter außen hatte 1,8–2,1; richtige Treffer (diese Tür links, die erkannten Rosetten zweier Demo-Schloss-Scans) und synthetische Rosetten bleiben ab 6 mm bei höchstens 1,16.

Posen und Achse (seit 0.2-b18): Vor der Auswertung verfeinert das Handy die ARCore-Posen offline (`PoseRefiner`, Bündelausgleich über Bildmerkmale; unter 80 Merkmalsspuren bleiben die ARCore-Posen). Die Auswertung dreht danach die Schwenkrichtung um bis zu ±15° (3°-Schritte) dorthin, wo runde Ränder am stärksten stimmen, misst mit der alten und der gedrehten Richtung und behält die, deren gefundene Achse besser zu ihr passt.

Kappe (seit 0.2-b19): Trägt eine Rosette eine erhöhte Kappe beliebiger Form (etwa die ovale Notöffnung einer WC-Garnitur), misst die App bis zur Oberkante der Kappe. Dazu projiziert sie die Kanten aller Seitenbilder auf Ebenen 3–60 mm vor der Rosettenfläche (0,5-mm-Schritte); wo sich die Kanten von mindestens einem Drittel der Bilder treffen, liegt ein Umriss. Der äußerste Umriss, der quer mindestens 22 mm breit ist, gilt als Kappe, wenn er höchstens 16 mm vor der Fläche liegt; weiter außen ist er ein Knauf, und die Fläche bleibt. Schmalere Teile (Profilzylinder 17 mm, Flügel eines Drehknaufs) zählen nicht. Echter WC-Scan (Soll etwa 34/39 mm): rechts 38,27 statt 29,28 mm (Kappe 9,0 mm über der Stufe); die Demo-Schlösser und die Tür eines Kollegen bleiben unverändert, die synthetischen Szenarien mit 3 mm überstehendem Profilzylinder und Drehknauf ebenso.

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
for t in SweepTrackerTest StopGuardTest ScanGuideTest PngGrayTest FrameTimesTest; do java -ea -cp "$check_dir" dev.zylinderscan.$t; done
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

`AnalyzeZip` endet mit 0 bei sicheren Werten, 2 bei Werten mit Zweifeln (Zeile „Unsicher: …“) und 1 ohne Wert.
