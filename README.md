# Amin AI Search

An Android app that imports large Excel (.xlsx) and CSV databases, keeps them on the phone, and answers questions about them
(Arabic, French, English), with search by any field, filters, sorting, duplicate detection, file comparison, and export to
Excel / Word / PDF / CSV. Everything runs offline; nothing is uploaded.

- `core/` — engine (Kotlin, runs on JVM and Android): streaming XLSX/CSV import into SQLite, query engine, question parser, exporters.
- `app/` — the Android app (Jetpack Compose).

Started from the meter-database work done on a fork of Trawl (Apache License 2.0); its history is preserved here. See NOTICE.

## Build
`./gradlew :core:jvmTest` runs the engine tests; `./gradlew :app:assembleRelease` builds the APK (debug-signed unless `-PaminKeystore=...` is given).
The CI workflow does both and attaches the APK to the run.
