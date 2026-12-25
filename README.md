# HyperSend

[![Windows](https://img.shields.io/badge/Windows-11-0078D6?style=for-the-badge&logo=windows&logoColor=white)](https://microsoft.com)
[![Android](https://img.shields.io/badge/Android-10%2B-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://android.com)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg?style=for-the-badge)](LICENSE)

**Fast, encrypted file transfer between an Android phone and a Windows PC over the phone's own hotspot. No internet, account or cloud.**

## Features

- **Windows app** (.NET 8, WPF) with drag and drop, and an **Android app** (Kotlin, Jetpack Compose) with a file picker.
- **Send in both directions**, with a six-digit PIN and the device address shown on screen.
- **Six parallel TCP streams** fed from a shared work queue, so a slow stream doesn't hold up the others.
- **AES-256-GCM encryption** with an integrity check on every chunk and a separate key for each stream.
- **Live speed and progress** dashboard on both devices, with a summary at the end.
- **Background transfers on Android** through a foreground service that keeps the Wi-Fi and processor awake.
- **Command-line tool** for benchmarks, loopback tests and checking the link.
- **Checks on incoming data:** session and stream numbers, chunk size, file offsets, timeouts and safe file paths.
- **Firewall setup script** for Windows.

The engine library also contains tested code for resuming transfers and SHA-256 file checks. The apps don't use these yet.

## Measured speed

2 GB transfers between a Samsung Galaxy S23 FE (5 GHz Wi-Fi 6 hotspot) and a Windows 11 laptop with an Intel AX211 card:

| Direction | Not encrypted | Encrypted (AES-256-GCM) |
| :--- | :---: | :---: |
| Phone to laptop | **93.13 MB/s** | 68.62 MB/s |
| Laptop to phone | 77.75 MB/s | **89.44 MB/s** |

- These are single recorded runs. Wi-Fi speed changes between runs, which is why one encrypted result is higher than its unencrypted one.
- The phone-to-laptop encrypted result was recorded before the later Android encryption improvements. It has not been measured again in this repository.
- Raw link speed measured with `iperf3` was about 110 MB/s (phone to laptop) and 78 MB/s (laptop to phone).

Details: [baseline](docs/M1_BASELINE.md), [stream tuning](docs/M2_SWEEP_RESULTS.md), [encryption](docs/M3_ENCRYPTION_REPORT.md).

## What made it faster

| Change | Laptop to phone |
| :--- | :---: |
| Four streams, each with a fixed part of the file | 48.28 MB/s |
| Shared work queue of 2 MB chunks | 51.31 MB/s |
| Six streams | 55.39 MB/s |
| 4 MB receive buffer set *before* `bind()`, header and data sent together | **77.75 MB/s** |

The receive buffer mattered most. TCP agrees its window size when the connection opens, so setting a larger buffer afterwards has little effect. On Android, encryption uses direct memory buffers to avoid garbage-collection pauses.

```mermaid
flowchart LR
    F[File] --> Q[Work queue of 2 MB chunks]
    Q --> S1[Stream 1: AES-GCM]
    Q --> S2[Stream 2: AES-GCM]
    Q --> S6[... Stream 6]
    S1 --> R[Check and decrypt]
    S2 --> R
    S6 --> R
    R --> W[Write at the right position]
```

More detail: [architecture](docs/ARCHITECTURE.md) and [protocol](protocol/PROTOCOL.md).

## Use it

**Phone hotspot settings for the best speed (Samsung):** 5 GHz band, "Support Wi-Fi 6" on, power saving off, Wi-Fi sharing off. Then connect the PC to the hotspot.

**Windows** (needs the [.NET 8 SDK](https://dotnet.microsoft.com/download))

```powershell
git clone https://github.com/JoyalJose54/HyperSend.git
cd HyperSend
dotnet run -c Release --project windows/HyperSend.UI
```

If the phone can't reach the PC, run `scripts\setup_firewall.bat` as administrator.

**Android** (10 or newer)

```powershell
cd android
.\gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

**Send a file:** open the receiving device first and note its PIN and address. On the sender, choose the files, enter the PIN and connect. Received files go to `Downloads/HyperSend`.

**Command line**

```powershell
dotnet run -c Release --project windows/HyperSend.Benchmark -- discover
dotnet run -c Release --project windows/HyperSend.Benchmark -- server --streams 6 --pin 123456
dotnet run -c Release --project windows/HyperSend.Benchmark -- client --ip auto --streams 6 --pin 123456 --bytes 2GB
```

## Tests

```powershell
dotnet test windows/HyperSend.Tests
```

The Windows suite covers the transfer engine, encryption, tampered and oversized data, path safety, bundling and resume code. The last recorded run passed 48 of 48. Android has its own unit tests in `android/app/src/test`.

## Known limitations

- Received files are saved as `HyperSend_<date>.dat`, so rename them afterwards. Send one file at a time.
- Folders are packed for sending but not unpacked by the receiving app.
- **Security:** the key comes only from the six-digit PIN and a fixed salt, and repeated transfers with the same PIN reuse keys. This is fine for trying the app on your own hotspot, but don't use it for sensitive files or on shared networks.

## Project structure

```
HyperSend/
├── android/                   # Kotlin and Jetpack Compose app
├── windows/
│   ├── HyperSend.Core/        # Transfer and encryption engine
│   ├── HyperSend.UI/          # WPF desktop app
│   ├── HyperSend.Benchmark/   # Command-line tool
│   └── HyperSend.Tests/       # xUnit tests
├── protocol/                  # Protocol and shared test vectors
├── docs/                      # Architecture and measurements
└── scripts/                   # Firewall setup
```

## License

[MIT](LICENSE)
