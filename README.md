# LuminaModels

Server-managed **Figura** 3D avatar distribution, cross-player synchronization, permission gating, and Windows native client mod installer for **Minecraft 1.21.4 (Fabric / Java 21)**.

> **Architecture Only**: This repository provides the synchronization mod and installer source code only. No third-party `.ysm` or Figura avatar assets are bundled — bring your own self-hosted models and HTTP/CDN manifest.

## Why LuminaModels?
- **Custom 3D Avatars for Server-Side AI Companions**: Vanilla Figura relies on a real player client uploading an avatar under an authenticated account UUID, so server-spawned virtual AI players cannot easily display custom 3D avatars on their own. `LuminaModels` bridges this gap by letting the server bind any self-hosted Figura model to a player or virtual agent UUID and broadcast it to all connected clients.
- **Pairs Cleanly with [Lumina-AI-Companion](https://github.com/AzDm000/Lumina-AI-Companion)**: `LuminaAgent` automatically detects `LuminaModels` via zero-hard-dependency reflection (`CompatBridge.bindLuminaModel`) and syncs the configured `modelKey` on spawn, respawn, and player join.
- **Tiered Content-Addressed Sync & Consent**:
  - Tree-structured trusted model library (`/model`) + automatic content-addressed blob sync with 3-tier size caps (`tier0` global cap, `tier1` hard reject, `tier2` `/model consent` opt-in).
  - LuckPerms / OP permission gating + Figura ping relay (`FiguraNetworkStuffMixin`) for offline/private servers.
- **Zero-Dependency Windows GUI Installer (`installer/`)**: Native `.NET Framework 4.x` (`csc.exe`, C# 5) launcher-sniffer & SHA-256 verified mod downloader for players.

## Requirements
- **Minecraft**: `1.21.4` (Fabric Loader `>=0.16.0`, Fabric API, Java 21)
- **Client Renderer**: [Figura](https://modrinth.com/mod/figura) `0.1.6+1.21.4` (required on clients to render custom avatars)
- **Server Hosting**: Any static HTTP/HTTPS server or CDN serving your model archives, content-addressed `blobs/`, and `manifest.json`

## Build

### 1. Build Fabric Mod (Server & Client)
```powershell
$env:GRADLE_OPTS='-Djava.net.preferIPv4Stack=true'
.\gradlew.bat build --no-daemon '-Dorg.gradle.jvmargs=-Xmx2G -Djava.net.preferIPv4Stack=true'
```
Output jar: `build/libs/lumina-models-<version>.jar`

### 2. Build Windows Native Installer (Optional)
```powershell
cd installer
.\build.ps1
```
Output binary: `installer/dist/LuminaModels-Installer.exe`

## Configuration
On first server launch, `config/lumina_models/config.json` is generated. Set `baseUrl` to your own HTTP/CDN root (e.g. `https://your-domain.com/mc-models`), configure `cdnHost`/`cdnRoot`/`cdnSshKey` if using server-side `/model upload`, and register your own Figura models.
