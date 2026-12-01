# RedPro Anime Extensions

Repositorio de extensiones de anime para [Aniyomi](https://github.com/aniyomiorg/aniyomi) y forks compatibles, basado en la estructura de [anime-extensions](https://github.com/yuzono/anime-extensions).

## Extensiones incluidas

- **Doramasflix** (`es/doramasflixanipop`)

## Estructura

Este repo usa la misma estructura multi-módulo Gradle del repo de ejemplo:

- `src/<idioma>/<extension>/`: código fuente de cada extensión.
- `lib/`, `lib-multisrc/`: librerías compartidas.
- `core/`, `extensions-lib/`, `compiler/`, `common/`: infraestructura de build.

## Compilar

```bash
./gradlew :src:es:doramasflixanipop:assembleDebug
```

En Windows:

```powershell
.\gradlew.bat :src:es:doramasflixanipop:assembleDebug
```

## Licencia

Este proyecto hereda la licencia Apache 2.0 del proyecto base. Ver [LICENSE](./LICENSE).
