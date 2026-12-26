# KZ AN01 Control (Android)

Aplicación Android en **Kotlin + Jetpack Compose (Material 3)** para controlar tus auriculares **KZ AN01** desde Android (probada/diseñada para Xiaomi 15T Pro / HyperOS).

## Funciones implementadas

- **Modos de sonido (vía protocolo JieLi RCSP):**
  - Cancelación de ruido (ANC)
  - Modo Transparencia
  - Modo Gaming (baja latencia)
  - Modo Estándar
- **Batería:** lectura individual de auricular izquierdo (L), derecho (R) y estuche por RCSP (`ATTR_BATTERY`), con respaldo del nivel general reportado por Android (HFP).
- **Estado de conexión:** detección automática de dispositivos `KZ AN01` emparejados vía BLE GATT (`ae00`/`ae80`) con *fallback* a Classic Bluetooth SPP (`00001101-...`).
- **Control de volumen:** ajuste directo del DAC por RCSP (0–31) o respaldo `AudioManager`.

## Compilación

1. Clona este repositorio y ábrelo en **Android Studio**.
2. Sincroniza Gradle y compila/instala el módulo `:app` en tu dispositivo Android (`minSdk 29`, `targetSdk 35`).
