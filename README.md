# ZylinderScan

Android-App, die aus einem ARCore-Schwenk um die Kante einer geöffneten Tür die beiden Längen eines Schließzylinders misst. Gemessen wird jeweils von der Mitte des Stulpschraubenkopfs entlang der Zylinderachse bis zur Außenfläche der Rosette oder des Schilds. Knäufe zählen nicht mit. Der Schraubenkopf dient als Nullpunkt und als Maßstab. Die App benötigt ein Gerät mit ARCore ([Googles Geräteliste](https://developers.google.com/ar/devices)). Die Depth API ist optional: Wenn das Gerät sie unterstützt, werden Tiefenbilder mitgespeichert, die Messung nutzt die Kamerabilder. Die App wählt das größte Kamerabild bis 2,1 Megapixel und meldet, wenn das Gerät weniger als 1280×720 liefert.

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
4. Das Handy 25–35 cm links neben der Türkante halten, sodass die linke Rosette im Bild ist. Den runden Auslöser tippen und langsam über den Stulp bis zur rechten Rosette schwenken.
5. Die Draufsicht über dem Auslöser füllt sich mit dem Schwenkwinkel aus der ARCore-Pose (keine Bilderkennung): Ziel sind 140°, die Schritte Seite links, Stulp und Seite rechts wechseln nach je einem Drittel. Dreht man länger als 0,5 s schneller als 25°/s, zeigt die Pille „Langsamer schwenken“.
6. Die Aufnahme endet von selbst, sobald der Schwenk vollständig ist und mindestens 40 Bilder vorliegen, spätestens nach 15 s. Ist der Schwenk dann noch nicht vollständig, wird ab 85 % trotzdem ausgewertet, darunter nur der Teilscan gespeichert. Der Auslöser stoppt jederzeit (Teilscan ohne Messung).
7. Danach erscheint die Maßzeichnung mit beiden Längen, zum Beispiel links `30,4` und rechts `35,2`. Links und rechts gelten mit Blick auf den Stulp. **Seiten tauschen** vertauscht nur die Beschriftung Innen und Außen. `Gesamt` ist die Summe der angezeigten, gerundeten Werte.
8. **Kontrollbild** zeigt das ausgewertete Bild mit Schraubenkopf gelb, linker Rosette grün (L) und rechter magenta (R). Die ZIP-Datei liegt im Ordner **Download/ZylinderScan** und lässt sich über das Teilen-Symbol weitergeben.

Bilder werden nach Schwenkwinkel statt nach Zeit gespeichert: ein neues Bild erst nach 3° Drehung seit dem letzten gespeicherten Bild (in beide Richtungen) und frühestens nach 150 ms, nur bei aktivem Tracking, höchstens 60 Bilder.

In Debug-Builds zeigt ein Demo-Modus alle Zustände mit Beispieldaten, ohne ARCore:

```sh
adb shell am start -n dev.zylinderscan/.ScanActivity --ez demo true --es demo_state result
```

Zustände: `preparing`, `ready`, `editing`, `help`, `recording`, `fast`, `more`, `analysing`, `result`, `failure`, `partial`, `control`. Ohne `demo_state` startet die Demo bereit; der Auslöser spielt einen ganzen Scan durch.

## Datenformat (Version 2)

`scan.json` enthält `version` (2), Gerätebezeichnung, `screw_head_diameter_mm`, `depth_enabled`, Bildgröße (`image_width`, `image_height`), Bildanzahl und `complete`. `complete` zeigt, ob der Schwenk vollständig war und ausgewertet wurde. Ein Scan enthält höchstens 60 Bilder. Für jedes Bild enthält `frames/<n>/` folgende Dateien.

- `color.jpg` speichert das Kamerabild in nativer Orientierung.
- `frame.json` enthält Zeitstempel in Nanosekunden, Intrinsik des Kamerabildes und die Pose im lokalen Ankerkoordinatensystem. Die Translation ist in Metern und das Quaternion ist als `[x,y,z,w]` gespeichert. Es gilt die ARCore-Kamerakonvention mit Blickrichtung entlang −Z. `gravity_up_in_anchor` ist die Richtung „oben“ (ARCore-Welt +Y) im Ankerkoordinatensystem zu diesem Bild.
- `depth.u16le` (nur mit Depth API) speichert bei einem frischen Raw-Depth-Bild die Z-Tiefe als fortlaufende vorzeichenlose 16-Bit-Werte in Millimetern. `confidence.u8` speichert die zugehörige Konfidenz. Beide Raster liegen zeilenweise ohne Padding vor. Die drei Punkte in `image_px_at_depth_basis` bilden die normierten Tiefenkoordinaten `(0,0)`, `(1,0)` und `(0,1)` auf Punkte im Kamerabild ab.

`analysis.json` gibt es nur bei vollständigen Scans. Es enthält `ok`, `failure`, `leftMm`, `rightMm` (Maßstab des Schraubenkopfs), `arcoreLeftMm`, `arcoreRightMm` (ARCore-Maßstab), `scale`, `axis`, `circles` (`screw`, `leftFace`, `rightFace` mit `center`, `normal` und `radius` in Ankerkoordinaten und Metern), `overviewFrame` (Bildnummer `<n>` des Übersichtsbilds) und `diagnostics`. Nicht bestimmte Werte sind `null`.

## Tests mit JDK 17

Komponentenprüfung der Pixelfunktionen:

```sh
check_dir=$(mktemp -d)
javac -d "$check_dir" app/src/main/java/dev/zylinderscan/ScanPixels.java tests/ScanPixelsTest.java
java -ea -cp "$check_dir" dev.zylinderscan.ScanPixelsTest
```

Schwenkführung (`SweepTracker`) mit den synthetischen Kameraposen, ohne Rendering:

```sh
check_dir=$(mktemp -d)
javac -d "$check_dir" -sourcepath app/src/main/java tests/*.java
java -ea -cp "$check_dir" dev.zylinderscan.SweepTrackerTest
```

Auswertung mit synthetischen Daten und mit einer echten Scan-ZIP. `-sourcepath` übersetzt die benötigten Klassen ohne Android-Abhängigkeiten mit.

```sh
check_dir=$(mktemp -d)
javac -d "$check_dir" -sourcepath app/src/main/java tests/*.java
java -ea -cp "$check_dir" dev.zylinderscan.AnalyzerSyntheticTest
java -cp "$check_dir" dev.zylinderscan.AnalyzeZip ZylinderScan-1234567890.zip
```
