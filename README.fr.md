# LanLink

**Transfert de fichiers en réseau local sur Android. Sans serveur, sans cloud, sans compte.**

Écrit en Kotlin + C (NDK). Les données passent directement d'un appareil à l'autre sur le même Wi-Fi, sans jamais sortir du réseau local.
Chaque fichier reçu est vérifié intégralement en SHA-256 ; en cas d'écart il est supprimé.

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Русский](README.ru.md) · [Español](README.es.md)

## Téléchargement

**https://github.com/Maxx-EX/LanLink/releases/latest/download/LanLink.apk**

Ce lien est fixe : chaque version remplace le fichier portant le même nom, il pointe donc toujours vers la dernière compilation.

- Minimum : Android 7.0 (API 24), targetSdk 34
- ABI : arm64-v8a, armeabi-v7a, x86_64, x86
- APK signé, environ 2 Mo

## Fonctions

- Détection automatique des appareils du même Wi-Fi (diffusion UDP, battement toutes les 2 s, expiration à 7 s)
- Envoi de tout type de fichier — vidéo, documents, archives, applications ; aucune permission de stockage
- Envoi de texte, copié d'un geste côté réception
- Progression, débit, temps restant, annulation par tâche
- **Reprise réelle** : après une coupure, le transfert repart du bon octet, jamais de zéro
- **Résiste aux coupures réseau** : si le Wi-Fi tombe, l'app attend jusqu'à 10 minutes (40 tentatives) et se reconnecte seule, même si l'IP du destinataire a changé
- Démarrage manuel : l'auto-démarrage peut être désactivé pour ouvrir le service à la main
- Autre sous-réseau : ajoutez un pair par IP quand la diffusion ne passe pas
- **Téléchargeur intégré** : téléchargement multithread par HTTP Range (1/4/8/16 fils) avec reprise
- Les fichiers reçus s'ouvrent, se partagent, se suppriment ou **s'exportent vers le dossier Téléchargements du système**, visibles par la galerie et WPS
- Interface « verre liquide » : le flou est calculé par notre noyau C, donc c'est un **vrai flou même sous Android 7/8/9**
- Page de journaux de diagnostic : erreurs et traces de plantage conservées et partageables

## Compilation

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
./gradlew assembleRelease
```

AGP 8.4.2 / Kotlin 1.9.24 / Gradle 8.7 / JDK 17 / NDK 26.3, aucune bibliothèque tierce.

## Licence

MIT
