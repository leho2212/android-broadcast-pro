# Procedimiento para futuras actualizaciones

## Versionado

1. Sube `versionCode` (+1) y `versionName` (semver) en `app/build.gradle.kts`.
2. Commit, `git tag vX.Y.Z`, `git push --tags`: GitHub Actions compila, prueba y publica el APK en Releases.
3. Para instalar encima de la versión anterior el APK debe estar firmado con **la misma clave**. Configura los
   secretos de firma antes de la primera versión que se distribuya (ver INSTALACION.md).

## Actualizar dependencias

| Dependencia | Dónde | Comprobación |
|---|---|---|
| AGP / Kotlin / Gradle | `build.gradle.kts`, `gradle/wrapper/gradle-wrapper.properties` | Compilación CI verde |
| compileSdk / targetSdk | `app/build.gradle.kts` | Revisar cambios de permisos y servicios en primer plano de la nueva versión de Android |
| srtdroid | `app/build.gradle.kts` | Prueba física SRT Caller/Listener con vMix |
| UVCAndroid | `app/build.gradle.kts` | Prueba física con la capturadora de referencia |

## Añadir un protocolo

Ver «Cómo añadir un protocolo nuevo» en ARQUITECTURA.md. Añade pruebas en `broadcast-core/src/test` con FFmpeg como
receptor siempre que el protocolo sea comprobable en PC.

## Antes de cada versión

1. CI verde (pruebas del núcleo + APK + lint).
2. Ejecutar la batería física mínima de PLAN_DE_PRUEBAS.md (al menos P-01 a P-04, P-10, P-13, P-15).
3. Actualizar PLAN_DE_PRUEBAS.md con los resultados y el modelo de teléfono usado.
