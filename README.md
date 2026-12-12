# AmberMirror

Obousměrná Android aplikace pro zrcadlení obrazovky mezi dvěma zařízeními až ve **120 FPS** v OLED Clear Dark + Amber Neon (`#FFD000`) stylu.

## Funkce
- **Automatické vyhledávání**: Bluetooth LE (BLE Advertising + GATT) a paralelní UDP P2P Broadcast (`48722`).
- **Přenos videa 120 FPS**: Hardwarový `MediaProjection` + `MediaCodec` H.264 High Profile (`40 Mbps`, `BITRATE_MODE_CBR`, `KEY_LOW_LATENCY = 1`, `KEY_OPERATING_RATE = 120`, bez B-snímků a bez zahazování delta snímků).
- **Wi-Fi Direct & Direct TCP**: Automatické vytvoření Wi-Fi Direct 5 GHz skupiny (`192.168.49.x`) s asynchronní frontou bez blokování enkodéru.
- **Obousměrný přenos**: Jakékoli ze dvou zařízení může vysílat i přijímat, s přepnutím směru jedním klepnutím.
- **UI**: Čistá OLED černá, plovoucí částice, 3D Coverflow karusel, skleněný odlesk a syntetické SFX.
