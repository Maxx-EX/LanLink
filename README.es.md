# LanLink

**Transferencia de archivos por red local en Android. Sin servidor, sin nube, sin cuenta.**

Escrito en Kotlin + C (NDK). Los datos viajan directamente entre dos dispositivos de la misma Wi-Fi y nunca salen de la red local.
Cada archivo recibido se verifica completo con SHA-256; si no coincide, se descarta.

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Русский](README.ru.md) · [Français](README.fr.md)

## Descarga

**https://github.com/Maxx-EX/LanLink/releases/latest/download/LanLink.apk**

El enlace es fijo: cada versión reemplaza el archivo con el mismo nombre, así que siempre apunta a la compilación más reciente.

- Mínimo: Android 7.0 (API 24), targetSdk 34
- ABI: arm64-v8a, armeabi-v7a, x86_64, x86
- APK firmado, unos 2 MB

## Funciones

- Detección automática de equipos en la misma Wi-Fi (difusión UDP, latido cada 2 s, caducidad a los 7 s)
- Envío de cualquier tipo de archivo — vídeo, documentos, comprimidos, apps; sin permiso de almacenamiento
- Envío de texto, copiado con un toque en el receptor
- Progreso, velocidad, tiempo restante y cancelación por tarea
- **Reanudación real**: tras un corte continúa desde el byte exacto, nunca desde cero
- **Resiste caídas de red**: si la Wi-Fi se cae a mitad, espera hasta 10 minutos (40 reintentos) y se reconecta sola, incluso si cambió la IP del otro equipo
- Inicio manual: se puede desactivar el autoarranque y abrir el servicio a mano
- Otra subred: añade un equipo por IP cuando la difusión no llega
- **Descargador integrado**: descarga multihilo por HTTP Range (1/4/8/16 hilos) con reanudación
- Los archivos recibidos se abren, comparten, borran o **se exportan a la carpeta Descargas del sistema**, visibles para la galería y WPS
- Interfaz «vidrio líquido»: el desenfoque lo calcula nuestro núcleo en C, así que es un **desenfoque real también en Android 7/8/9**
- Página de registros de diagnóstico: errores y trazas de fallo guardados y compartibles

## Compilación

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
./gradlew assembleRelease
```

AGP 8.4.2 / Kotlin 1.9.24 / Gradle 8.7 / JDK 17 / NDK 26.3, sin bibliotecas de terceros.

## Licencia

MIT
