# ΤΟ ΑΡΧΕΙΟ ΜΟΥ

Native Android document archive app built with Kotlin and Jetpack Compose.

## Current features
- PIN gate with locally hashed PIN.
- Import PDF and images from Android document picker.
- Capture document pages with the camera and combine them into one PDF.
- User-defined document titles.
- Search by document title only (no OCR).
- Built-in categories and user-created folders/categories.
- Rename, recategorize, move, favorite, delete and open saved documents.
- Pastel color themes.
- Full ZIP backup and restore with a replacement confirmation.
- Manual transfer over the same local Wi-Fi network.

## Build
The GitHub Actions workflow `.github/workflows/android-apk.yml` builds a debug APK and packages the project source as workflow artifacts.

## Storage
Documents are stored in the application's private internal storage. Export a backup before uninstalling the app or clearing its storage.

## Wi-Fi transfer
Connect both devices to the same trusted Wi-Fi network. On the receiving device choose **Receive** and keep the screen open. On the sending device enter the receiver's displayed local IP and choose **Send**. The transfer replaces the receiver's archive with the sender's archive; create a backup first if needed.

## Security note
The PIN is stored as a SHA-256 hash. Wi-Fi transfer is intended only for a trusted private network and is not end-to-end encrypted.
