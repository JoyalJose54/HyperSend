# HyperSend

[![Windows](https://img.shields.io/badge/Windows-11-0078D6?style=for-the-badge&logo=windows&logoColor=white)](https://microsoft.com)
[![Android](https://img.shields.io/badge/Android-11%2B-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://android.com)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg?style=for-the-badge)](LICENSE)

**Fast, encrypted file transfer between an Android phone and a Windows PC over the phone's hotspot, shared Wi-Fi or a USB cable. No internet, account or cloud.**

## Features

- **Windows app** (.NET 8, WPF) and **Android app** (Kotlin, Jetpack Compose). Send in both directions.
- **Devices find each other** when both apps are open. There is no address to type.
- **Many files at once**, saved with their own names. The PC can also send whole folders and keeps their structure.
- **Drag and drop** on Windows. On Android, pick files or use **Share** from Gallery or any other app.
- **Accept or decline** each transfer after comparing a six-digit code on both screens.
- **Encrypted with new keys every time:** P-256 key exchange and AES-256-GCM.
- **Continues where it stopped.** If a transfer is interrupted, send the same files again. Dropped connections during a transfer recover by themselves.
- **Built-in speed test** that tries 2 to 12 parallel connections and remembers the fastest.
- **USB tethering** is used instead of Wi-Fi when it is available.
- **Background transfers on Android** through a foreground service.
- **Command-line tool** to find devices, send, receive and test the speed.

## Measured speed

Samsung Galaxy S23 FE hotspot (5 GHz, 80 MHz) to a Windows 11 laptop with an Intel AX211 card, 22 December 2026. All results are encrypted, and file contents were checked with SHA-256.

| Test | Laptop on battery | Laptop on charger |
| :--- | :---: | :---: |
| PC to phone, 500 MB file | not measured | **78 to 102 MB/s** (5 runs, average 91) |
| PC to phone, 1 GB file | not measured | 70 to 82 MB/s (4 runs) |
| PC to phone, 200 small files (30 MB) | not measured | 2.7 s |
| PC to phone, speed test | 50 to 53 MB/s | 77 to 97 MB/s |
| Phone to PC, 1 GB file | **102 MB/s** | not measured |
| Phone to PC, speed test | 102 to 117 MB/s | not measured |

- **Keep the laptop on its charger when sending to the phone.** On battery, Windows saves power on Wi-Fi. Plain TCP without HyperSend was just as slow (44 to 47 MB/s).
- On the charger, the phone's storage is about as slow as the Wi-Fi: writing to it with no network ran at 82 to 115 MB/s.
- With both ends on one PC and no Wi-Fi, the engines reached 546 to 887 MB/s.
- HyperSend has not been compared with Quick Share on these devices.

## Use it

1. Open HyperSend on both devices.
2. Connect the PC to the phone's hotspot, or put both on the same Wi-Fi.
3. On the PC, add files and click **Send**. On the phone, open **Send**, tap **Select files**, then tap the PC.
4. Check that both screens show the same six-digit code, then tap **Accept**.

Files are saved in `Downloads/HyperSend`.

**For the best speed:** set the phone's hotspot to 5 GHz, turn on "Support Wi-Fi 6", turn off power saving and Wi-Fi sharing, and keep the devices close together. Run **Speed test** once from each device. For USB, use a USB 3 cable and turn on USB tethering.

If the phone can't send to the PC, run `scripts\setup_firewall.bat` as administrator.

## Install

**Windows** (needs the [.NET 8 SDK](https://dotnet.microsoft.com/download))

```powershell
git clone https://github.com/JoyalJose54/HyperSend.git
cd HyperSend
dotnet publish windows/HyperSend.UI -c Release -o bin
dotnet publish windows/HyperSend.Benchmark -c Release -o bin
.\hypersend-ui.bat
```

**Android** (11 or newer)

```powershell
cd android
.\gradlew assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

**Command line** (after the Windows steps)

```powershell
.\hypersend discover
.\hypersend receive
.\hypersend send "C:\path\to\folder"
.\hypersend speedtest
```

## How it works

```mermaid
flowchart LR
    F[Files and folders] --> Q[1 MB chunks]
    Q --> S1[Connection 1: AES-GCM]
    Q --> S2[Connection 2: AES-GCM]
    Q --> S3[... up to 16]
    S1 --> R[Check and decrypt]
    S2 --> R
    S3 --> R
    R --> I[Hidden incoming folder]
    I -->|every chunk arrived| D[Downloads/HyperSend]
```

All files are treated as one continuous range, so small files share chunks and don't slow the transfer. The receiver confirms each chunk, and only the missing ones are sent again.

Details: [protocol](protocol/PROTOCOL_V2.md) and [architecture](docs/ARCHITECTURE.md). The [baseline](docs/M1_BASELINE.md), [tuning](docs/M2_SWEEP_RESULTS.md) and [encryption](docs/M3_ENCRYPTION_REPORT.md) reports describe version 1.

## Security

- Each transfer creates new keys, and each connection and direction has its own.
- **Compare the six-digit code before accepting.** That is what rules out someone in the middle.
- File names from the other device can't leave the download folder.
- The firewall script allows connections only from the local network.
- The design has not been reviewed by an independent security expert.

## Tests

```powershell
dotnet test windows/HyperSend.Tests
cd android; .\gradlew testDebugUnitTest
```

They cover names and folders, resuming, cancelling, dropped and corrupted connections, unsafe paths, encryption and the speed test.

## Known limitations

- Both apps must be open to find each other.
- One transfer runs at a time.
- On Android, cancelling a transfer can occasionally show a connection error instead of "cancelled".
- Version 2 can't exchange files with version 1. The old engine is still in the code for reference, but the apps don't use it.

## Project structure

```
HyperSend/
├── android/                   # Kotlin and Jetpack Compose app
├── windows/
│   ├── HyperSend.Core/        # Transfer engine (Session/ is version 2)
│   ├── HyperSend.UI/          # WPF desktop app
│   ├── HyperSend.Benchmark/   # Command-line tool
│   └── HyperSend.Tests/       # xUnit tests
├── protocol/                  # Protocol descriptions
├── docs/                      # Architecture and measurements
└── scripts/                   # Firewall setup
```

## License

[MIT](LICENSE)
