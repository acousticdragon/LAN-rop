# LanDrop (Android + Windows)

Transferencia de archivos estilo AirDrop a máxima velocidad de red local (**Wi-Fi** o **cable Ethernet**) y también **sin Wi-Fi** (Wi-Fi Direct / Hotspot + QR).

## Qué incluye
- **Android (`app/`)**: App en Kotlin + Jetpack Compose con descubrimiento NSD, servidor HTTP + código QR y Wi-Fi Direct.
- **Windows (`windows/`)**: App de escritorio nativa (`LanDrop.exe`) que descubre automáticamente tu Android en la red local, permite enviar/recibir archivos a velocidad LAN/Ethernet y muestra su propio código QR.

## Cómo compilar ambos (APK + EXE) en GitHub Actions
1. Descomprime `LanDrop.zip` y sube todo su contenido (incluida la carpeta `.github/`) a un repositorio en GitHub en la rama `main`.
2. Entra a la pestaña **Actions** y abre la ejecución **Compilar LanDrop (Android + Windows)**.
3. Al finalizar podrás descargar dos archivos:
   - `LanDrop-debug-apk` (`app-debug.apk` para Android)
   - `LanDrop-windows-exe` (`LanDrop.exe` para Windows)
