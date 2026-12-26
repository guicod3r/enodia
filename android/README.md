# Enodia para Android · versión de prueba

Buscá **Android preview** en [GitHub Actions](https://github.com/guicod3r/enodia/actions/workflows/android.yml). Abrí una ejecución exitosa de la rama `android-preview`, descargá `enodia-android-apk` en **Artifacts**, extraé el ZIP y abrí el APK en la tablet. Android puede pedirte permiso para instalar desde la aplicación con la que abrís el archivo.

## Prueba en la calle

1. Activá Wi-Fi y ubicación. Abrí Enodia, elegí **Mapear** y concedé ubicación precisa al usar la app.
2. Esperá a que suban los contadores de escaneos nuevos y GPS. Caminá varias cuadras con Enodia visible. Elegí un recorrido que pase por calles con nombre en OpenStreetMap.
3. Tocá **Terminar y crear mapa** cuando haya conexión a Internet. Enodia busca las calles con Overpass y superpone las observaciones Wi-Fi con el recorrido GPS. La consulta envía el área aproximada del recorrido. El registro Wi-Fi y el GPS quedan en la tablet. Si la consulta falla, volvé a tocar **Mapear** y elegí el recorrido pendiente para reintentar.
4. Tocá **Guiarme** y volvé a recorrer una parte del mapa. La posición se estima con las redes Wi-Fi y el mapa guardado. Este modo funciona sin conexión a Internet y usa Wi-Fi como fuente de posición.

Android decide la cadencia efectiva. Si el contador Wi-Fi se frena después de unos escaneos, buscá **Limitación de búsqueda/escaneo de Wi-Fi** en las opciones de desarrollador y desactivala para esta prueba. Dejá la app visible. Anotá cuántos escaneos nuevos llegaron en dos minutos y en qué parte de la vuelta aparece tu posición. [Documentación de Android](https://developer.android.com/develop/connectivity/wifi/wifi-scan#throttling)

## Compilar desde el código

Requiere JDK 17, Python 3.11, Gradle 8.10.2 y las herramientas de Android SDK 35. El APK admite Android 8 o superior, con ARM de 32 o 64 bits o x86 de 64 bits.

```sh
sdkmanager 'platforms;android-35' 'build-tools;35.0.0'
gradle -p android assembleDebug lintDebug
```

El APK queda en `android/build/outputs/apk/debug/enodia-android-debug.apk`. Para actualizar una instalación y conservar sus mapas, usá APKs firmados con la misma clave. Cada compilación de GitHub Actions usa la clave de depuración de su propio runner.
