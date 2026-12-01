# Anipop Extensions

**Anipop Extensions** es un catálogo de extensiones de código abierto compatible con [Anipop](https://github.com/aniyomiorg/aniyomi), [Aniyomi](https://github.com/aniyomiorg/aniyomi) y forks compatibles para Android 6.0 y superior.

Este repositorio contiene el código fuente y la infraestructura multi-módulo para compilar extensiones compatibles con la aplicación.

## Uso

Las extensiones se descargan, instalan y desinstalan directamente desde la aplicación principal mediante un repositorio compatible, o manualmente en formato `.apk` como cualquier aplicación de Android.

## Compilación

Este proyecto utiliza una estructura multi-módulo en Gradle basada en [anime-extensions](https://github.com/yuzono/anime-extensions):

```bash
./gradlew :src:<idioma>:<extension>:assembleDebug
