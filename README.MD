# BluetoothHub

BluetoothHub is a cross-device Bluetooth audio switching solution consisting of an Android application and a Windows client.

## Components

### 1. Android Application
- Bluetooth device discovery and management.
- Selected Bluetooth audio device management.
- Background Foreground Service.
- HTTP API server.
- UDP device discovery.

### 2. Windows Client
- PowerShell-based client.
- Bluetooth audio control through btaudio.
- Automatic BluetoothHub discovery.
- Cross-device connection switching.
- Connection status verification.

## Architecture

```text
Windows Client
      |
      | HTTP API / UDP Discovery
      |
Android BluetoothHub
      |
      | Android Bluetooth APIs
      |
Bluetooth Audio Devices
```

## Repository Structure

```text
BluetoothHub/
├── app/
├── gradle/
├── windows/
├── docs/
├── README.md
└── .gitignore
```

## Requirements

- Android Studio
- Kotlin
- Android SDK
- Windows PowerShell
- Git
- btaudio

## Development Status

- [x] Android Bluetooth management
- [x] Background service
- [x] LAN HTTP server
- [x] UDP discovery
- [x] Windows PowerShell client
- [ ] Global Selected Device
- [ ] Multi-device management

## Roadmap

- M7: Multi-device Management
- M8: Future improvements

## License

Private project. All rights reserved.