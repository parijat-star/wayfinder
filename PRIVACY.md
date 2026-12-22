# Wayfinder Privacy Policy

Wayfinder is a standalone, open-source file manager for Android desktop and large-screen devices.

## Data Collection & Telemetry

Wayfinder does **not** collect, transmit, store, sell, or share any personal data, analytics, crash telemetry, advertising identifiers, or usage logs on external servers operated by the project authors.

## Permissions & On-Device Processing

All file browsing, indexing, previewing, archiving, and search operations run locally on your device:

- **All Files Access (`MANAGE_EXTERNAL_STORAGE`)**: Used solely on your device so you can browse, search, preview, inspect metadata (including audio, video, and image EXIF properties), archive, copy, move, rename, and organize folders across shared and removable storage volumes.
- **Install Unknown Apps (`REQUEST_INSTALL_PACKAGES`)**: Used exclusively when you explicitly open an `.apk` file so Wayfinder can pass a read-only `FileProvider` URI to Android's system `PackageInstaller` for you to review and confirm installation. Wayfinder never downloads, prompts for, or installs apps automatically or in the background.
- **Nearby Devices (`BLUETOOTH_CONNECT` with `neverForLocation`)**: Optional runtime permission used strictly to detect whether a paired smartphone is currently connected so Wayfinder can surface Cross-Device or USB file-transfer mount shortcuts in the sidebar. Bluetooth is never used to infer or track physical location.
- **Network Access (`INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`)**: Used exclusively when you explicitly browse local-network SMB shares (passive mDNS `_smb._tcp` discovery by default; active TCP/445 probing runs only when you explicitly request a refresh/rescan on a private RFC 1918 Wi-Fi or Ethernet link, respecting the subnet prefix length up to a `/24` slice and skipping VPN, cellular, and public networks), browse **Google Drive** via `gdrive://` (communicating directly over HTTPS with the Google Drive REST API v3 at `www.googleapis.com`), sign in to **Microsoft OneDrive** (communicating directly over HTTPS with `login.microsoftonline.com` / `login.live.com` and `graph.microsoft.com`) or **Dropbox** (communicating directly over HTTPS with `www.dropbox.com`, `api.dropboxapi.com`, and `content.dropboxapi.com`), or connect to an SMB, WebDAV/WebDAVS, or FTP/FTPS server that you configure. Files only leave your device when you explicitly copy, upload, or share them to a server, cloud account, or app of your choice.
- **Cloud & Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE` / optional `MANAGE_DOCUMENTS`)**: On standard installs, when you mount a cloud provider (such as Google Drive) or connected phone folder via the Android system document picker, Android grants Wayfinder scoped URI access only to the folder trees you select. When you open a `gdrive://` account directly, Wayfinder authenticates through Android's `AccountManager` and calls the Google Drive REST API v3 (`www.googleapis.com`) over HTTPS. When you connect Microsoft OneDrive or Dropbox, Wayfinder uses OAuth 2.0 + PKCE directly with Microsoft Graph v1.0 or Dropbox HTTP API v2 without any intermediary developer server. On developer or rooted devices where you explicitly grant `MANAGE_DOCUMENTS` via ADB, Wayfinder enumerates local and paired `DocumentsProvider` roots (Cross-Device Phone, Google Drive, Linux files, and USB MTP) strictly on-device.
- **Optional Booklight On-Device Search Index (Android `AppSearchManager`)**: Disabled by default. Only if you explicitly turn on **Booklight search** in Settings → Integrations, Wayfinder indexes sanitized file and folder metadata (excluding `.nomedia` trees, hidden paths, Trash, and build/system clutter) into Android's local on-device `AppSearch` service with visibility restricted exclusively to the pinned Google Play signing certificate of Booklight (`com.meridian11.books.booklight`). Turning the toggle off immediately clears the on-device index and private lookup ledger (`booklight_appsearch.xml`).

## Credential & Session Storage

- **Saved Server Credentials & Cloud Tokens**: When you choose to remember credentials for an SMB, WebDAV, or FTP server, or sign in to Microsoft OneDrive or Dropbox, passwords and OAuth tokens (`access_token` and `refresh_token`) are encrypted locally on your device using an AES-256-GCM key stored in the hardware-backed `AndroidKeyStore`. Credential entry dialogs set `FLAG_SECURE` to prevent screenshots and recents capture, and mark username and password fields as sensitive.
- **Temporary Caches**: Files opened or previewed from archives, cloud drives, or network servers (including image and video thumbnails for SMB/NAS, WebDAV, FTP, OneDrive, Dropbox, and cloud folders) are copied into Wayfinder's private cache directory, never shared with other apps unless you open or share them, and pruned automatically after 24 hours.
- **Backups & Device Transfers**: Cloud backups are disabled (`android:allowBackup="false"`), and device-to-device transfer rules explicitly exclude saved server credentials, Microsoft OneDrive OAuth tokens (`onedrive_accounts.xml`), Dropbox OAuth tokens (`dropbox_accounts.xml`), intent-guard secrets, local session preferences (`settings.xml`), and temporary file caches.

## Contact & Source Code

Wayfinder is licensed under the Apache License, Version 2.0. You can inspect the complete source code and report security or privacy issues in the project repository on GitHub.
