# Windows test profiles

Run these commands in PowerShell 7 from the BetterSuwayomi folder with the server distribution, JDK 25 and WebUI dependencies already installed.

```powershell
./server/scripts/TestProfile.ps1 Start
```

Open http://localhost:13000/library. The server runs at http://127.0.0.1:14567 with a 4 GiB JVM heap limit. The launcher monitors system load and reuses the isolated `.test-profiles/Desktop` directory. BetterSuwayomi's installed desktop app uses port 24567, while the original Suwayomi keeps port 4567 untouched.

If Desktop is missing, the launcher restores the offline snapshot in `.test-backups/desktop-127`. It never reads the installed application's profile. Use `-Seed Project` to work with the separate Project profile from `.dev-data`. Only one test profile can run at a time.

Stop from a second PowerShell window and wait for the launcher to exit before taking a snapshot.

```powershell
./server/scripts/TestProfile.ps1 Stop
./server/scripts/TestProfile.ps1 Backup -Snapshot beforeChanges
./server/scripts/TestProfile.ps1 Restore -Snapshot beforeChanges -Profile Review
./server/scripts/TestProfile.ps1 Start -Profile Review
```

Snapshots live in `.test-backups`. Restore always requires an unused destination. Profiles and snapshots contain private settings and database content. Keep them local.

The WebUI extension JSON export is separate. It records package names, eligible store URLs and favorites. Restore lists missing packages for manual selection from matching configured stores. It does not add stores or bundle binaries. Use the existing library backup for reading data.
